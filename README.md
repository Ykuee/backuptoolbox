# 备份工具箱17

Android 17 / HyperOS 4 上仍然可用的应用备份与恢复工具。需要 root。
归档目录结构与 `!BackupInfo!` 记录格式沿用原版「备份工具箱」，因此历史备份可以直接读取和恢复。

## 为什么要重写

原版在 SDK 37 上反射隐藏 binder 接口失败，启动列表就崩。修掉崩溃之外还有第二个坑：

KernelSU 把 `su` 放在**调用方的挂载命名空间**里，而应用的私有命名空间中 `/data/data` 与 `/data/user/0`
是被遮住的空壳，`[ -d /data/data/xxx ]` 恒为假 —— 内部数据段会被**静默跳过**，
备份看起来成功了，实际缺一段。本版本只要能进 init 命名空间就一律先 `nsenter -t 1 -m`，
并把切换结果反映到界面上（见 [Root.java](src/com/ykuee/backuptoolbox/Root.java)）。

## 功能

- **应用列表**：搜索应用名或包名，可含系统应用；每行左侧勾选框做多选，行内一组范围按钮 —— 全部 / APK / data / user
- **已卸载应用的备份**：应用删了但备份还在时，它会以「已卸载 · 版本」的形式继续出现在列表里（名字取自备份记录），点进去照常选版本恢复；恢复时如果应用不在，先解出归档里的 APK 装回去再落数据
- **历史备份**：点任意一行列出这个应用的全部备份（备份时间、版本、含哪些段、体积），点其中一条就按该版本恢复
- **备份**：`tar` 打包后按所选格式压缩，支持 `.tar`（不压缩）、`.tar.lz4`、`.tar.zst`、`.tar.gz`、`.tar.xz`，等级 1–19 并按格式上限自动夹紧；设置页会逐个格式实测「能否压缩出非空结果」，本机缺二进制的（常见是 lz4/xz）在选项上标注「设备上没有可用」，选中时提示不可用
- **恢复**：按归档自身后缀选择解压器，混合格式的旧归档也能读；默认走 `pm install-create/write/commit` 安装会话，装不上时可开「兼容模式」改用整文件 `pm install -r -t`
- **归档复验**：每段先写 `.part`，用 `解压 | tar -tf` 的成员数判定完整性，通过才 `mv` 成正式文件。数据目录里的 socket/fifo 会让 toybox tar 返回 1 但归档本身完好，所以不能只看退出码；反过来 tar 半截段错误留下的截断流成员数为 0，两条判据一起用才既不误伤也不放过。复验放在所有段打包完之后并行跑，墙钟只按最慢的一段算，不额外串行等一遍全量解压
- **压缩耗时**：APK 段固定用 1 级压缩（APK 本身就是 zip，-9 只烧 CPU 不缩体积）；`.tar.zst` 实测约 140 MB/s、`.tar.gz -9` 约 17 MB/s，体积相差 2% 左右，追求速度优先选 zstd
- **进度与预估**：实时字节、平均速率、本应用剩余、全部剩余；前台服务 + `PARTIAL_WAKE_LOCK` 保证息屏时 CPU 不睡、进程优先级不被 ROM 回收（见 [BackupService.java](src/com/ykuee/backuptoolbox/BackupService.java)）
- **停止任务**：任务期间第二行出现红色「停止」，确认后按脚本写下的 pid 连同 tar/压缩器一起终止；已完成的归档保留，正在打包的应用丢弃半截 `.part`（下次重跑自动清掉），不会留下「看起来成功」的残缺归档
- **列表打标**：有备份的行显示最新备份的版本号、日期与该备份占用的体积；状态栏汇总全部备份占用
- **清理历史备份**：菜单里按「每个应用保留最近 N 次」批量删旧归档，另可整删已卸载应用的残留（目录、图标、索引一起清）；删除前把「要删几条、能空出多少」算出来给你看，确认后才动文件，删空的应用连目录一起移除
- **排序**：应用名称 / 安装时间 / 更新时间 / 备份时间，正序或倒序，可把「本机版本与备份版本不一致」的条目置顶
- **其它**：备份时把本工具安装包一并复制到备份目录、保存应用图标、自定义备份目录、重置环境、查看日志

## 备份的分段

一个「范围」对应若干归档段：

