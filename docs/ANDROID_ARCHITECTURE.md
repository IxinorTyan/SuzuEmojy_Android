# Android 架构说明

Android 版继续使用现有的单一 `:app` 模块。先用实际业务边界拆开跨组件流程；包、Activity、Service 的数量不作为重构是否完成的标准。

## 已落地：键盘交接

- 悬浮球或边缘手势发起常规切换，悬浮搜索交回之前保存的聊天窗口，键盘退出按钮可以明确请求切回并显示原键盘。三个入口共用 `ImeHandoffCoordinator`。
- 协调器是活动请求、轮询、超时、重试与取消的唯一所有者。无障碍服务把窗口/编辑器观察、输入法选择和恢复动作接入协调器，不再维护另一套交接任务。系统回调仍由 IME 和无障碍服务接收。
- 普通收起键盘与显式切回是两条不同路径：普通收起只恢复选择，不重新弹键盘。真机兼容规则和验收路径见 [悬浮搜索回归清单](SEARCH_OVERLAY_REGRESSION.md)。

## 已落地：键盘窗口状态

- `ImeWindowTracker` 合并经过校验的系统窗口快照和自家 IME 生命周期。悬浮球、边缘手势、悬浮搜索从同一份状态读取可见性和键盘上沿，不再同时消费广播和服务回调。
- 自家 IME 隐藏后仍保留 200 ms 的残留窗口保护。窗口读不到时保留上次观测到的可见性和边界：仅悬浮球继续沿用检测失败时允许显示的规则，白名单仍优先；搜索和手势不把观测失败当成键盘收起。

## 已落地：App 内界面层

- **主题和设计变量**：应用页面沿用 `Theme.SuzuApp`。浅色和深色的语义颜色在 `values/ui_colors.xml` 和 `values-night/ui_colors.xml`，文字、按钮、卡片和间距基准在 `ui_styles.xml`。新增页面优先使用这些资源；输入法与悬浮层不引用 App 页面主题。
- **通用组件**：`view_suzu_page_heading` 提供返回、标题和可选副标题。`SuzuDisclosureLayout` 接收头部和 `SuzuRevealBody` 两个子项，统一管理外壳、展开动画、箭头、无障碍状态以及系统关闭动画的行为。资源库与设置页权限卡共用这两套组件。带滚动列表的内容可配置最大展开高度；无上限的内容由页面外层滚动。
- **操作面板**：`SuzuSheetDialog` 与 `view_suzu_sheet` 统一 App 内底部面板外壳、圆角、标题、可选图片预览、关闭和系统栏间距。`SuzuActionMenu` 绑定有独立 ID 的 `SuzuAction`，统一图标行、分组、危险操作颜色、滚动高度和行内长按，不依赖显示文案分发业务。资源长按、分组长按、批量操作及批量归类共用此组件；分享软件网格使用同一外壳。业务动作与二次删除确认仍由页面负责，IME 预览与悬浮层不迁入 App 主题。
- **图库交互**：普通模式单击资源直接分享；“详情”放在资源长按菜单，继续传入当前列表 ID 与起始位置，保留详情翻页及返回定位。多选时单击只切换选择，排序时不分享。菜单中的分享行长按仍切换原图／单帧 GIF，且不关闭面板。
- **页面组合**：`activity_library` 引用独立的 `view_library_category_picker`；分类栏和封面网格共用 `LibraryCategoryCoverView`。分类选择、长按操作及捏合列数仍由资源库负责，设置页仍负责记住权限项的展开状态；通用组件不读取数据库或偏好。

以后新增折叠区域，先复用组件和主题；页面代码只负责绑定内容与业务动作，避免再写一套配色、动画和状态。

## 已收敛：发送转换与本地回收判重

