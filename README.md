# SuzuEmojy (Android)

<div align="center">

<img src="ico.png" alt="SuzuEmojy Logo" width="120" height="120" />

### 高效、私密、原生的本地表情包管理与即时发送助手

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-green.svg)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9%2B-purple.svg)](https://kotlinlang.org)
[![Version](https://img.shields.io/badge/Version-v1.9.0-orange.svg)](https://github.com/IxinorTyan/SuzuEmojy_Android/releases)
[![Target SDK](https://img.shields.io/badge/Target%20SDK-34-brightgreen.svg)](https://developer.android.com)

[功能特性](#-功能特性) • [快速开始](#-快速开始) • [核心架构](#-技术架构) • [构建与编译](#-构建与运行) • [已知限制](#-已知限制与免责声明) • [交流反馈](#-交流与支持)

</div>

---

## 📖 项目简介

**SuzuEmojy Android** 是一款专为移动端聊天与社交场景打造的轻量级本地表情包管理与发送工具。

传统表情包管理往往面临“相册杂乱、发送步骤繁琐、云端隐私泄露、跨平台无法互通”等痛点。SuzuEmojy 通过**自建图片虚拟输入法（IME）**、**灵动悬浮球**与**边缘手势唤起**机制，让您在任意聊天界面下无需切换应用即可秒选、秒搜、秒发表情；配合高效的**感知哈希动静态去重清理**与 **PC 跨端格式互通**，为表情包重度爱好者提供丝滑无缝的使用体验。

---

## ✨ 功能特性

### ⌨️ 原生级表情键盘面板 (TestImageIME)
- **按目标应用发送**：微信使用动态令牌新协议，进入输入框自动预认证；QQ、TIM 使用搜狗私有命令，其他应用默认粘贴。微信认证失败不自动转搜狗或分享，图片提交后结果不明不自动重发。
- **无缝打字协同**：作为系统虚拟输入法运行，点击即可快速将表情插入聊天，告别相册翻找与多步骤分享。
- **自定义分组导航**：支持分组 Tab 栏与快捷下拉折叠菜单，可在不同表情套系之间无缝滑动切换。
- **灵活视图定制**：支持键盘高度（120~400 dp）、网格列数（3~8 列）、Tab 图标大小自定义，随心调整单屏展示密度。
- **最近使用面板**：自动记录近期发送频次最高的表情，常用表情信手拈来。

### 🎈 多维度快捷唤起体系
- **灵动悬浮球**：
  - 支持随手指自由拖动贴边吸附，横竖屏分别记忆独立坐标。
  - 支持自定义贴图、形状（圆形、圆角矩形、无边框）、大小及透明度调节。
  - **键盘联动感知**：可配置仅在系统软键盘弹起时智能显现，收起软键盘时自动隐匿，界面干净清爽。
  - **应用白名单管控**：独家支持前台活动窗口白名单识别，仅在微信、QQ、TIM 等指定社交软件中呈现，在桌面、浏览器或系统界面静默隐藏。
- **边缘手势呼出**：
  - 支持屏幕左/右侧边缘手势交互，支持上下半区独立配置触发宽度与滑动距离。
  - 支持「上滑 / 下滑 / 内滑」多方向自定义动作：快速切换输入法、一键唤出悬浮搜索框或展开分组。
- **全局浮动搜索条**：
  - 在当前聊天界面顶层直接弹出搜索框，支持标签与分组即时过滤。
  - 搜索结果点击直接发送，无需整体切换输入法，打字聊天更流畅。

### 🗂️ 全能表情资源库 (Library & Picker)
- **自建高性能媒体选择器**：无需依赖第三方图库，支持全屏滑动多选（Slide Selection）、大图缩放预览、动图播放。
- **分组管理**：支持分组创建、重命名、拖拽排序、批量移动表情，分组封面可自定义图片或 Emoji。
- **图片分享**：图库普通模式单击表情进入详情，可继续左右翻图；从详情页按钮或长按菜单分享，多选和排序模式保持原有行为。默认按原图格式分享（图库静态图为 PNG、动图为 GIF），不再默认把静态图转成单帧 GIF；长按菜单中的「分享」或详情页分享按钮可切换并记住原图 / 单帧 GIF 模式，已手动保存的格式选择继续保留。「其他设置 → 默认分享应用」复用共用的应用多选页，支持图标、搜索和已选置顶，开关立即保存，无需确认。分享时每个软件只显示一个入口；只选一个则直接拉起。微信、QQ 优先进入好友分享入口；其他软件有多个入口且未设默认时，在设置中点选一次。全部关闭恢复系统分享面板。此设置也用于输入法白名单分享。软件选择面板与资源、分组、批量操作菜单共用主题化底部面板。
- **多维属性筛选**：支持根据图片格式（GIF、PNG、JPG、WebP）、画面长宽比（横图/竖图/方图）、分辨率及自定义标签组合筛选。
- **一键原图清理**：导入表情至私有库后，可选自动安全删除系统相册中的原始文件，释放手机存储。

### 🔍 智能相似图片清理 (Similarity Cleanup)
- **双模感知哈希对比**：
  - **静态图**：基于 DCT 频域特征的 pHash 算法与汉明距离计算，精准识别不同分辨率、微小裁切或轻微色差的重复表情。
  - **动态图（GIF）**：独创多时间点等比采样与帧特征比对，智能识别加速、减速或循环重复的 GIF 动图。
- **BK-树算法加速**：告别全量 $O(n^2)$ 盲目比对，秒级完成海量表情特征聚类。
- **动态阈值与安全操作**：通过滑动条实时调节比对宽松度；结果以分组形式展示客观参数，绝不自动勾选、不强行代删，把控制权完全留给用户。
- **独立特征缓存**：在应用缓存区维护专用 SQLite 特征缓存，二次扫描无需重新解码。

### 🔄 跨端资源互通与备份 (Resource Package)
- **全格式双向互通**：完全兼容 Windows PC 端 SuzuEmojy 专有 ZIP 格式资源包（`format_version: 1`）。
- **细粒度导出支持**：支持导出全量资源包或单独导出勾选分组，完整封包关键词、自定义分组图标与元数据。
- **局域网双向同步**：在「导入导出 → 局域网同步」扫码或输入电脑配对码，两端确认后由任一端发起。首次合并图库，之后同步新增、删除、关键词、分组及「全部表情」排序；只传输对端缺少的 ZIP v1 资源。分组里的表情沿用「全部表情」的顺序。
- **在线源一键导入**：支持从网页分享源（如 [suzuemojy-share.pages.dev](https://suzuemojy-share.pages.dev/)）下载资源包后快速导入，开箱即用。
- **严格去重保障**：像素级 MD5 / sync_key 双重防重逻辑，重复导入绝不生成垃圾冗余。

### 🔒 本地化隐私与稳定存储
- **本地资源存储**：所有表情资源与 SQLite 数据库均存放在 App 私有存储目录（`context.filesDir`）。图片管理本身无需联网；微信新协议首次认证或令牌失效时需向认证服务申请令牌，使用本应用安装身份及微信临时标识，不上传表情库或聊天内容。有效令牌由 Android Keystore 加密保存在应用私有不备份目录。自动更新检查请求 GitHub 正式发行版信息，可在关于页关闭。
- **系统清理免疫**：与开放图库隔离，避免被第三方系统清理软件误删，保证元数据与物理文件的一致性。

---

## 🚀 快速开始

### 权限配置引导

为保证各功能的正常运作，首次安装启动后请根据向导完成基础授权：

| 权限项 | 权限用途 | 授权必要性 |
| :--- | :--- | :--- |
| **虚拟输入法** | 允许 SuzuEmojy 作为输入法被系统启用与选择 | **核心功能**（必需） |
| **照片和媒体读取** | 用于从系统相册选取并导入表情包图片 | **核心功能**（必需） |
| **显示在其他应用上层** | 悬浮球、边缘手势区域与浮动搜索框的呈现 | 悬浮相关功能必需 |
| **无障碍服务** | 用于自动感知宿主应用及键盘弹出状态，实现平滑切入切出与白名单过滤 | 悬浮球智能隐藏/白名单必需 |

> 💡 **提示**：无障碍服务仅在本地监听窗口状态变化与焦点包名，不采集任何击键内容或个人隐私数据。

---

## 🛠️ 构建与运行

### 编译环境要求
- **Android Studio**：Hedgehog (2023.1.1) 或更高版本
- **JDK**：Java 17
- **Android SDK**：Compile SDK 34，Min SDK 26 (Android 8.0+)
- **构建工具**：Gradle 8.x + KSP

### Windows 一键打发布包

双击项目根目录的 **`build-release.bat`** 即可生成 Release 安装包。脚本会检查 APK 不是调试包并校验签名，随后打开本次归档目录；也支持包含中文的 Windows 项目路径。

从 1.8.5 起主包包含微信新协议 ARM64 原生运行时，所需 10 个原生库已经纳入
`app/src/main/jniLibs/arm64-v8a`，无需保留或下载完整微信输入法 APK，也不再需要原生库路径参数。
来源及逐库校验值见同目录的 README 和 SHA256SUMS。第三方二进制不因纳入本仓库而改为 GPL 授权；
当前仅完成 ARM64 真机验证，对外分发前仍需评估相应运行库授权及兼容性。

- **最新安装包**：`releases/SuzuEmojy-latest.apk`，每次成功打包后更新，直接拿这个文件安装或分享。
- **GitHub Release**：将本次归档目录里的 `SuzuEmojy-v版本号.apk` 上传为附件。脚本不会创建标签或上传文件。
- **历史归档**：`releases/v版本号-versionCode-时间/`，保存带版本号的 APK 和对应的 `mapping.txt` 混淆映射；映射表留在本地用于排查崩溃。
- 版本信息读取自本次构建产物；发布前仍需在 `app/build.gradle.kts` 中手动更新 `versionName` 和 `versionCode`。
- 使用现有 Release 签名配置（当前为 debug 签名）；`releases` 目录不提交到 Git。

需要在终端运行且不自动打开目录时，可执行：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build-release.ps1 -NoOpen
```

1.9.0 进一步裁剪资源、精简图标并按体积优化图片缩放库，定稿 APK 由 12.53 MiB 降至 **11.32 MiB**（减少 9.63%）。详见[打包配置与缩放库重建方法](docs/APK_OPTIMIZATION.md)。

自 1.8.5 起，定稿额外采用 Zopfli 无损 ZIP 压缩。此压缩步骤中，
所有文件名、解压后内容及压缩方法均与原包一致，保留原签名证书；不是删功能或把运行库改为联网下载。
该优化只减少 APK 体积，不减少安装后解压的原生库占用。构建更慢，但不增加运行时逻辑。

双击默认执行定稿无损压缩。需安装 Python 3；首次缺少 Zopfli 0.4.1 时，脚本自动通过 pip
安装到被 Git 忽略的 `build/apk-tools`，不改全局 Python 环境，后续复用，无需手动传参。
首次构建获取依赖需要联网；已缓存 Gradle 与 Python 依赖后可离线构建。
自定义 Python 或提前准备压缩工具时：

```powershell
.\build-release.ps1 -NoOpen -OptimizerPython python -OptimizerModuleDirectory build/apk-tools
```

优化脚本对最终签名 APK 检查逐文件内容、证书和对齐，只有更小且校验通过才更新交付包；
原始 Gradle APK 保留。`tools/optimize-release.ps1` 当前默认使用项目既有 debug 签名，
将来更换签名时须同步传入对应密钥参数（密码可使用 apksigner 的 `env:` / `file:` 形式），不能换证书覆盖现有安装。
需要跳过额外无损压缩时使用 `-SkipApkOptimization`，仍保留 Gradle 自带的 R8 和资源裁剪。

### 命令行编译

确保项目根目录下存在 `local.properties` 并正确指定 `sdk.dir` 路径：

```bash
# Windows
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease

# Linux / macOS
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

- **编译产物位置**：
  - Debug APK: `app/build/outputs/apk/debug/app-debug.apk`
  - Release APK: `app/build/outputs/apk/release/app-release.apk`
- Debug 与 Release 均已集成 R8 代码混淆与资源精简配置；混淆映射表位于 `app/build/outputs/mapping/`。

### ADB 快速安装
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 运行单元测试
```bash
# Windows
.\gradlew.bat :app:testDebugUnitTest

# Linux / macOS
./gradlew :app:testDebugUnitTest
```

---

## 📐 技术架构

```
com.suzu.test
├── accessibility/   # 无障碍监听与前台宿主解析 (AccessibilityStateMonitor / BallForegroundResolver)
├── control/         # 富文本与 CommitContent 对照测试基准
├── db/              # Jetpack Room 核心数据库 (ResourceDao / CategoryDao / RecentDao)
├── floating/        # 悬浮球、边缘手势与浮动搜索框控制层
├── ime/             # 输入法服务、视图适配器、主题、多分支图片投递引擎 (ImageSender)
├── provider/        # 安全 FileProvider (DiagnosticFileProvider)
├── resource/        # 资源导入导出服务、ZIP 解析器、去重哈希工具
│   ├── exportpkg/   # 跨端规范 ZIP 导出
│   ├── importpkg/   # 跨端规范 ZIP 导入
│   └── similar/     # 相似图片清理 (DCT / pHash / BK-Tree / 动图时间采样)
├── storage/         # 临时缓存清理与私有存储管理
└── ui/              # 业务页面与 ViewModel
```

- **数据流与架构**：资源库、导入等页面使用 ViewModel 与 `StateFlow`。系统服务链路不属于页面 MVVM：IME 交接由 `ImeHandoffCoordinator` 管理，无障碍服务负责系统窗口、输入框和键盘操作，具体边界与后续拆分见 [Android 架构说明](docs/ANDROID_ARCHITECTURE.md)。
- **持久化层**：采用 Android Jetpack Room 统一管理本地资源与关系关联，保证 ACID 事务与级联操作可靠性。
- **图像管线**：Glide 4.x 进行高性能位图加载与内存缓存；在像素层通过 `copyPixelsToBuffer` 提取原始 RGBA 进行跨端无损 MD5 校验。
- **投递策略引擎**：内置 CommitContent 标准协议、搜狗私有命令兼容分支（H1β）、剪贴板自动注入与定向分享 Fallback，最大限度提高不同聊天客户端下的直发成功率。

---

## ⚠️ 已知限制与免责声明

1. **客户端兼容性说明**：
   - 表情的直接插入与发送受第三方社交客户端（如微信、QQ、TIM 等）各版本私有实现与富媒体协议规范的限制。
   - 部分平台可能由于自身输入框限制或协议更新而无法直接上屏，SuzuEmojy 会自动回退至剪贴板注入或系统分享机制。此能力无法保证永久在所有第三方应用各版本中均持续可用。
2. **免责声明**：
   - 本项目为独立个人/开源研制软件，未获得任何第三方社交平台的官方授权或合作。
   - 使用本项目过程中请严格遵守各相关平台的用户服务协议与法律法规，因使用本软件产生的一切相关后果及风险由使用者自行承担。

---

## 📄 开源协议

Copyright (c) 2024-2026 SuzuEmojy。

本项目遵循 [GNU General Public License v3.0（GPL-3.0-only）](LICENSE) 许可协议开源。

---

## 👥 交流与支持

- **开发者**：[IxinorTyan](https://github.com/IxinorTyan)
- **项目仓库**：[IxinorTyan/SuzuEmojy_Android](https://github.com/IxinorTyan/SuzuEmojy_Android)
- **表情资源分享站点**：[suzuemojy-share.pages.dev](https://suzuemojy-share.pages.dev/)
- **反馈与交流 QQ 群**：`834586488`
