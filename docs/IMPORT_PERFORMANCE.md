# Android 导入与精确查重

## 持久化身份索引

主库升级到 Room v6，只增加 `resources(pixel_md5)` 和 `resources(width, height)` 索引。图库翻新保留 wire 身份的查重先按像素索引选资源，再按完整状态键查询，避免遍历 `lan_sync_state`。

`filesDir/import-identities-v1.db` 保存可重建的本地派生数据，不参与 ZIP 导出、同步或替代主库身份：

| 表 | 查询键 | 绑定版本 |
| --- | --- | --- |
| `gifs` | 完整 GIF 正文 MD5、正文长度 | 本地文件名及文件版本 |
| `sends` | 返回图片的像素 MD5 | 原图路径、原图 MD5、原图版本、发送缓存路径及版本 |
| `send_discovery` | 发送缓存路径 | 已完成关联扫描的文件版本，包括孤立缓存，避免反复整库扫描 |

版本包含设备、inode、大小和修改时间等信息。新 GIF 入库记录正文身份，图库分享和 IME 生成静态发送 GIF 时立即记录发送关系。启动维护和首次需要时补齐旧文件；重启复用已完成记录，旧 GIF 不重复解析，旧发送缓存不重复解码。旧图库按主键分批读取，每批 64 项；图片读取和解码不占用后台主库写事务。新增发送缓存只补齐新关系，不重新解码整库。

实际匹配继续读取候选验证，不把 MD5 命中直接当成内容相同。发送回收仍保留像素逐字节验证和歧义拒绝，不合并多个原图产生的相同有损结果。缓存删除、原图修改或资源删除后不能继续复用旧匹配。资源删除、翻新及同步删除清理相应派生记录；主库始终决定资源是否存在。

## GIF 正文精确匹配

本地普通图片导入按 GIF 块结构识别结束位置，匹配至结束标记的每个编码字节。调色板、画布、帧矩形、延时、循环、扩展和压缩数据均须一致，仅忽略结束标记之后的非 GIF 附加数据。截断文件、第二个完整或截断 GIF 不走该别名匹配；不是解码后的相似度去重。

已有原图和 `f:<完整文件MD5>` 保持不变。资源包和局域网输入不使用本地 GIF／发送别名，因此不同 wire 身份仍按原有协议处理。历史重复文件不会自动删除。

## ZIP 导入

ZIP 与相册／文件夹复用 `forEachPreparedInOrder`、`ImportPerformanceProbe` 和 `ImportPreparationBudget`：按手机测评、可用内存和温度选择有界并行预处理，消费端仍按包内顺序逐项提交。关键词与资源在同一短事务提交；分类夹、图标、重复项使用次数和 `preserves_order` 语义保持不变。

新增图片使用正式资源作为结果预览，不再复制一份源图到缓存；重复项和解码失败项仍保留源图预览。预览清理只删除 `cacheDir/import_previews` 下的文件，不删除正式资源。取消后等待预处理子任务结束再关闭 ZIP，未提交的暂存文件继续清理。

## 回归

隔离构建（不覆盖正式安装，且不包含无关 WebP 实验）：

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest '-Pandroid.overridePathCheck=true' '-PlanSyncTestOnly=true'
```

安装测试应用及测试 APK 后运行 `ImportIdentityIndexTest`、`ImportPipelineTest`、`ImportCategoryIconsTest`、`SendRoundtripTest`、`LibraryRefurbishTest`、`PackageOrderTest` 和 `LanSyncMigrationTest`。

`ImportIndexRestartTest` 需要分两次 instrumentation 启动：先 `class=com.suzu.test.ImportIndexRestartTest#writeFixture, restartPhase=write`，停止测试应用后再运行 `#readFixture, restartPhase=read`。测试核对不同进程 PID，旧 GIF 解析次数和发送缓存解码次数为零，并实际回收发送文件。

测试覆盖 GIF 附加尾部、正文差异、截断／连续 GIF、预处理领先和并发提交、候选替换与删除、v5→v6 保留数据及实际查询计划、ZIP 批内去重／关键词合并、排序和安全预览清理。模拟器结果不等同于手机真实图库的端到端耗时或微信现场验收。

### 2026-12-11 验证结果

- Java 17 下 `testReleaseUnitTest`：46 个测试类、300 项测试，零失败。
- Android x86_64 隔离模拟器：上述导入、图标、回收、翻新、排序和迁移回归共 52 项通过；另含图库分享测试。
- 分两次启动的重启检查：写入和读取两阶段各 1 项通过，PID 不同，旧 GIF 解析和旧发送缓存解码计数均为零。
- `assembleRelease` 成功；正式包签名校验通过，包名 `com.tencent.qqpinyin.suzu`，版本保留 `1.8.5 / 100038`，未发布。
- 普通完整 `androidTest` 集仍有既有 `AnimWebpSpikeTest` 的 `WebpImage`／`WebpDecoder` 缺失依赖。导入管线和分类图标测试移至 `refurbishAndroidTest`，正常测试配置仍包含它们，也可在 `lanSyncTestOnly` 隔离配置下独立运行；本次不修改无关实验依赖。