- 常规 IME 发送由 `ImageSender` 负责准备、回调和转发策略，`ImageDelivery` 负责输入连接命令、粘贴、剪贴板恢复和分享 Intent。诊断采样不发图。仅普通直发命令被接受后才检查是否需要延迟转发，100 ms 和 5 秒两次检查共用该次发送的状态，最多启动一次，销毁后不再启动。
- `ImageUriGrants` 按 URI 和接收应用管理显式读授权。输入法重建后再次发送同图，旧计时器不能撤销新授权。正常发送在各自最后一次授权 60 秒后撤销，只有最后一个接收方到期才清理一次性文件；原图和可复用缓存不删除。
- 图库分享和自家资源的 IME 发送共用 `StaticSendCache`，以来源路径、实际文件 MD5 和转换版本命名，不再各自维护一套单帧 GIF。缓存原子发布；发送完不删除可复用的转换结果，实验发送仍只清理自己的快照。
- `ResourceImportService` 在原有精确判重未命中后调用 `SentImageMatch`：只认现存发送缓存，并复核清洗后的尺寸、全部 RGBA 像素、当前原文件摘要和资源记录。多个原图对应同一有损输出时不自动合并。
- 缓存索引由导入服务持有并用互斥锁服务并行准备；发送缓存变化时刷新，新增入库记录增量登记，不为每张导入图片重新读取和解码全图库。事务内仍复查重复目标与来源；原图或缓存被删除、替换时保留返回图为独立资源。
- 旧图片、`sync_key`、像素/文件 MD5、数据库 schema 不迁移。该额外关联只用于普通本地导入，不参与资源包和局域网同步的身份校验。旧 `share_<fileMd5>.gif` 仍可回认；旧 IME 仅凭文件名的缓存不具备来源版本证据，不猜测恢复。
- 主界面恢复和输入法显示共用十分钟检查间隔，后台只回收过期的一次性发送文件和发送快照。启动时另清理超过一天的导入、选图和局域网同步暂存。
- 启动时复用完整图库索引遍历，按资源 ID 清理失效的相似图指纹。对 `cache/send/gif_output/` 和旧版 `share_<fileMd5>.gif`，仅回收超过一天且当前图库已无对应来源的转换文件和过期的转换半成品。手动清理同样保护有效发送关系和近期暂存，通过 Glide 和 SQLite 清理可重建的缓存，显示实际释放量。

设备侧回归类为 `com.suzu.test.SendRoundtripTest`，放在 `src/refurbishAndroidTest`，可用隔离包名 `-PlanSyncTestOnly=true` 构建运行。涵盖实际分享与 IME 准备、透明度和渐变色返回、旧哈希、歧义、像素差异、并行导入、清缓存与同步身份。模拟器结果不代替真实微信／QQ 的额外转码验收。

## 已接入：主包微信动态令牌发送（1.8.5）

- 普通 IME 图片点击由 `ImageSendRoute` 按准确包名选择：微信 `com.tencent.mm` 走 `WeChatImageSender`；QQ/TIM 走既有搜狗命令；其他应用走既有默认粘贴。此路由不按微信小版本拦截，也不读取分享白名单来改走分享。
- `WeChatImageSender` 持有输入会话、预认证、待发图片及业务回执关联；仅匹配发送成功回执后更新使用记录，不因认证/图片错误自动转搜狗或补发。正式键盘不显示实验面板。
- `WeChatTokenService` 在私有 `:wechat_token` 进程中运行原生认证；`TestApplication` 在该进程不初始化图库数据库及维护任务。主包使用自己的安装身份和私有缓存，不读取其他输入法凭据。
- 最多 4 个令牌候选经 Android Keystore AES-256-GCM 加密存入 `noBackupFilesDir`，跨输入会话仍需微信检查通过；认证时可暂存一张用户选择的图片，会话结束即取消。
- 10 个 ARM64 原生库已纳入 `app/src/main/jniLibs/arm64-v8a`，不依赖外部 APK 或原生库路径参数；所有构建类型共用主源码及 JNI 桥接保留规则。运行库压缩存入 APK，安装时解压；双击打包默认额外执行无损压缩。构建来源与授权限制见 README，实验构建仍使用独立包名。
- 主包已在微信 8.0.77 / 3160 真机验证无确认框发送成功；QQ/TIM/其他应用本轮只有路由单测，不作为实发验收结论。细节见 [微信发送记录](WECHAT_SEND_EXPERIMENT.md)。

