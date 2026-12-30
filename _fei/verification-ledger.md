# 验证台账

每次跑 verify 追加一条。规则：只追加，不修改历史条目。
任何「已完成」的声明都必须能在这里找到对应条目；找不到就是没验证。

## 2026-12-28T11:39:31.386Z — changed

- 仓库 `AIPlayer-Compose-UI` · 分支 `main` @ `21183c291e47`（工作区有未提交改动） · 并发 4
- 结果：**全部通过** · 0/0 · 0.0s
- 运行：
- 没有发现任何测试入口（无 npm test / pytest / go test / cargo test / make test）。本次只有静态检查，改动等于未验证。
- 改动落在被测源码目录，纳入 0 个会起进程的测试（它们不 import 被测模块，靠 import 反查抓不到）。
- 以下改动没有任何测试依赖它，本次无法自动验证：app/src/debug/java/com/afeicn/aiplayer/ui/PreviewGalleryActivity.kt, app/src/main/java/com/afeicn/aiplayer/AppContainer.kt, app/src/main/java/com/afeicn/aiplayer/CrossSourceSearch.kt, app/src/main/java/com/afeicn/aiplayer/DeepSeekLinkExtractor.kt, app/src/main/java/com/afeicn/aiplayer/EpisodeList.kt, app/src/main/java/com/afeicn/aiplayer/MainActivity.kt, app/src/main/java/com/afeicn/aiplayer/OnlineSearchEngine.kt, app/src/main/java/com/afeicn/aiplayer/ParallelHlsDownloader.kt, app/src/main/java/com/afeicn/aiplayer/SearchResultsParser.kt, app/src/main/java/com/afeicn/aiplayer/SearchRule.kt, app/src/main/java/com/afeicn/aiplayer/SearchRuleDetector.kt, app/src/main/java/com/afeicn/aiplayer/SubscriptionPipeline.kt, app/src/main/java/com/afeicn/aiplayer/ViewModels.kt, app/src/main/java/com/afeicn/aiplayer/ui/ScreenPreviews.kt, app/src/main/java/com/afeicn/aiplayer/ui/Screens.kt, app/src/test/java/com/afeicn/aiplayer/LiveSourceProbeTest.kt, app/src/main/assets/source_catalog.json, app/src/main/java/com/afeicn/aiplayer/KubbVideoAdapter.kt, app/src/main/java/com/afeicn/aiplayer/SourceCapabilityProbe.kt, app/src/main/java/com/afeicn/aiplayer/SourceCatalogSync.kt
- 改动反查：命中 0 / 0 个测试。未命中的测试本次未运行。

## 2026-12-28T19:42 — 手动补充（Gradle + 真机截图）

- 修复：`Screens.kt:1406` 的 `PrimaryPill` 未传宽度，内部 `fillMaxWidth` 把 `weight(1f)` 的说明文字挤成一列竖排（成功源清单卡片，真机截图暴露）。
- 运行：`./gradlew testDebugUnitTest assembleDebug` → BUILD SUCCESSFUL（42 tasks，7 executed）。
- 真机 `172.16.0.53:44299`（25019PNF3C）：`install -r` 成功，启动无崩溃。
  - 成功源清单卡片：说明文字 bounds [90,1348][652,1416] 单行；手动同步按钮 [754,1355][912,1412] 居右，无重叠；截图肉眼确认。
  - 管理模式管理栏（Screens.kt:1355 同类调用点）：完成 [484,365]、删除选中 (1) [716,365]，渲染正常。
- 未验证：`LiveSourceProbeTest` 联网探测本轮未复跑（需 `LIVE_PROBE=1` 与公网）；Compose 渲染无自动化测试，本轮靠真机截图确认。

## 2026-12-28T19:50 — T-0025 下载页批量操作（Gradle + 真机截图）

- 改动：OfflineDownloadRules.kt（`batchTargets`）、ViewModels.kt（`pauseAll`/`resumeAll`/`retryAll`）、ui/Screens.kt（批量栏）、MainActivity.kt（接线）、OfflineDownloadRulesTest.kt（新增 1 用例）。
- 运行：`./gradlew testDebugUnitTest assembleDebug` → BUILD SUCCESSFUL；`OfflineDownloadRulesTest` 33 用例 0 失败（含新增 `batchTargetsSelectIdsByAllowedAction`）。
- 真机 `172.16.0.53:44299`：`install -r` 成功。下载管理页截图确认——
  - 「下载中」tab：全部暂停 / 全部开始 右对齐，0 目标时置灰（/tmp/dl_active.png）。
  - 「失败」tab：全部重试 (5) 高亮可用（/tmp/dl_failed.png）。
  - 「已完成」tab 无批量栏（设计如此，组头已有删整部）。
