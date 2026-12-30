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

## 2026-12-30 · T-0042 热门搜索换榜点击 / T-0043 推荐流脱钩与种子指纹

- 跑过：`./gradlew testDebugUnitTest assembleDebug` 三次退出码 0（改一次跑一次）。`TEST-com.afeicn.aiplayer.DiscoverRecommendationsTest.xml` 由 13 → 18 tests、skipped=0 failures=0 errors=0（新增：种子池与热搜零重叠、指纹覆盖全池、指纹失配即作废、单种子配额、括号注解去重且季名不合并）；`TEST-com.afeicn.aiplayer.MacCmsParserTest.xml` 12 tests / 0 failures（新增元数据 HTML 残渣清洗 1 条）。
- 种子池取证：`python3 -I /tmp/srccheck/hot_check.py app/src/main/assets/source_catalog.json` 跑 12 条候选，全部 ≥6/17 个源命中（退出码 0）。
- 真机（手机 172.16.0.53 当时不在 adb 列表：`adb mdns services` 空、`adb connect 172.16.0.53:5555` 超时；改用公司 Pad `172.16.0.216:40859`，24018RPACC，横屏 3048x2032）：`adb install -r` Success。
  - 换池子后旧缓存立刻作废：/tmp/t0043-3-discover-loading.png 显示「正在挑选…」（旧缓存是上个池子 12 小时内落的，指纹失配没有复用）→ /tmp/t0043-4-reco.png 出大王别慌张2 / 仙逆剧场版 神临之战 / 仙逆，与热搜 6 条零重叠，旧的凡人修仙传 / 庆余年 不再出现。
  - 单种子配额：/tmp/t0043-9-final1.png + /tmp/t0043-10-final2.png 里完美世界 / 完美世界 剧场版 / 完美世界动画版 正好 3 张（MAX_PER_SEED=3），此前同屏 6 张里 4 张是仙逆变体。设备侧落盘核对：`run-as ... cat shared_prefs/discover_recommendations.xml` 里 `seed_stamp` = 12 条种子拼接，卡片 7 张无与热搜重叠。
  - 缓存复用：再次进发现页直接出卡片、无「正在挑选…」（/tmp/t0043-11-totop.png）。
  - T-0042 补验：点「热门搜索」第 1 条 → /tmp/t0042-5-hotclick2.png 搜索框填入「美顺与长生」、跑出「1 部作品」（来源 独播库 / 酷播），并列出被跳过的源。
- 没跑：`_fei/verify.mjs`（不识别 Gradle 入口，沿用 gradle 直跑）；括号注解去重只在单测里验（这一轮真机源健康度不同，没召回同名 `[全集]` 对，设备侧没有可观察的重复对）；手机（非 Pad）上的推荐流；`&nbsp;` 修复在真机上没有复现样本（此前那张「2026 · &nbsp;」卡来自上个池子缓存，清缓存后本轮没有再出现）。

## 2026-12-30 · T-0043 手机侧补验（172.16.0.53，transport adb-798561d6-m18BVH）

- `adb install -r` Success（手机重新出现在 `adb devices` / `adb mdns services`）。
- 换池子当次作废：/tmp/t0043-12-phone-loading.png 显示「正在挑选…」（手机上上个池子的 12 小时缓存没有被复用）。
- /tmp/t0043-14-phone-reco2.png：仙逆剧场版弑仙之战（2026·中国大陆·4 源）、仙逆（173 集·2023·4 源）、仙逆彩蛋·逆仙客栈（10 集已完结·3 源）、此刻的生活（30 集已完结·3 源）、隐瞒之事——与热搜 6 条零重叠，仙逆系正好 3 张（配额）。
- 落盘核对：`run-as ... cat shared_prefs/discover_recommendations.xml` → `seed_stamp` = 12 条种子拼接，8 张卡片（JSON 解析）：仙逆系 3、此刻的生活 1、隐瞒之事系 2，另两张是脏数据卡「动漫」（4 源）与「1 6.8 一闪一闪亮星星」（3 源）。
- 顺带发现（未修，见 T-0044）：① 有源把分类标签当片名返回，「动漫」成了一张推荐卡；② 评分前缀没从展示名里剥掉（`1 6.8 一闪一闪亮星星`）；③ 「隐瞒之事 剧场剪辑版」显示 2021 · 日本，是 `VodAggregator` 按精确同名把同名外国片合并的既有口径。
- 没跑：`_fei/verify.mjs`（不识别 Gradle 入口）。

## 2026-12-30 · T-0046 内容筛选与源级红线 / T-0047 失败提示折叠（仅到装机，真机未验）