## 图库写入和同步

- `LibraryTabs` 统一键盘、独立测试悬浮窗和相邻页预加载的单次查询。前 200 张、前 24 张和分组首图都由 SQL 限量读取；图库页继续观察带筛选条件的 Flow。最近页和设置使用同一上限，`RecentDao.recordUsageAndTrim` 一次事务更新使用次数、最近记录并裁剪，同毫秒按最后写入优先。
- 图库页、详情页的单图编辑共用 `ResourceEditDialogs`。关键词替换、追加、移除分别调用 `ResourceDao` 的对应操作，使用 `KeywordUtils` 保持大小写和去重语义。分组页的过滤与搜索只由 `LibraryViewModel.getCategoryFlow` 提供。
- `CategoryDao.saveName` 在事务内查重，新建分组和导入统一按 `append` 追加。单独改名和换图标只写对应列，避免旧弹窗覆盖导入或同步更新的其他字段。同步整组更新仍基于事务内重新核对过的快照。
- `ResourceDeleteHelper` 管进度和取消，`ResourceDeletion` 处理一批记录和文件。勾选连带删除时，在删除事务内再查分组归属，只删除该组独占的图片。直接删除选中的图片不受此规则限制。批量删除分组只移除分组及关联。
- 图库页和详情页都通过 `ResourceCategoryDao.saveAssignments` 保存选择。事务只处理弹窗列出的分组，保留弹窗打开后由其他入口新增的分组。批量归类和普通导入共用 `addResourcesToCategoryBatch`，已有关联不重写，计数只包含新增关联。
- 分组展示、预加载、导出和同步沿用资源的全局顺序（`resources.sort_order ASC, id DESC`）。旧关系排序值只为兼容保留。用两条排序值为 10、20 的关系测试：原图库页、详情页、批量分别写入 21、9、9，三者展示和清单相同；统一后均写入 9。调整显示顺序请使用 `ResourceDao`。恢复旧包、保序包和局域网合并仍按各自格式写入关系。
- `resource/sync` 中的 `SyncKey` 统一 PNG 像素和 GIF 原文件标识；`SyncLibrary` 表达有序清单，`SyncAssets` 计算缺失图片和图标，`SyncPlan` 校验目标分组映射、待传资源和跳过项。跳过的图片不算删除。局域网仍由 Windows 根据共同版本三方合并，冲突按原规则由电脑裁决。
- `SyncMerge.reconcile` 从共同清单（首次为 null）和两端当前清单计算两份 `SyncPlan`，同时列出图片或分组删除与编辑、名称、图标、重名和顺序冲突。调用方指定优先端，独立增删的关键词与归类按集合合并。计算不读写数据库、文件或网络。当前局域网只下发合并结果，没有三份输入，不在手机上再次合并。
- 传入两端跳过键的并集 `held`，来源不完整时用 `incomplete` 延后单边分组删除。校验后以双方确认的计划调用 `nextBaseline(previous)`，为跳过项保留原有记录。下轮用这份历史清单并传入上轮的 `previouslyHeld`，避免将恢复项的本地位置误判为共同排序。历史清单不用于发包。
- `SyncMergeTest` 覆盖优先端互换、同名分组映射、关键词、排序、损坏恢复与 35,000 条上限；`SyncRecoveryTest#twoAndroidLibrariesCanMergeAndApplyWithoutWindows` 使用两个独立的 Room 图库双向打包、提交、再次对账。
- `LanReconciliation` 负责交换设备标识、协商清单和展示进度，`LanExchange` 对接局域网消息、收发和回执。`SyncPlan.resourceChanges` 根据本地顺序和已校验清单决定删除、保留和最终排列，独立于文件和 Room。
- `SyncExecutor` 执行已协商的计划，只通过 `SyncExchange` 交互。打包与接收可以并行，先收后发；打包任务退出并发送完后释放发送 ZIP，校验暂存完成后释放接收 ZIP。交换方只在收发调用期间使用这些文件。无差异时不创建 ZIP。
- 未收到对端提交确认则退出并回收暂存；确认后完成本地事务并回报，取消也不能把已提交的图库当成失败清理。`CommitFailure.applied` 区分本地提交失败与提交后回执丢失。重试从新快照和共同历史重新对账。`SyncExecutorTest` 覆盖取消、无效跳过项、旧包确认丢失、本地并发修改和回执丢失。
- `resource/sync/AndroidSyncLibrary` 生成清单后，增量 ZIP 从同一快照取所需原图、分组关系和图标，保留 v1 分组引用序号。自动缩小有同步历史的图片时，`WireOriginals` 保留原图身份，详见 [图库清洗](library-refurbish.md)。手动导出仍以实时图库为准。
- `SyncFileCheck` 每次同步首次读取全部传输原图。只在本轮内复用已通过校验、且校验前后文件状态稳定的结果。提交前核对设备号、inode、大小、mtime 和 ctime；刚写入、校验失败或状态改变的文件重新检查。图标单独校验。文件校验在 Room 写事务外，提交事务内重新比对分组、资源、关联和保留原图记录，沿用最新使用次数与时间。
- `SyncBaseline` 按电脑保存共同版本号、分组映射与历史索引。快照过期则停止提交。`SyncHistory` 在写事务外压缩清单和跳过键，以不超过 128 KiB 的文本块写入现有 `lan_sync_state`。索引、数据块、版本、映射和图库在同一事务提交。只保留本轮及其共同前一版，不备份图片、缓存或本地行号。
- 独立对账用 `AndroidSyncLibrary.common(before, revision)` 匹配对端版本，将返回的清单和跳过键交给 `SyncMerge`，提交时将同一个匹配结果传给 `apply`。回退只改变比较起点，不把本机当前图库替换成历史快照。首次确认丢失可从空历史重试，其他未匹配版本停止独立合并。旧版只有版本号时，先按原局域网协议完成一次无跳过的同步建立历史。
- `SyncHistoryTest` 覆盖旧版升级、前一版重试、跨设备隔离、分块缺失和满库轮换。`SyncRecoveryTest` 验证强停与事务回滚后的历史，`LanSyncWindowsTest` 验证电脑先提交后掉线、坏图跳过和恢复。
- `SyncFiles` 负责 ZIP 和校验，`SyncWorkers` 提供并行文件处理，旧版资源包的 2 GiB 上限由 `ReceivedPackageValidation` 定义。图库和导入导出不引用局域网客户端。原有数据库表名、版本键、回收目录和双端协议保留。
- `SyncFileRecovery` 在接收图片或新图标前登记批次号和进程标识。图库事务同时移除暂存标记，按每批 256 个文件登记需移到 `lan-sync-trash/<版本号>` 的旧图。提交后文件移动或索引清理失败时保留记录，下次启动重试。启动只回收其他进程遗留的已登记批次，保留仍有引用的文件。旧版本未登记的文件不按前缀猜测删除。中断后重新同步仍走原有版本对账。

