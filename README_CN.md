# FastVideo for Android

<p align="center">
  <img src="docs/images/01-hero-banner.png" alt="FastVideo for Android" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/Dante2055/FastVideo-Android/releases/latest">
    <img src="https://img.shields.io/github/v/release/Dante2055/FastVideo-Android?color=18B368&label=Latest%20Release&logo=github" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/APK%20Size-4.7%20MB-18B368" alt="APK Size 4.7 MB" />
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(API%2029--35)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Media3-ExoPlayer%201.5.1-0284C7" alt="Media3 ExoPlayer" />
  <img src="https://img.shields.io/badge/License-MIT-F59E0B" alt="MIT License" />
</p>

<p align="center">
  <a href="README.md"><b>English</b></a> &nbsp;|&nbsp; <b>简体中文</b>
</p>

**FastVideo** 是一个用 Kotlin 编写的 Android 开源视频工具，安装包 **4.7 MB**，把三件事做在了一个应用里：**网页视频嗅探浏览器**、**1–32 线程 M3U8 / MP4 下载器**、**1x–8x 本地视频播放器**。

无广告、无账号、无统计埋点，支持 **简体中文 / English** 界面实时切换。

---

## 主要功能

### 1. 内置去广告视频嗅探浏览器

<p align="center">
  <img src="docs/images/02-browser-sniffer.png" alt="内置去广告视频嗅探浏览器" width="100%" />
</p>

- **自动识别多清晰度视频与外挂字幕**：打开网页时自动抓取 `.m3u8`、`.mp4`/`.webm` 视频地址及 WebVTT / SRT / ASS 字幕轨，汇总 `1080P / 720P / 480P / 360P` 等可选清晰度和预估大小，并标出本地已下载过的清晰度。
- **按域名记忆的电脑端模式（`PC`）与沉浸式网页全屏**：遇到限制手机访问或在电脑端提供更高码率的网页，可在右上角 `⋮` 菜单一键切换「电脑端网页」并按域名自动记忆；网页内点击视频全屏自动切入纯黑无边沉浸式视图，智能适配 `16:9` 横屏与 `9:16` 竖屏比例。
- **自动过滤贴片短广告**：同一页面识别到多个流时按时长降序排列；检测到正片（`≥ 60s` 或 `≥ 20 MB`）后自动隐藏 `≤ 15s` 的预览短片和贴片干扰。
- **拦截广告与诱导弹窗**：在浏览器网络层和页面 DOM 层屏蔽常见广告联盟域名与悬浮遮罩，同时保留用户正常点击触发的链接跳转。
- **不下载直接在线播放**：在嗅探面板点「播放」，直接调用内置播放器（连同网页外挂字幕）在线观看，不占本地存储空间。
- **一键收藏、多标签与书签管理**：地址栏右侧直接点星标收藏网页，支持多标签切换与书签拖拽排序。

### 2. 1–10 任务下载队列与 1–32 线程引擎

<p align="center">
  <img src="docs/images/03-downloader-engine.png" alt="1-32 线程下载队列与设置中心" width="100%" />
</p>

- **可调并发下载队列（默认同时下载 `5` 个，可调 `1–10`）**：一次连点多集自动排队接力；前序任务分片下完进入本地封装 MP4 时立即腾出网络名额给下一集，长按卡片可开启**多选批量管理**（全选 / 反选 / 批量删除）、「优先下载（插队）」或执行「全部继续 / 全部暂停」。
- **两种写入模式（可在设置中切换）**：
  - **流式直写封装（默认开启）**：M3U8 分片按顺序边下边直接写入 `.mp4`，下完立即出成片，省去合并等待和双倍临时空间（中途取消不保留断点）。
  - **断点续传合卷模式**：关闭「流式直写封装」后启用，每 64 片原子合并为 `.pack` 索引合卷保住断点，下完后通过进程内 Media3 `TsExtractor` 顺序高速封装为 `.mp4`。
