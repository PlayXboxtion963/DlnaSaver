# DLNA投屏下载器

手机装上它，投屏过来的音乐和视频不会播放，而是直接下载到本机。

## 使用

1. 安装 [Release 中的 app-release.apk](../../releases/latest)。
2. 打开 App 就自动开始接收，不需要点任何按钮（Android 9 及以下首次打开会请求存储权限，请点允许）。
3. 手机和本机在同一 WiFi，投放时选择「DLNA投屏下载器 (机型)」。
4. 文件保存在 `Download/DLNA-Downloads`，点界面底部「打开下载文件夹」即可查看；历史列表最多 50 条，超出自动剔除最久的记录（不会删除文件）。

会假装播放进度让播放器正常走完流程，实际不解码、不发声。文件名取歌名，支持 mp3 / flac / m4a / mp4 等。多个文件同时下载时会在「正在下载」列表分行显示各自进度，最多 4 个同时下载，其余显示「排队中」。

## 构建

JDK 17+、Android SDK 35：

```
./gradlew :app:assembleDebug
```

正式签名：在项目根目录放 `keystore.properties`，内容如下，然后 `./gradlew :app:assembleRelease`：

```
storeFile=dlnasaver-release.jks
storePassword=***
keyAlias=dlnasaver
keyPassword=***
```

密钥库和 `keystore.properties` 都不入库；没有该文件时 release 构建会退回 debug 签名。

## 已知情况

- 为保证后台持续被发现，请在系统「应用详情 → 耗电管理」中把本应用设为「完全允许后台行为」。
- Android 16+ 支持实时活动（状态栏胶囊显示接收进度），需开启系统的「流体云显示实时活动」。
- 已按标准 DMR 实现状态与事件上报，网易云等播放器连续切歌可正常下载。

纯 Java + Android Framework 实现，无第三方依赖。
