# APK 默认打包配置与瘦身记录

## 1.9.0（100042）

使用 `./build-release.ps1 -NoOpen` 对比两份已经过 Zopfli 压缩、对齐和签名的 ARM64 正式包。

| 项目（APK 内字节） | 优化前 | 优化后 |
| --- | ---: | ---: |
| resources.arsc | 1,057,052 | 375,904 |
| res/ | 585,515 | 369,086 |
| libsuzu_resize.so | 1,062,960 | 737,055 |
| 整包（含其他文件、ZIP 结构及签名） | 13,138,286 | 11,873,613 |

减少 1,264,673 字节（9.63%）。两个 APK 的签名证书相同，DEX、Manifest 和其余 10 个原生库的解压内容逐字节相同。

- 在 AGP 8.2.2 中启用精确资源裁剪。应用文案默认中文，依赖库保留默认、简繁中文和英文资源，其他语言的控件文案回退到默认值。增加语言支持时同步更新 `app/build.gradle.kts` 的 `resourceConfigurations`。
- 最低版本 Android 8.0 已支持自适应图标，移除旧版普通和圆形 PNG，保留两套自适应入口。五档前景图转为无损 WebP，已对比 APK 内的 RGBA 像素。
- 沿用[共用缩放核心和 Cargo.lock](https://github.com/IxinorTyan/SuzuEmojy/tree/54706961756ebe5aece38325347e0eb95dc98548/native/resize)，只调整 Android 编译参数。保留异常展开和 16 KiB 段对齐。

日常构建直接使用仓库中的库。更新缩放核心时，在 Android 仓库根目录运行以下 PowerShell（同级放置 SuzuEmojy 仓库，Rust 1.99.1 GNU 工具链已安装两个 Android 目标，`ANDROID_NDK_HOME` 指向 NDK r27c）：

```powershell
$out = Join-Path $env:TEMP 'suzu-resize-android'
$bin = Join-Path $env:ANDROID_NDK_HOME 'toolchains/llvm/prebuilt/windows-x86_64/bin'
$env:CARGO_PROFILE_RELEASE_LTO = 'fat'
$env:CARGO_PROFILE_RELEASE_OPT_LEVEL = 's'
foreach ($arch in 'aarch64','x86_64') {
    $triple = "$arch-linux-android"
    $dest = if ($arch -eq 'aarch64') { 'resize/jniLibs/arm64-v8a' } else { 'resizeTest/jniLibs/x86_64' }
    Set-Item "Env:CARGO_TARGET_$($arch.ToUpperInvariant())_LINUX_ANDROID_LINKER" "$bin/${triple}26-clang.cmd"
    cargo +1.99.1-x86_64-pc-windows-gnu rustc --manifest-path ../SuzuEmojy/native/resize/Cargo.toml --locked --release --target-dir $out --target $triple -- -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--icf=safe -C link-arg=-Wl,--pack-dyn-relocs=android
    if ($LASTEXITCODE) { throw "$triple build failed" }
    Copy-Item "$out/$triple/release/libsuzu_resize.so" "app/src/$dest/"
}
```

验证：306 项 Release 单元测试通过；x86_64 模拟器的隔离包通过 3 项 `EdgeAuditTest`，其中 9 组缩放样本与 Windows 预期结果一致。另用开启裁剪的模拟器 Release 测试包检查首页、工具箱、调整图片尺寸、键盘设置和关于页。未在 ARM64 真机上回归。

---

2026-09-18，以当时工作区代码重新构建基线，保留原有功能、依赖和源码。

## 改动

- Debug 和 Release 默认启用 R8（`isMinifyEnabled`）和资源裁剪（`isShrinkResources`），共用优化与保留规则，无需额外参数。
- 保留 `ImportSummary` 的类名和成员，保护 `SavedStateHandle` 序列化状态恢复。
- 保持现有签名、应用 ID、版本号、数据库结构和发送诊断逻辑。

## 同一份业务代码的实测结果

| 构建 | 字节数 | MiB |
| --- | ---: | ---: |
| 未优化基线 | 5,840,590 | 5.57 |
| 仅 R8 | 2,952,983 | 2.82 |
| R8 + 资源裁剪 | 2,866,783 | 2.73 |

最终减少 2,973,807 字节，约 50.9%。主要收益来自 DEX，资源裁剪额外减少 86,200 字节。

## 已验证

- 各阶段 `:app:assembleRelease :app:testReleaseUnitTest` 成功，Release 必要 Lint 检查通过。
- 92 项单元测试通过，无失败、错误或跳过；后续阶段复用了未变化的测试输入结果。
- 基线与最终 APK 的 `aapt dump xmltree ... AndroidManifest.xml` 输出一致。
- `apksigner verify --print-certs` 验证通过，基线与最终 APK 的签名证书相同。
- 在最终 APK 的 DEX 中核实了 28 个组件、自定义控件、数据库及状态类，无缺失。
- 合并的 R8 配置包含 Room、Glide 和 ViewModel 的依赖保留规则。
- R8 自动移除了未引用的 `MediaStoreImageLoader` 和 `CategorySwipeTouchListener`，未删除源码。

## 功能验收

用户已确认优化后的 Release 测试完成、没有问题，并要求将优化固化为默认打包配置。
以下保留为后续版本的回归清单。Debug 保留可调试属性和 `BuildConfig.DEBUG=true`，
与 Release 共用瘦身配置，但并非字节相同的安装包；上述 Release 验收不代表对新增优化 Debug 的真机验收。

- 覆盖安装：已有数据库、资源、分类、偏好设置及授权保持正常。
- 输入法：唤出、切换、分类翻页、搜索、最近使用、静态图和 GIF 发送。
- 发送兼容：QQ/微信等目标应用接收、失败转发、URI 访问和缓存清理。
- 悬浮球、边缘手势、无障碍服务和白名单。
- 导入导出、相册权限、分类管理、相似图片清理。
- 各设置页、自定义控件、深浅主题、导入页面进程重建后的状态恢复。

## 产物和回退

当次基线、仅 R8 和最终 APK 存于 `app/build/apk-optimization/`，目录内同时保存
体积数据、Manifest 对照、基线测试结果和最终 `optimized-mapping/` 混淆报告。
这些是被 Git 忽略的构建产物，执行 clean 前应另行留存；排查崩溃必须使用对应 APK 的 mapping。

默认打包命令（PowerShell，在项目根目录运行）：

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

产物分别为 `app/build/outputs/apk/debug/app-debug.apk` 和
`app/build/outputs/apk/release/app-release.apk`。对应混淆报告分别位于
`app/build/outputs/mapping/debug/` 和 `app/build/outputs/mapping/release/`。

若后续真机回归异常，可先关闭 `isShrinkResources` 隔离资源问题；需要完整回退时同时将
`isMinifyEnabled` 与 `isShrinkResources` 设为 `false` 并重新构建。