- **字幕无损内封 MP4**：嗅探到中英等外挂字幕时，可在不重编码视频的前提下直接将字幕封装进 `.mp4` 软字幕轨（`tx3g`），离线播放随时开关。
- **遇到限流自动降速重试**：单任务支持 `1 / 4 / 8 / 16 / 24 / 32` 线程切换；下载中途若遇到源站返回 `HTTP 403 / 429 / 503`，会自动冷却并降到 `1–2` 线程探路续传，不会改动你的全局线程设置。
- **一键跳回来源网页（`来源 ›`）**：每个下载任务都会记录原网页地址。遇到防盗链签名过期导致中断时，点击标题末尾的 `来源 ›`（或长按下载卡片）即可回到原网页重新嗅探。
- **双语切换、自动更新与分享**：在设置与「关于 FastVideo」中可随时切换 **跟随系统 / 中文 / English**，支持连接 GitHub 检查并直接下载安装新版本，或将项目链接分享给朋友。

### 3. 1x–8x 硬件加速播放器与本地视频库

<p align="center">
  <img src="docs/images/04-hardware-player.png" alt="1x-8x 硬件加速本地播放器" width="100%" />
</p>

- **1x–8x 变速且保留清晰人声**：内置 `1x / 2x / 3x / 4x / 6x / 8x` 倍速菜单，支持按住画面临时倍速快进（默认 `3x`，可在设置里改档位）；`6x / 8x` 下依然保留变调补偿后的清晰人声，不会静音。
- **硬解 / 软解切换、字幕开关与状态显示**：默认开启硬件解码降低发热与耗电，顶栏支持一键切换 `硬解 / 软解`、切换内封或同目录 `字幕` 轨，并在右上角显示当前时间与电量。
- **顺手的播放操控与选集抽屉**：底部带 `10s / 1m / 10m` 快速跳段按钮，支持双击画面中间暂停/继续、双击两侧快进退 `15s`、横向滑动调进度、上下滑动调亮度/音量，右侧可滑出当前文件夹选集抽屉（支持列表循环 / 随机循环 / 单循环）。
- **手机存储与外接 U 盘扫描**：视频库同时扫描机身存储和插入的 Type-C U 盘 / SD 卡，自动跳过 `< 1 MB` 的缓存碎文件，支持按文件夹勾选显示或隐藏、长按卡片**多选批量删除**（同步安全清理关联字幕），并在平板上自动切换为双列网格。

---

## 下载与安装