| 范围 | 段 | 来源 |
| --- | --- | --- |
| 全部 | `apk` `data` `user_de` `user` `apk_obb` | 下列全部 |
| APK | `apk` | `/data/app/…<pkg>…/` 里的 base 与 split APK |
| data | `data` `user_de` | `/data/data/<pkg>`、`/data/user_de/0/<pkg>` |
| user | `user` `apk_obb` | `/data/media/0/Android/data/<pkg>`、`/data/media/0/Android/obb/<pkg>` |

落到目录里长这样（默认根目录 `/storage/emulated/0/BackupToolkit/AppBackup`，root 侧写 `/data/media/0/…`）：

```
AppBackup/<pkg>/
  1750300389427-apk.tar.zst
  1750300389427-data.tar.zst
  1750300389427-user.tar.zst
  1750300389427-user_de.tar.zst
  !icon!<pkg>
  !BackupInfo!<pkg>.json
```

`!BackupInfo!` 沿用原版的字段（`backupList` / `backupTime` / `name` / `versionName` / `versionCode`）。
记录丢了但归档还在时，按文件名里的毫秒时间戳补出一条可恢复的记录，不让几百 MB 的归档变成孤儿数据。

## 运行要求

- Android 8.0 及以上（`minSdkVersion 26`，`targetSdkVersion 36`），开发与实机验证在 Android 17 / HyperOS 4
- root（Magisk / KernelSU 任一）。首次调用 `su` 会弹授权框，列表先出来、root 在后台探测，慢慢点不会卡住界面
- 卸载重装后 su 记录的 uid 与本应用当前 uid 可能不一致，表现为 `su` 被拒绝执行；按提示在 Su Manager 里把本应用的 root 开关关掉再打开
- 需要允许「读取应用列表」权限，否则系统只返回本应用自己

## 构建

无 Gradle、无第三方依赖，直接调 SDK 命令行工具：

```powershell
cd BackupToolbox17
powershell -ExecutionPolicy Bypass -File ./build.ps1          # 构建
powershell -ExecutionPolicy Bypass -File ./build.ps1 -Clean    # 清掉 build/ 再构建
```

链路是 `aapt2 compile → aapt2 link → javac → jar → d8 → aapt add → zipalign → apksigner`。
需要 build-tools 36.0.0、platforms/android-36、JDK 17；路径写在 [build.ps1](build.ps1) 顶部两行
（`$SDK`、`$Jdk`），换机器改这里。

产物 `backuptoolbox17-v1.0.0.apk` 用自签证书签名；`build/debug.keystore` 不存在时由 `keytool` 自动生成，
`build/`、`*.apk`、`*.keystore` 都在 `.gitignore` 里。

`assets/zstd-arm64-v8a` 是静态编译的 zstd（BSD 许可），必须在仓库里 —— 首次取得 root 时它会释放到
应用私有目录 `files/bin/zstd` 并被赋可执行位，`.tar.zst` 的压缩与解压都靠这个路径。

两个构建阶段的坑，改脚本时别绕过去：

- `javac` 要用 build-tools 自带的 `core-lambda-stubs.jar` 补 `LambdaMetafactory` 符号，`android.jar` 里签不全
- 打包后校验 APK 条目名：Windows 版 `aapt2` 会把 `-A` 目录的子路径写成反斜杠，真机 `AssetManager`
  按正斜杠查找，嵌套 asset 会读不到 —— 所以只允许扁平文件名

## 已知边界

诚实起见列出来，避免踩坑：

- **恢复只能逐个进行**，且数据段会先清空目标目录再解包，属于破坏性操作。
- 属主与 SELinux 标签的处理按 HyperOS 4 实测校准：`/data/data` 恢复后必须 `restorecon -DRF`（只有 `-D` 才会按新 uid 重算 per-app 类别），`/data/media` 下要 `chown 1023:1023` + `restorecon`。换 ROM 这两处可能要重验。
- 设备上 `mksh` 的算术是 32 位的，所有字节累计一律交给 Java 的 `long` 或 `awk`，别在脚本里用 `$(( ))` 累加大小（微信单条记录 15.7 GB，32 位直接溢出）。
- `pm install` 阶段没有可对账的字节流，所以只报阶段、不报百分比。
- 只在一台小米 25102RKBEC 上跑过完整验证，其它机型/ROM 的兼容情况未知。

## 许可

本仓库暂未附带 LICENSE 文件。
