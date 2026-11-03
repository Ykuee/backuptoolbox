# 无 Gradle 构建：aapt2 compile -> aapt2 link -> javac -> d8 -> aapt add -> zipalign -> apksigner
# 用法：powershell -ExecutionPolicy Bypass -File build.ps1 [-Clean]

param([switch]$Clean)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new()

$Root      = Split-Path -Parent $MyInvocation.MyCommand.Path
$SDK       = 'D:\Android\SDK'
$BT        = Join-Path $SDK 'build-tools\36.0.0'
$Android   = Join-Path $SDK 'platforms\android-36\android.jar'
$Jdk       = 'C:\Program Files\Java\jdk-17\bin'
$Build     = Join-Path $Root 'build'
# 产物名保持纯 ASCII：aapt/adb 在 Windows 下打不开含中文的路径
$Apk       = Join-Path $Root 'backuptoolbox17-v1.0.0.apk'
$Store     = Join-Path $Build 'debug.keystore'
$StorePass = 'android'

foreach ($p in $BT, $Android, $Jdk) {
    if (-not (Test-Path $p)) { throw "找不到 $p，请检查 SDK / JDK 路径" }
}
if ($Clean -and (Test-Path $Build)) { Remove-Item -Recurse -Force $Build }
foreach ($d in 'obj\res', 'obj\gen', 'obj\classes', 'obj\dex') {
    New-Item -ItemType Directory -Force -Path (Join-Path $Build $d) | Out-Null
}

function Step($msg) { Write-Host "==> $msg" -ForegroundColor Cyan }
function Run($exe, $cmdArgs) {
    & $exe @cmdArgs
    if ($LASTEXITCODE -ne 0) { throw "$((Split-Path -Leaf $exe)) 失败，退出码 $LASTEXITCODE" }
}

# 1. 编译资源
Step 'aapt2 compile res'
Run (Join-Path $BT 'aapt2.exe') @('compile', '--dir', (Join-Path $Root 'res'),
    '-o', (Join-Path $Build 'obj\res.zip'))

# 2. 链接资源，生成带资源的基础 APK 与 R.java
Step 'aapt2 link'
Run (Join-Path $BT 'aapt2.exe') @('link',
    '-o',   (Join-Path $Build 'obj\base.apk'),
    '-I',   $Android,
    '--manifest', (Join-Path $Root 'AndroidManifest.xml'),
    '--java', (Join-Path $Build 'obj\gen'),
    '-A',   (Join-Path $Root 'assets'),
    '--auto-add-overlay',
    (Join-Path $Build 'obj\res.zip'))

# 3. 编译 Java
#    android.jar 里没有 java.lang.invoke.LambdaMetafactory 的完整签名，
#    lambda 需要 build-tools 自带的 core-lambda-stubs.jar 补上符号（minSdk 26 运行时原生支持，不需脱糖）。
Step 'javac'
$Boot = (Join-Path $BT 'core-lambda-stubs.jar') + ';' + $Android
$sources = Get-ChildItem -Recurse -Include *.java -Path (Join-Path $Root 'src'), (Join-Path $Build 'obj\gen') |
    ForEach-Object { $_.FullName }
$list = Join-Path $Build 'obj\sources.txt'
Set-Content -Path $list -Value $sources -Encoding ASCII
Run (Join-Path $Jdk 'javac.exe') @('-J-Dfile.encoding=UTF-8',
    '-source', '8', '-target', '8',
    '-bootclasspath', $Boot, '-classpath', $Boot,
    '-encoding', 'UTF-8', '-nowarn',
    '-d', (Join-Path $Build 'obj\classes'), "@$list")

# 4. 打包成 jar 供 d8 消费
Step 'jar'
Run (Join-Path $Jdk 'jar.exe') @('-cf', (Join-Path $Build 'obj\classes.jar'),
    '-C', (Join-Path $Build 'obj\classes'), '.')

# 5. dex 化（lambda 由 d8 脱糖）
Step 'd8'
Run (Join-Path $BT 'd8.bat') @('--min-api', '26', '--lib', $Android,
    '--output', (Join-Path $Build 'obj\dex'), (Join-Path $Build 'obj\classes.jar'))

# 6. classes.dex 塞进 APK
Step 'aapt add classes.dex'
Copy-Item -Force (Join-Path $Build 'obj\base.apk') (Join-Path $Build 'obj\unsigned.apk')
Push-Location (Join-Path $Build 'obj\dex')
try {
    Run (Join-Path $BT 'aapt.exe') @('add', '-f', (Join-Path $Build 'obj\unsigned.apk'), 'classes.dex')
    if (Test-Path 'classes2.dex') {
        Run (Join-Path $BT 'aapt.exe') @('add', '-f', (Join-Path $Build 'obj\unsigned.apk'), 'classes2.dex')
    }
} finally { Pop-Location }

# 7. 对齐
Step 'zipalign'
Run (Join-Path $BT 'zipalign.exe') @('-f', '4',
    (Join-Path $Build 'obj\unsigned.apk'), (Join-Path $Build 'obj\aligned.apk'))

# 8. 签名（自签，缺 keystore 就生成）
if (-not (Test-Path $Store)) {
    Step 'keytool 生成签名库'
    Run (Join-Path $Jdk 'keytool.exe') @('-genkeypair', '-v',
        '-keystore', $Store, '-alias', 'btk17',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
        '-storepass', $StorePass, '-keypass', $StorePass,
        '-dname', 'CN=BackupToolbox17,OU=Ykuee,O=Ykuee,L=CN,ST=CN,C=CN')
}
Step 'apksigner sign'
Run (Join-Path $BT 'apksigner.bat') @('sign',
    '--ks', $Store, '--ks-key-alias', 'btk17',
    '--ks-pass', "pass:$StorePass", '--key-pass', "pass:$StorePass",
    '--v2-signing-enabled', 'true', '--out', $Apk, (Join-Path $Build 'obj\aligned.apk'))

Run (Join-Path $BT 'apksigner.bat') @('verify', '--print-certs', '-v', $Apk)

# 9. 校验条目名：Windows 版 aapt2 会把 -A 目录的子路径写成反斜杠，
#    真机 AssetManager 按正斜杠查找，嵌套 asset 会打不开，因此只允许扁平文件名。
Step '校验 APK 条目名'
$bytes = [IO.File]::ReadAllBytes($Apk)
$bad = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $bytes.Length - 30; $i++) {
    if ($bytes[$i] -eq 0x50 -and $bytes[$i + 1] -eq 0x4B -and $bytes[$i + 2] -eq 0x03 -and $bytes[$i + 3] -eq 0x04) {
        $nlen = [BitConverter]::ToUInt16($bytes, $i + 26)
        if ($nlen -lt 1 -or $nlen -gt 200 -or ($i + 30 + $nlen) -gt $bytes.Length) { continue }
        $name = [Text.Encoding]::ASCII.GetString($bytes, $i + 30, $nlen)
        if ($name -notmatch '^[\x20-\x7e]+$') { continue }
        if ($name.Contains('\')) { $bad.Add($name) }
    }
}
if ($bad.Count -gt 0) { throw "APK 中存在反斜杠条目名，asset 在真机上会读不到：$($bad -join ', ')" }

$size = [math]::Round((Get-Item $Apk).Length / 1MB, 2)
Step "完成：$Apk（$size MB）"