1. 前往 [**Releases 页面**](https://github.com/Dante2055/FastVideo-Android/releases) 下载最新正式签名版 `FastVideo-vX.Y.Z.apk`（需 **Android 10 / API 29 及以上**）。
2. 后续升级可直接在应用内点 **`⋮ → 关于 FastVideo → 检查版本更新`**（默认也会在启动时静默检查新版本）。

> **关于国产手机安装时的系统提示**：
> Release 安装包均使用开发者独立 RSA 证书完成 APK Signature Scheme v1/v2/v3 签名。由于这是托管在 GitHub 上的个人开源工具、未上架国内商业应用商店，小米澎湃/MIUI、OPPO ColorOS、vivo OriginOS、华为等系统首次安装时会例行弹出「未经应用商店审核 / 未知来源」提示，属于系统常规提醒。应用除你主动访问的网页及 GitHub 版本检查外完全在本地运行，申请存储权限仅用于读取本地视频和保存 `/sdcard/Download/FastVideo` 目录下的下载文件。

---

## 技术实现细节

如果你对内部实现感兴趣，下面是几个核心模块的工程做法：

- **4.7 MB 体积控制**：开启 R8 全量代码与资源压缩、Baseline Profile 预编译配置，以及 `useLegacyPackaging = false`（DEX 字节码保持未压缩对齐状态，由系统直接 `mmap` 零拷贝映射，避免安装时双份解压落盘）；界面全部采用原生 `View` 与自定义 `Canvas` 矢量绘制，不引入庞大 UI 组件库。
- **M3U8 音画分离与免重编码封装**：`HlsSniffer` 与 `HlsMuxDownloader` 支持解析 Master/Media 清单、`#EXT-X-MEDIA:TYPE=AUDIO` 独立音视频分轨、CMAF/fMP4（`#EXT-X-MAP` + `.m4s`）以及 AES-128 CBC 加密流，并通过 `MpegTsSanitizer` 剥离伪装成 PNG/JPEG/GIF 文件头的 TS 分片，在不重编码的前提下直接重封装为标准 `.mp4`；直链 `.mp4` 则通过首包 64 KB HTTP `Range` 读取 `moov/mvhd` 原子快速获取真实时长。
- **64 片 `.pack` 索引合卷与三级坏片恢复**：断点续传模式下，每满 64 个分片会原子合并为一个带偏移索引表和 8 字节校验尾标的 `.pack` 合卷文件，消除合并阶段成千上万个 `.ts` 碎文件的读写开销；遇到异常分片时依次执行「头尾同步字节校验 → 单分片网络重拉 → 按字节偏移跳过坏片」三级恢复。
- **高倍速解码管线**：`PlayerActivity` 启用 `MediaCodec` 异步帧队列，并按分辨率下发分档 `KEY_OPERATING_RATE`（`720P → 240fps`、`1080P → 120fps`、`4K → 60fps`），在 `≥ 4x` 高倍速下自动丢弃迟到的非参考帧避免解码器卡顿，音频侧通过 Media3 `Sonic` 时域变速算法保持人声语调自然。
- **多源加速与强校验应用内更新**：`AppUpdater` 并发探测 GitHub `releases/latest` 与 `jsDelivr` / 镜像加速通道下的 `version.json` 版本清单（国内无代理网络亦可直连检查），下载时具备慢速断流检测与多镜像自动回退能力，全程流式强校验 `SHA-256` 哈希与 APK 文件头后通过 `FileProvider` 调起系统安装器。

---

## 从源码编译

需要 **JDK 17**（或 **JDK 21**）与 **Android SDK 35**（`minSdk = 29`）。

```bash
git clone https://github.com/Dante2055/FastVideo-Android.git
cd FastVideo-Android

# 编译 Debug 包
./gradlew assembleDebug

# 编译 Release 包（未配置 keystore.properties 时自动使用 debug 签名，可直接编译）
./gradlew assembleRelease
```

如需使用自己的证书签名，可在项目根目录创建 `keystore.properties`（已在 `.gitignore` 中忽略）：

```properties
storeFile=keystore/release.jks
storePassword=your_store_password
keyAlias=fastvideo
keyPassword=your_key_password
```

---

## 目录结构

```text
app/src/main/java/com/jinbit/fastvideo/
├── FastVideoApp.kt                 # Application 入口与全局初始化
├── download/
│   ├── DownloadQueueScheduler.kt   # 1-10 并发下载队列调度、插队抢占与封装阶段提前释槽
│   ├── DownloadRepository.kt       # 下载任务持久化、书签、电脑端域名与设置项存储
│   ├── DownloadService.kt          # 前台下载服务、唤醒锁保护与队列通知编排
│   ├── DownloadTaskFiles.kt        # 任务停止后异步安全清理缓存卷与成品文件防误删守卫
│   ├── HlsMuxDownloader.kt         # 1-32 线程 HLS/MP4 下载、流式直写与 .pack 合卷恢复
│   └── InProcessTsMuxSession.kt    # 基于 Media3 TsExtractor 的零 IPC 进程内高速 MP4 封装引擎
├── model/
│   ├── LocalVideoScanner.kt        # MediaStore + 文件系统（含 U 盘/SD 卡）视频扫描
│   ├── Models.kt                   # 视频清晰度模型、任务状态与路径工具
│   └── VideoLibraryStore.kt        # 本地视频库持久化快照索引（冷启动秒开）
├── net/
│   ├── AdtsAacSanitizer.kt         # ADTS 拆帧、B 帧时间戳保护与 4 字节 Annex-B / 空 AUD 规范化
│   ├── AppUpdater.kt               # 多镜像更新探测、SHA-256 强校验下载与 FileProvider 安装
│   ├── DesktopSitePolicy.kt        # 按域名电脑端 UA 与桌面视口伪装策略
│   ├── HttpClients.kt              # 共享 OkHttp 连接池与请求头透传
│   ├── MpegTsSanitizer.kt          # 伪装图片头剥离与 TS/fMP4/AAC 载荷校验
│   └── StreamingMediaSupport.kt    # 伪装 TS 数据源及在线/本地音视频流净化封装
├── sniffer/
│   ├── AdBlocker.kt                # 广告域名拦截与防弹窗跳转规则
│   ├── HlsSniffer.kt               # HLS 清单并发解析、外挂字幕嗅探与 MP4/CENC 加密探测
│   └── MediaRequestPolicy.kt       # 请求头清洗、横竖屏主播放器识别与防误报策略
├── subtitle/
│   ├── Mp4Tx3gMuxer.kt             # 无损 ISO-BMFF tx3g 软字幕轨写入器
│   ├── SubtitleDownloader.kt       # WebVTT/SRT/ASS/HLS 字幕拉取与内联字幕落盘
│   └── SubtitleParser.kt           # 多格式字幕解析、样式清洗与重复轴合并
└── ui/
    ├── I18n.kt                     # 中英文界面文案切换辅助函数
    ├── MainActivity.kt             # 三栏主界面、实时语言刷新与启动更新检查
    ├── BrowserViewController.kt    # 多标签 WebView、JS 视频/字幕桥接与电脑端模式
    ├── BrowserSheets.kt            # 浮窗与菜单统一门面入口
    ├── PopoverHost.kt              # 多级浮窗导航栈、通用表单行与 Canvas 矢量图标库
    ├── SettingsAndAboutSheets.kt   # 浏览器菜单、设置中心、关于与在线更新浮窗
    ├── BookmarkSheets.kt           # 多标签切换器与书签拖拽排序面板
    ├── MediaActionSheets.kt        # 视频库筛选排序与下载任务快捷操作浮窗
    ├── SniffBottomSheet.kt         # 多清晰度与字幕选择面板（在线播放 / 下载 / 换源续传）
    ├── DownloadsViewController.kt  # 下载卡片、排队顺位展示与内联「来源 ›」跳转
    ├── VideosViewController.kt     # 本地视频搜索、文件夹显隐筛选与平板双列网格
    ├── ListSelection.kt            # 筛选数据集多选状态模型与列表变动二次确认校验
    ├── MultiSelectBar.kt           # 多选顶栏、体积汇总底栏与卡片勾选指示器
    ├── SelectionTargets.kt         # 选中项统计汇总与一致性比对策略
    ├── LocalVideoDeletion.kt       # 本地视频及同名字幕后台异步清理（自动保护共用字幕）
    ├── VideoThumbLoader.kt         # 内存 + 磁盘双级缓存视频缩略图加载器
    ├── PlayerActivity.kt           # ExoPlayer 播放页、1x-8x 有声变速与选集抽屉
    ├── PlayerPlaybackPolicy.kt     # 本地低延迟缓冲与长关键帧秒跳容差策略
    ├── PlayerStatusCluster.kt      # 全屏右上角系统时间与矢量电量指示器
    ├── PlayerSubtitleController.kt # 内封与外挂字幕轨自动优选、切换菜单与描边渲染
    └── WebFullscreenHost.kt        # 网页 HTML5 顶层无边沉浸式全屏宿主与横竖屏比例适配
```

---

## 赞助与免费声明

本软件永久免费、无广告，由 [**桃金娘豆豉（taojinniang.cn）**](https://taojinniang.cn) 独家赞助支持。

---

## 免责声明与开源协议

1. 本项目仅用于流媒体协议解析、多线程网络传输与 Android Media3 硬件解码技术学习交流。
2. 请遵守所在地区法律法规与目标网站服务条款，仅下载个人拥有合法权限的媒体内容，切勿用于侵权或商业盗版用途。
3. 本项目采用 [MIT License](LICENSE) 开源协议。