传输 ZIP 使用进程标识区分归属。启动时 `CacheCleanManager.cleanAbandonedImports` 立即清理前一进程的传输包，跳过本进程正在使用的包；旧格式仍按一天的期限清理。图库回收目录不属于临时缓存。

进程重启回归：在隔离模拟器运行 `SyncRecoveryTest#restart`，传入 `-e recoveryPhase transfer`（收到 ZIP 后尚未暂存）、`stage`（已暂存未提交）或 `afterCommitted`（已提交但回收目录不可用）。待 `run-as com.tencent.qqpinyin.suzu.lansynctest cat files/sync-restart-test/ready` 返回对应阶段，强停隔离包，再以 `checktransfer`、`checkstage` 或 `checkafterCommitted` 运行同一方法。每次校验连续执行两次恢复。单独运行 `rollbackLeavesNoRetirementOrUncommittedFiles` 验证 SQLite 回滚。

连续对账回归：`SyncContinuityTest` 在两个独立 Room 内存库与私有目录间交换实际 ZIP。大图库用 1,862 张 3×3 合成 PNG，跨两批回收 257 张，双向各新增一张后在主端提交时断开，重试只补缺图。另一用例连续 19 轮，覆盖双端编辑、三次丢失提交确认、单端重排和坏图恢复。各轮核对历史、资源引用和暂存记录。这里验证条目数量和一致性，不代表真机吞吐或真实网络表现。