- 跑过：`JAVA_HOME=... ./gradlew testDebugUnitTest assembleDebug -q` 退出码 0，共跑 4 次（改一次跑一次，最后一次含两项改动）。新增 `TEST-com.afeicn.aiplayer.ContentFilterTest.xml` 7 tests / 0 failures（成人分类、线路名、片名、备注四类命中；导航标签拦且「古灵精怪东南亚」放行；7 条正常片名不误伤；聚合层挡掉不适宜条目）、`TEST-com.afeicn.aiplayer.SourceContentPolicyTest.xml` 4 tests / 0 failures（样本不足不判、占比过半判、占比不过半不判、绝对数 ≥10 不看占比）。既有 `VodAggregatorTest` 等未受影响（全量 0 failures）。
- 取证（改前）：`python3 -I /tmp/srccheck/content_probe.py` 按 6 个关键词逐源搜，打印 `vod_name[type_name]`，退出码 0。结论：madouse.la / fhapi9.com / jingpinx.com / apilsbzy1.com 整库成人内容；jyzyapi.com / hongniuzy2.com / cj.lziapi.com 只在「伦理片」这类分类里混成人片；正常词「东南亚」「主播」也会在这些源召回成人条目。误伤样本（愤怒的伦理学 / 少妇恋情 / 不良少妇 / 成人礼 / 主播女孩重度依赖 / 非常私人东南亚）据此定出「伦理、少妇、成人、主播只当分类词」的口径。
- 装机：`adb install -r app/build/outputs/apk/debug/app-debug.apk` 手机 25019PNF3C（transport adb-798561d6-m18BVH）与 Pad 24018RPACC（transport adb-af77809e-zjC7CO）均 Success。
- 没跑（这两项因此都不能算真机验证过）：
  - `./gradlew` 之外的 `_fei/verify.mjs`（不识别 Gradle 入口，沿用 gradle 直跑）。
  - 真机上任何一条筛选生效的证据：装机后手机前台是 `com.tencent.mm/...MMWebViewUI`（用户正在公众号发布确认页），未启动本 App、未代操作手机。没有「已过滤 N 条不适宜内容」的截图，没有成人源显示「已停用 · 内容不适宜」的截图，也没有正常片名（仙逆等）不受影响的复验截图。
  - 源级红线是否真触发：`SourceContentGuard` 依赖累计样本，装机后没有跑过任何一次真实搜索，`shared_prefs/source_content_v1.xml` 尚未在设备上生成（未核对）。
  - T-0047 折叠块的收起态与展开态截图、点「展开」是否真展开、`skippedSources` 逐条文案在真机上是否照旧。
- 备注：`ContentFilter` 的词表判定与 `SourceContentPolicy` 阈值都是纯函数，单测覆盖到；但「拦得准不准、有没有误杀」是词表问题，只有真机跑真实源才能定论，当前状态记为 doing。

## 2026-12-30 · T-0046 内容筛选真机取证 / T-0047 折叠与结果页样式 / T-0048 词表进云端清单

- 跑过（gradle，退出码为准）：`JAVA_HOME=... ./gradlew testDebugUnitTest assembleDebug -q` 本轮 5 次，最后一次退出码 0。测试数：`ContentFilterTest` 7→10（新增云端加词、云端撤词放行、加词不影响误伤样本；`@After` 还原进程级词表）、`SourceContentPolicyTest` 4、`SourceCatalogSyncTest` 10→13（`contentFilter` 六个数组、缺段返回空规则、assets 段能解析）。全量 0 failures。
- 词表对比（改代码前的取证，`/tmp/swcheck/`：`probe.py` 抓样本、`compare.py` 三表对比、`merge.py` 合并代价，均退出码 0）：471 条真实源返回（7 源 × 5 词），262 条成人分类 / 162 条正常分类。fwwdn 色情类 304 词召回 51%、SpaceGather 290 词召回 51%（两者漏的是同一批：片名不露骨、露骨信息在 `type_name`）；自建 79 词召回 98% → 补 4 个分类名后 100%，正常分类误杀 0。合并开源词表：召回 +2 条、新增误杀《美少妇韩燕的出轨自白》[AI短剧]。
- 装机：手机 25019PNF3C（transport adb-798561d6-m18BVH）与 Pad 24018RPACC（transport adb-af77809e-zjC7CO）`adb install -r` 共 3 轮，全部 Success。
- 真机 · 内容筛选（手机）：
  - 搜「东南亚」→ /tmp/t0049-5-phone-final.png：「33 部作品」+「已过滤 7 条不适宜内容」，可见卡片《非常私人东南亚》（2023·韩国·共5集）、《东南亚强人沉浮录》（2022·大陆·4集）、《筷意东南亚》——成人条目没进列表。
  - 搜「新聊斋」→ /tmp/t0049-1-results-collapsed.png：「23 部作品」+「已过滤 1 条不适宜内容」。
- 真机 · 源级红线（手机）：`run-as com.afeicn.aiplayer cat shared_prefs/source_content_v1.xml` → `catalog-jingpinx` returned 6 / blocked 4，`offline:true`、`offlineReason:"内容不适宜，已自动下线"`；订阅源页 /tmp/t0049-7-offline-row.png 精品影视（jingpinx.com）开关关闭、状态「已停用 · 内容不适宜」，同屏对照手动关闭的「追影 TV」只显示「已停用」。
- 真机 · 结果页样式（手机 + Pad）：收起态 /tmp/t0049-1-results-collapsed.png（一行摘要 + 「展开 ⌄」，白卡 1dp 描边）；展开态 /tmp/t0049-2-results-expanded.png（分隔线下 10 条逐条原因，右上「收起 ⌃」）；Pad 横屏改前 /tmp/t0049-3-pad-results.png、卡片最小高度收到 96dp 后 /tmp/t0049-4-pad-tight.png。
- 没跑：`_fei/verify.mjs`（不识别 Gradle 入口，沿用 gradle 直跑）。
- 未验证：
  - T-0048 的云端下发链路——远端 `source_catalog.json` 还没有 `contentFilter` 段（推送需用户批准），设备侧 `shared_prefs/content_filter_v1.xml` 未生成，本轮真机拦截全部来自内置词表；`ContentFilter.configure()` 在真机上只被内置词表路径之外的调用没有设备证据。
  - 折叠状态切 tab 返回后是否保持（预期会重置，未点验）。
  - fhapi9.com 这类整库成人站的覆盖：真机计数 returned 35 / blocked 6（17%），未触红线，说明词表还漏着这批站的某些写法。