- 未验证：三个批量按钮的真机点击效果——当前下载中 0 个任务，点「全部重试」会真实启动 5 个下载（动用户的网络和磁盘），没有代点。目标筛选有单测覆盖，单条暂停/继续/重试路径为线上已有逻辑，批量只是按筛选结果循环。

## 2026-12-28T19:52 — T-0026 失败 tab 全部删除（Gradle + 真机点测）

- 改动：ui/Screens.kt（失败 tab 批量栏加「全部删除 (n)」，error 色）、MainActivity.kt（接线到既有 `pendingEpisodeDelete` 确认弹窗，确认后 `removeBatch`）。
- 运行：`./gradlew testDebugUnitTest assembleDebug` → BUILD SUCCESSFUL。
- 真机 `172.16.0.53:44299`：失败 tab 显示「全部重试 (5)」「全部删除 (5)」（/tmp/dl_failed2.png）；点「全部删除」弹出「删除 5 集？将删除 5 集离线缓存，共 0 B」确认框，点「取消」后 5 条失败任务仍在（uiautomator 复核）。
- 未验证：确认框点「删除」后的实际删除（会真删用户的 5 条失败任务，未代点；删除路径与「删整部」共用的 `removeBatch`，该路径线上已有）。

## 2026-12-29 · T-0031 独播库 base64 混淆流地址

- 跑过：`./gradlew testDebugUnitTest assembleDebug` 退出码 0；WebLinkResolverTest 34 tests / 0 failures（新增 base64 解码、候选接入+referer、非流内容忽略 3 条）。首跑 2 失败（正则漏 JSON 引号键），修复后复跑全绿。
- 真机（172.16.0.53，新 transport adb-798561d6-m18BVH）：失败 tab 全部重试 → 下载中 (1) → 已完成 (1) 528.7 MB → 播放进度前进、画面正常（/tmp/player.png）。
- 没跑：`_fei/verify.mjs`（不识别 Gradle 入口，沿用 gradle 直跑）；其他混淆站点抽样。

## 2026-12-30 · T-0034~T-0038 AI 自定义端点 / 设置页 v3 / 新订阅源 / 发现页下载入口 / 清单协议

- 跑过：`./gradlew testDebugUnitTest assembleDebug` 多次退出码 0（含 767 条既有单测）。新增 `AiEndpointTest` 9 条（地址规范化 4 + 测试结果解读 5）、`SourceCatalogSyncTest` 4 条（http/https 都收、非 http 丢掉、partial 丢掉、末尾斜杠去掉；`TEST-com.afeicn.aiplayer.SourceCatalogSyncTest.xml` tests=4 skipped=0 failures=0 errors=0）。
- 真机（172.16.0.53，transport adb-798561d6-m18BVH）：`adb install -r` Success。设置页 v3：/tmp/v3-1-home.png（主页三张摘要卡，「共 6 个站点 · 4 个长期不可用」红色段单独着色）、/tmp/v3-2-sources.png、/tmp/v3-4-downloads.png、/tmp/v3-5-parse.png、/tmp/v3-3-backhome.png（系统返回键回主页不退出设置）。发现页：/tmp/t0038-1-discover.png 顶栏出现下载钮 → /tmp/t0038-3-downloads.png 进入下载管理。清单：/tmp/t0039-1-catalog17.png 显示「17 个已核验来源」（放开 http 前是 14）。
- 订阅源判定：`python3 -I /tmp/srccheck/verify_stream.py` / `verify_maccms.py` 逐条退出码 0；每条跑 `--seg-index 0/2/5`（或 0/3/7）确认分片大小随分片变化；搜索侧跑双片名对比确认 wd 生效。
- 没跑：`_fei/verify.mjs`（不识别 Gradle 入口，沿用 gradle 直跑）；qwen 端点的真机「测试连接」（需用户 Key，DeepSeek 端点已点通）；发现页提交下载后角标数字增长（当时设备上 5 个老源全部网络异常，搜索 0 条，没有结果卡可点）；新 12 条源在 App 内的实际搜索与播放。