回归：隔离包运行 `PackageOrderTest`、`ImportIdentityIndexTest`；`LanSyncWindowsTest` 需要 Windows 测试进程提供配对参数，未提供时会跳过。双向对账和大文件分别使用 `SUZU_LAN_RECONCILIATION_TEST=1`（`syncFixture`、`retryFixture`）和 `SUZU_LAN_STREAMING_TEST=1`（`streamFixture`）启动 [Windows 测试服务](RESOURCE_PACKAGE.md)。

## 接下来要收敛的边界

### 1.8.5 收尾检查：已修复的预览边界

- `KeyboardPreviewController` 组合真实 `view_ime_keyboard`、`KeyboardTabBar`、`ImeTabDropdownController` 与 `CategoryPagerAdapter`，替代设置页独立网格。`KeyboardLayoutApplier` 是实际输入法与预览的共同尺寸、按钮和位置规则入口，避免分类栏再次漏出预览。
- 预览使用真实图库分类但不发送图片、不保存 IME 导航、不消费全局搜索状态；设置仍由原页面保存。预览生命周期负责释放分页和分类观察。
- `KeyboardSettingsPreviewTest` 的 3 项设备测试覆盖分类与展开导航、导航偏好隔离、主题/尺寸/列数/按钮配置及分享设置图标。使用 `-PlanSyncTestOnly=true` 的独立 `.lansynctest` 包；该测试配置不打入 ARM64 认证库，便于 x86 模拟器运行，不能用于认证验收或用户交付。正常构建仍包含全部原生库。

### 仍存在的边界：检查结论，不代表已经重构

1. **分享白名单设置与实际行为脱节**：`SettingsAppearanceActivity` 仍提供 `ShareWhitelistActivity` 入口，后者保存 `ShareWhitelistConfig`，但生产发送代码没有读取该配置。当前路由遵循明确要求：微信新协议、QQ/TIM 搜狗、其他默认粘贴。应另行决定移除失效入口（保留旧配置），还是定义覆盖三路路由的语义；本轮不擅自改产品行为。
2. **分享目标选择**：`ShareTargets` 统一构造图片分享意图和微信、QQ、轻聊版的好友入口映射。图库按指定入口、候选列表和系统默认值选择；IME 转发只对已知好友入口指定组件，TIM 等由目标应用自行解析。仅图库的自动选择优先匹配 Telegram 的启动入口。
3. **发送准备**：平台投递和授权回收已分离，`ImageSender` 仍负责图片准备和诊断采样。微信已有令牌流程、发送尝试与缓存组件，不应重新复制这些状态机。
4. **分类图标呈现仍可进一步复用**：分类栏与展开面板分别处理文字/文件/资源图标及缩放；当前预览复用两者，没有增加第三套。后续更改图标能力时应抽共同绑定逻辑，保留两种容器各自布局。

上述未处理项不作为“全部框架化”的声明；本轮实际收敛的是预览和真实键盘之间的重复外观实现。现有交接协调器、窗口状态、底部面板、发送缓存与返回图判重组件继续复用。

### 后续迁移原则

1. **图片发送**：把发送策略选择、URI 准备与授权、平台投递和诊断分离。现有标准协议、宿主兼容分支、发送失败回退应分别有回归用例；在真机验收前不删分支或修改优先级。
2. **图库数据**：在修改收藏夹、最近使用和资源查询时逐步统一应用页面、IME 与悬浮组件的数据入口；保持现有数据库、导包协议和用户配置兼容。

每个阶段先固定现有行为，再迁移责任、删除重复路径。单元测试验证策略与状态转换；切换键盘、宿主焦点和发图结果仍要在真实设备和目标应用中验证。
