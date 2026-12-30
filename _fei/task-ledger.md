# 任务台账

### T-0001 · 修复续播进度键分裂与首页续播回写1

- 提出：2026-11-07
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：app/src/main/java/com/afeicn/aiplayer/MediaTitle.kt、EpisodeIndexStore.kt、AppContainer.kt（PlaybackProgress 适配层）、ViewModels.kt（resumeFromVod）、ViewModels.kt/MainActivity.kt 中其余 saveLastEpisode/lastEpisodeOf 调用点（只调不改语义）、app/src/test/java/com/afeicn/aiplayer/EpisodeIndexStoreTest.kt、MediaTitleTest.kt
- 依据：用户原话「我现在从首页继续播放，还是进入的第一集」；真机 shared_prefs/playback_progress.xml 实测同剧两把键（ep:我不是大师=11 与 ep:我不是大师[全集]=7；ep:庆余年 第二季全）；resumeFromVod 找不到目标集时播第一集并回写 saveLastEpisode(name,1,total)（ViewModels.kt:735），把干净键冻结在 1
- 方案要点：新增 MediaTitle 同剧判定（括号标记词/尾部画质标记可剥，「[第一季]」类季名不剥）；写侧优先落到已存在的同剧旧键；启动时合并遗留分裂键（集号取大）；resumeFromVod 未命中目标时不再回写 1
- 验证：2026-11-07 `./gradlew :app:testDebugUnitTest` 退出码 0（EpisodeIndexStoreTest 12/12、MediaTitleTest 18/18）；`assembleDebug` 退出码 0；commit d998c3d
- 未验证：真机续播路径（用户自测）；仪器测试
- 状态更新：2026-11-07 done

### T-0002 · 离线剧详情页展示全剧集，未下载集点击在线播

- 提出：2026-11-07
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：pending
- 范围：app/src/main/java/com/afeicn/aiplayer/MainActivity.kt（离线 DetailScreen 装配 608-622 一带）、ui/Screens.kt（DetailScreen 剧集列表与状态徽标）、ViewModels.kt（剧集加载/在线 resolve）、必要时 OfflineLibrary/ContinueDownloadRules
- 依据：用户原话「有一些集我没有下载，我也想点击了之后联网直接看……在那些卡片中应该展示出来，哪些是已经下载的，哪些是没有下载，但点击之后直接播放的」
- 验证：2026-11-07 `./gradlew :app:assembleDebug :app:testDebugUnitTest` 退出码 0（全量 JVM 单测通过）；commit 9bb22fa
- 未验证：详情页网格的真机交互（全剧集抓取、已下载离线播、未下载在线播、解析转圈）——用户自测；无新增 JVM 单测（改动在 Composable 层，取数链复用已测过的 EpisodeSheetViewModel）
- 备注：与 T-0001 范围重叠（ViewModels.kt、MainActivity.kt），必须串行，T-0001 done 后再开工
- 状态更新：2026-11-07 done（实现复用选集面板取数链；MainActivity 离线 DetailTarget 分支 + Screens.kt DetailScreen(series) 新参数 + DetailEpisodeCell）

### T-0003 · 修复离线剧首页续播仍进第一集（余红旧事复现）

- 提出：2026-11-08
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：MainActivity.kt（offlineQueue/onPlayRecent）、PlaybackProgressRules.kt（offlineResumeIndex）、OfflineLibrary.kt、OfflineDownloadManager.kt/OfflineDownloadRules.kt（状态映射疑点）、AppContainer.kt；测试 PlaybackProgressRulesTest.kt、OfflineLibraryTest.kt
- 依据：用户原话「我现在余红旧事播放了，返回，再进还是第一集」。真机复现：进度 ep:余红旧事=11，点首页大卡 → media_session queue size=20，播放器从「第1集」起播，进度被回写成 1。真机取证：exoplayer_internal.db 中《余红旧事》77 条任务全部 state=3(WAITING_FOR_NETWORK)/pct=100（含未完成集），COMPLETED=0；而 UI 详情页显示「已下载 23 / 共 36 集」——内存态与落库态不一致，`mapState(3)`→FAILED 的映射疑点一并查
- 方案要点：先加临时诊断日志（offlineQueue/onPlayRecent 打 series、episodeNumbers、lastEpisode、positions、start），真机复现取真实值后定根因，再修；修完移除临时日志
- 诊断结论（2026-11-08 真机取证）：
  - 该版 Media3 的 Download 常量表与旧 ExoPlayer 不同（STATE_COMPLETED=3）——exoplayer_internal.db 里 71 条 state=3 就是已完成，先前「卡过渡态」假设作废（据此做过的 mapState 改动已回退）。
  - 重启后 fresh 状态实测：last=11、队列 34 集全 → start=10，第 11 集 15.8 分钟断点续播正常（ResumeDebug 日志 + media_session active item id=10）。
  - 复现失败瞬间（昨天，队列 20 集）：下载库里第 11 集附近的集当时尚未判定完成（11–15 各挂一条 320MB/0.7% 的异常任务在跑），completed() 过滤后队列缺 11 与更早的落空集 → offlineResumeIndex 三级兜底全部落空 → 退回队头第 1 集。
  - 修复：offlineResumeIndex 在 exact/before/断点都落空后，新增「取离记录最近、更新的一集」兜底，绝不退回队头重看。
- 验证：2026-11-08 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（636 用例 0 失败，含新增 2 例：目标与更早集缺失起播就近更新集、断点优先于就近更新）
- 未验证：真机「库缺目标集」场景（数据难构造，JVM 单测钉住语义）
- 状态更新：2026-11-08 done。真机回归：装机 51b4409 后点首页大卡，last=12 → media_session active item id=11（第 12 集）、断点 30s 续播，进度保持 12
- 遗留观察（未修）：《余红旧事》第 11–15 集各挂一条 320MB/0.7%（contentLength≈49GB）的异常下载任务，永不完成、占下载列表；后续可在下载页手动删除或另立任务

### T-0004 · 修复在线续播用波动集数把离线进度抹成1（T-0003 未除根）

- 提出：2026-11-08
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：app/src/main/java/com/afeicn/aiplayer/EpisodeIndexStore.kt（sanitized/save）、ViewModels.kt（resumeFromVod）、MainActivity.kt（onPlayRecent 离线匹配）、PlaybackProgressRules.kt（就近选集纯函数）；测试 EpisodeIndexStoreTest.kt、PlaybackProgressRulesTest.kt
- 依据：用户原话「返回，还是第一集，这个问题依然没有修复」。T-0003 只修了离线队列兜底，没堵破坏性写入链：
  - resumeFromVod（ViewModels.kt:701/723）与选集面板（290/376）用**源当前抓到的集数**调 validatedLastEpisodeOf → sanitized 在 raw>total 时把真实进度**归零回写**（12→0）；save 还会用小的源集数覆盖已记 eptotal（36→20），下次把真进度判成脏值。
  - 归零后 target=0 → 在线起播第 1 集 → resumeFromVod 回写/publishCurrentEntry 固化 ep=1。
  - ep=1 之后离线续播 exact(1) 命中 → 每次进都是第 1 集，自持循环。这就是「回归通过后用户再犯」的原因：我的复现路径从不经过在线分支，没触发破坏。
  - 首页大卡离线匹配只认 homeState.series（发布自下载库），冷启动窗口期 series 未发布 → 离线剧《余红旧事》(recent playUrl 为空)被路由到在线搜索续播，事故入口。
- 方案要点：sanitized 只校验不回写归零、eptotal 写入单调增；resumeFromVod 目标集缺失时起播就近的更新一集（纯函数化）而非第 1 集；onPlayRecent 对 playUrl 为空的记录优先现场从 OfflineDownloadManager.downloads.value 构离线队列，库里确无该剧才转在线
- 验证：2026-11-08 `./gradlew :app:assembleDebug :app:testDebugUnitTest` 退出码 0（EpisodeIndexStoreTest 13/13 含改写用例「脏值按零处理但不回写」「小总集数不覆盖大总集数」，PlaybackProgressRulesTest 17/17 含 4 例在线就近选集）；commit 9129b75
- 未验证：真机回归（手机 adb 掉线未装机）；装机后需按用户原操作序列复测一次

### T-0005 · 修复订阅源搜索「静默失效」三处：假空态、冷却源零提示、永久冷却自锁死

- 提出：2026-11-09
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：done
- 范围：ui/Screens.kt（结果/推荐卡片点击不再写 query；源失败提示不再要求结果非空）、OnlineVideo.kt（SourceHealthPolicy 长期冷却 Long.MAX_VALUE → 7 天退避）；测试 SourceHealthPolicyTest.kt
- 依据：用户原话「现在的订阅源不能搜索了」。真机截图：搜「三体[第一季全]」返回「这个关键词没搜到作品」，而推荐区在展示这部剧。调查结论（两条独立成因）：
  - 主因是假空态：点推荐/结果卡片只 `onQuery(vod.name)`+`onOpenResult`（Screens.kt:446/479），从不发起搜索；从详情页返回不清 query（MainActivity.kt:356 goBack→detailOrigin），回页后 query 非空但 results 是初始空列表 → 渲染成「没搜到作品」。历史词/热搜 chip 是 onQuery+onSearch 两连（:305/:337），对比即知卡片路径漏了 onSearch。
  - 次因是源健康自锁死：连续失败 3/6/9 次进 30min/24h/永久冷却（OnlineVideo.kt:278-285，9 次起 Long.MAX_VALUE），冷却源不参与搜索（CrossSourceSearch.kt:531）→ 计数永远等不到 recordSuccess 清零，只能去源管理手动恢复；且 skippedSourcesNote（ViewModels.kt:205）只查封锁/挑战冷却不查健康冷却、「N 个源本次搜索失败」只在结果非空时显示（Screens.kt:413）——全部源冷却时界面就是一句「没搜到」。
- 方案要点：①卡片点击只 onOpenResult 不改 query；②skippedSourcesNote 并入健康冷却源（「host 网络异常（连续失败 N 次），暂时跳过」），failedSources 提示去掉「结果非空」前提；③永久冷却改 7 天退避，到期自动重试，再失败再进 7 天
- 验证：2026-11-09 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 646 用例 0 失败；SourceHealthPolicyTest 11/11，含新增 3 例：连续 9 次失败冷却恰 7 天、冷却到期可重试、第 10 次失败仍 7 天退避）
- 未验证：假空态修复（卡片点击不写 query）与「冷却源暂时跳过」提示都在 Composable/VM 层，无 JVM 单测；搜索链路真机回归由用户自测
- 状态更新：2026-11-09 done（ViewModels.kt 的 skippedSourcesNote 也在改动范围内，登记时漏写，实现按方案①②③落地）

### T-0006 · 离线缓存按剧整体删除：详情页「删除整部」+ 下载管理「已完成」按剧分组

- 提出：2026-11-09
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：done（与 T-0005 范围重叠 Screens.kt/MainActivity.kt，串行在其后）
- 范围：ui/Screens.kt（离线 DetailScreen 加「删除整部（N 集 · X GB）」、DownloadsScreen 已完成页签按剧分组带剧级删除）、MainActivity.kt（批量删除确认 SoftDialog、确认后 removeBatch）、ViewModels.kt（DownloadsViewModel.removeBatch）、OfflineLibrary.kt（groupCompletedTasks 纯函数）；测试 OfflineLibraryTest.kt
- 依据：用户原话「删除不能按照剧集整体删除，一集一集删很麻烦」。现状唯一删除入口是下载管理每行垃圾桶（逐集）；DestructiveActions 的批量策略/文案/OfflineSelection 均已实现有单测但 UI 无调用点。业界对照：Netflix/爱奇艺走「剧级一次删+确认」与「分组管理」，本 app 已按剧聚合卡片，剧级入口最贴合。
- 方案要点：批量删除按既有策略走 CONFIRM_DIALOG（DestructiveCopy.deleteEpisodesTitle/Body），单集删保持 5 秒撤销；确认文案带集数与体积（「将删除 N 集离线缓存，共 X GB」）；删除整部后从详情页返回
- 验证：2026-11-09 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 646 用例 0 失败；OfflineLibraryTest 35/35，含新增 2 例：groupCompletedTasks 只收已完成按剧名排序分组、空输入返回空）
- 未验证：详情页「删除整部」入口、确认对话框、下载管理「已完成」分组渲染都在 Composable/MainActivity 层，无 JVM 单测；真机按剧整体删除的操作由用户自测
- 状态更新：2026-11-09 done（实现按方案落地；与 T-0005 同一 commit）

### T-0007 · 下载管理删除任务后「缓存占用」要立即更新

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：done
- 范围：OfflineDownloadManager.kt（删除路径强制补算缓存占用）；无新增测试
- 依据：用户原话「下载管理界面，删除之后，缓存占用要更新一下」。现状 cacheSizeText 只在首页 800ms 轮询里调 OfflineDownloadManager.cacheSizeText() 触发重算，且被 CacheSpaceRules.TTL_MS=15s 去重——删完最多 15 秒数字才变；而 Media3 删文件本身是异步的，立即算也可能读到未删完的目录。
- 方案要点：删除（remove/doRemove/clearAll）后走 refreshCacheSpaceAfterRemoval：绕开 TTL 强制重算，延时 1s、2s 两轮兜异步删文件的尾巴；批量删除只保留最后一次删除的计时链
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 646 用例 0 失败）
- 未验证：删除到缓存数字刷新之间的真机时序（延时两次是经验值，Media3 删文件耗时因盘上文件数而异）；无新增 JVM 单测（改动是调用时机，纯规则 CacheSpaceRules 保持原样）
- 状态更新：2026-11-10 done

### T-0008 · 迁移旧版「永久冷却」（cooldownUntil = Long.MAX_VALUE），修复订阅源被永久跳过

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：OnlineVideo.kt（SourceHealthPolicy 新增 migrated、isCoolingDown/tier 走迁移值）、OnlineSearchEngine.kt（health() 读盘即迁移）；测试 SourceHealthPolicyTest.kt
- 依据：用户原话「我的订阅源6v电影为什么不能用」。设备取证：shared_prefs/online_source_health.xml 里该源 consecutiveFailures=12、cooldownUntil=9223372036854775807（旧版永久冷却），lastFailureAt=2026-10-27 14:23；T-0005 只改了「新写入」为 7 天退避，已落盘的 Long.MAX_VALUE 不迁移，isCoolingDown 永远为真，每次搜索都跳过该源。站点侧 2026-11-10 从设备实测：POST https://www.xb6v.com/e/search/so.php 返回 302 → result/?searchid=4302，结果页含 6 条 `<li class="post …">`，现有 empire 解析能命中——站点与搜索规则都没坏。
- 方案要点：migrated() 把 Long.MAX_VALUE 按「lastFailureAt + 7 天」折算（无 lastFailureAt 时视为已过期）；isCoolingDown 内部先迁移；tier 先判冷却是否到期再判 LONG_TERM，避免已可搜索的源还显示「长期不可用」；health() 读盘返回迁移后的值
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 648 用例 0 失败、2 跳过；SourceHealthPolicyTest 13/13，含新增 2 例：Long.MAX_VALUE 折算为「最后一次失败 + 7 天」且到期后可搜索、无失败时间的老数据视为已过期）
- 未验证：迁移只在 JVM 单测里用造的 SourceHealth 验证过；真机上把 6v 源从永久冷却里放出来、搜索是否真能出结果由用户装新版后自测
- 状态更新：2026-11-10 done

### T-0009 · 重新探测成功后要清掉源健康度，否则「探测通过」仍显示不可用、搜索照旧跳过

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：ViewModels.kt（saveProbed 成功分支调 recover）
- 依据：用户原话「重新探测完，还是显示不可用」。设备取证：探测后该源 enabled=true（说明探测通过了、规则已存），但 online_source_health.xml 里仍是 consecutiveFailures=12、cooldownUntil=Long.MAX_VALUE——saveProbed 成功分支只 save 源与规则，从没清零健康度；`fun recover(id)` 定义了但全仓没有调用点。结果：探测通过 → 状态栏仍「长期不可用 · 连续失败 12 次」，搜索仍按冷却跳过。
- 方案要点：saveProbed 成功分支 save 之后调现成的 recover(source.id)（清健康度 + 清站方封锁冷却 + refresh），复用而不是再写一套清零
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 648 用例 0 失败、2 跳过；`:app:compileDebugKotlin`、`:app:testDebugUnitTest` 均实际执行）
- 未验证：改动在 ViewModel 层（saveProbed 调 recover），无 JVM 单测覆盖；真机上「重新探测→状态变可用→能搜出结果」由用户装新版后自测
- 状态更新：2026-11-10 done

### T-0010 · 重新探测失败会把原本启用的源改成停用

- 提出：2026-11-10
- 环节：待定
- 负责：用户决策
- 状态：in-progress（用户 2026-11-10 拍板：一并改，重探失败保留原启用状态）
- 范围：ViewModels.kt（saveProbed 失败分支 save(source.copy(enabled = false))）
- 依据：查 T-0009 时发现：对已存在且启用的源点「重新探测」，一次网络抖动就会把源存成停用，用户看到的是「源被关掉了」而不是「这次探测失败」。
- 方案要点：重探失败（isNew=false）保留原 enabled；新添加的仍存为停用；已有源的失败文案改成「这次没探测通过：…（源设置保持不变）」
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 648 用例 0 失败、2 跳过；`:app:testDebugUnitTest` 实际执行）
- 未验证：改动在 ViewModel 层（saveProbed 失败分支），无 JVM 单测覆盖；真机上「重探失败后源仍是启用」由用户装新版后自测
- 状态更新：2026-11-10 done

### T-0011 · 详情页底部推荐位被当成集数，booksru「把黑夜点燃」12 集显示成 16 集

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：EpisodeList.kt（EpisodeListParser 通用兜底新增「同页面模板链接」过滤）；测试 EpisodeListTest.kt
- 依据：用户原话「https://www.booksru.net/video/810179235.html 把黑夜点燃 是12集 但是选集下载的时候显示16集」。2026-11-10 抓该页 HTML 实测：正片是三条线路各 12 集（`/play/810179235/{6,2,10}/1..12.html`，按集号去重后 12 条）；页面底部推荐位有 4 条别剧链接（`/video/810270336.html`「师兄太稳健 第30集完结」、`/video/81025307.html`「我的前半生 第42集完结」、`/video/8107486.html`「天行健 第36集完结」、`/video/810178755.html`「兰香如故 第47集完结」）。这些链接与当前详情页同模板（同 host、同路径形状、只是 id 数字不同），通用兜底只按「文字含第N集」收录，于是 12 + 4 = 16。
- 方案要点：通用兜底候选里，把「href 与当前页同模板（host、path、query 形状一致，仅数字不同）」的链接视为别的剧的详情页丢弃；但只有当剩余的不同模板链接不少于 MIN_EPISODES_FOR_LIST(3) 条时才丢——整页链接都是同模板时（集地址与详情页同形）原样保留，宁可多不可少
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 652 用例 0 失败、2 跳过；EpisodeListTest 26/26，新增 4 例：booksru 12+4 结构解析出 12 集、整页同模板不清空、不同模板不足 3 条不丢、同模板判定四种边界）。另用 Python 按同样规则跑真实页面 fc.html：候选 44 条（8 条推荐同模板）→ 过滤后 36 条按集号去重得 1..12，修复前则多出 30/36/42/47 共 16 条
- 未验证：真实页面验证用 Python 复刻了 Kotlin 规则，不是 App 内实测；用户装新版后在 booksru 该详情页打开「选集下载」是否显示 12 集由用户自测
- 状态更新：2026-11-10 done

### T-0012 · booksru 播放页 m3u8 是 JS 转义写法，解析出的地址错误导致全部下载失败

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：WebLinkResolver.kt（WebLinkParser.resolveUrl 做 JS 反斜杠反转义、extractStreamCandidates 反转义后再去重）；测试 WebLinkResolverTest.kt
- 依据：用户原话「都下载失败」「booksru 下都发生下载失败」。2026-11-10 从设备取 `shared_prefs/offline_downloads.xml`，12 条记录 URL 全部为 `https://www.booksru.net\/\/vip.dytt-tvs.com\/20261015\/41334_b9a460fc\/index.m3u8`（站点域名与 CDN 域名错误拼接、`\/` 未还原）。抓播放页 `https://www.booksru.net/play/810179235/6/1.html` 实测，页面里 m3u8 以 JS 转义形式出现：`"url":"https:\/\/vip.dytt-tvs.com\/20261015\/41334_b9a460fc\/index.m3u8"`，同页 `<video src>` 里另有一份未转义写法。`URL(URL(base), candidate)` 把以 `https:\/\/` 开头的串当成同 scheme 的路径，保留了 booksru 的 host。真实地址 `https://vip.dytt-tvs.com/20261015/41334_b9a460fc/index.m3u8` 直接 curl 返回 200（不带 Referer 也可），失败点只在地址拼接
- 方案要点：`resolveUrl` 解析前把连续的 `\` + `/` 还原成 `/`（覆盖 `\/` 和多层转义，顺带还原 HTML 实体 `&#47;`）；`extractStreamCandidates` 在去重前反转义，转义版与未转义版合并成一条
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 654 用例 0 失败、2 跳过；WebLinkResolverTest 新增 2 例：JS 转义绝对地址解析、转义版与未转义版去重）。另把真实播放页 `play1.html` 交给 `WebLinkParser.extractStreamCandidates` 实测（临时 JUnit 用例，跑完已删除），第一条候选为 `https://vip.dytt-tvs.com/20261015/41334_b9a460fc/index.m3u8`，第二条是页面里的 `url_next`（下一集），`firstOrNull` 取到正确地址
- 未验证：真机下载未跑；用户装新版后 booksru 各集能否下载完成由用户自测（旧版留下的 12 条错误地址记录需重新下载覆盖）
- 状态更新：2026-11-10 done

### T-0013 · 搜索页标题带着评分和完结状态进了下载记录，已下载状态对不上选集

- 提出：2026-11-10
- 环节：规格
- 负责：用户决策
- 状态：pending
- 范围：待定位（候选 SearchResultsParser.kt 的标题抽取、或 MediaTitle.kt 的比对归一化）
- 依据：2026-11-10 设备 `shared_prefs/offline_downloads.xml` 里 12 条记录 title 全是 `9.0 第12集已完结 把黑夜点燃 悬疑剧`；而该剧详情页 `<h1>` 是干净的 `把黑夜点燃`（T-0012 排查时同批抓的 fc.html 实测）。`OfflineLibrary.sameTitle` 用 `MediaTitle.core` + `normalize` 比对，混合串与剧名主干不相等，详情页选集上的「已下载」标记可能整片掉
- 验证：（未跑）
- 未验证：（未列）
- 备注：先不动，等用户确认要不要修、以及清洗放在抽取端还是比对端
- 状态更新：2026-11-12 done（用户回「一起修」，清洗放在比对端：`MediaTitle.seriesKey` 先剥评分前缀/集数完结状态/类型标签，`OfflineLibrary.sameTitle` 改用它，`sameSeries` / `episodeStatuses` / `downloadedEpisodeNumbers` 经 `sameTitle` 一并生效。评分正则要求带小数点，避免吃掉《1917》《2012》这类数字片名；纯噪声标题返回空串而不是退回打分词。验证：`./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0，738 用例 0 失败 2 跳过（新增 `MediaTitleTest.seriesKey_剥掉评分集数状态与类型标签`、`OfflineLibraryTest.sameTitle_搜索页标题带评分与完结状态也能匹配详情页剧名`、`OfflineLibraryTest.episodeStatuses_脏标题也能认出已下载集`））
- 未验证：真机详情页选集角标——本轮 adb 只有模拟器 `sdk_gphone64_arm64`，用户手机未连接；模拟器上 `offline_downloads.xml` 只剩 `schema_version`，没有《把黑夜点燃》12 条记录可用来复现，需手机连上后装本包再开详情页确认
- 真机验证（2026-11-12，用户手机 25019PNF3C / 无线 adb）：装本包后进《把黑夜点燃》详情页，头部「已下载 12 / 共 13 集」，网格 1–12 全部带勾、未下载的 120 不带勾，与库里的 12 条记录一致。注意记录在本次启动时已被 T-0018 的收尾整理改名为「把黑夜点燃 悬疑剧 第N集」——`seriesKey` 同时剥掉「悬疑剧」和「第N集」才对齐得到「把黑夜点燃」，比原测试用例的脏标题更强一档

### T-0014 · 已落库的坏地址记录由 App 自己回原页重新解析，不再要求用户手动删记录

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：OfflineDownloadRules.kt（isUsableStreamUrl、episodeIndexOf）；OfflineDownloadManager.kt（enqueue 拦截、启动存量巡检、链接失效自愈、retry 分支）；测试 OfflineDownloadRulesTest.kt
- 依据：用户原话「这个不是你来解决，你应该在探测的时候由本机解决，要不我每次都要跟你来说，你更新版本吗」。T-0012 修好了新解析，但设备上已有的 12 条错误地址记录仍是坏数据；上一轮建议用户手动删记录重下，被用户否掉。设备 `shared_prefs/offline_downloads.xml` 实测这 12 条并非无迹可寻：每条都带 `detailUrl: https://www.booksru.net/video/810179235.html`、`episodeNumber`、`totalEpisodes`，具备回原页找回同一集的条件
- 方案要点：①`enqueue` 开头用 `isUsableStreamUrl` 拦坏地址，返回 `INVALID_URL`，不再把错误串写进下载队列；②`onInitialized` 末尾跑一次存量巡检 `healBrokenItems()`，坏地址且 detailUrl、集号齐全的记录删掉旧记录、换成「获取地址中」占位走 `SubscriptionPipeline.reResolve`，重新解析成功后照常入队；③下载因 403/404/410（`LINK_EXPIRED`）失败时 `maybeHealExpiredLink` 自动重取一次；④每条每进程只试一次（`healAttemptedIds`），`healScanning` 防巡检期间 refresh 重入
- 验证：2026-11-10 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0（全量 657 用例 0 失败、2 跳过；OfflineDownloadRulesTest 新增 3 例：真实坏记录与路径内嵌第二个 scheme、含空格、相对路径、空串均判不可用；正常 http/https、带 query、带端口、IP 地址均判可用；集号从字段 `episodeNumber` → 集名 → 标题三级回退）
- 未验证：真机自愈未跑；升级后打开 App 是否把现有 12 条坏记录自动重新解析并重新下载，由用户装新版后观察。巡检依赖 detailUrl 与集号同时存在，历史上缺 detailUrl 的记录不会被自愈（新写入的记录都带）
- 备注：T-0012 条目「未验证」里写的「旧版留下的 12 条错误地址记录需重新下载覆盖」由本条取代——不需要用户手动删，App 启动后自己处理
- 真机验证（补 2026-11-10 19:22 之后）：用户原话「那你先装上」后 `adb install -r --user 0` 装 5eb573a 构建。启动 App 后 12 条坏记录全部转成「获取地址中」占位（带 resolveDetailUrl + resolveIndex），无需任何手动操作即自行重新解析；下载库出现 12 条真实地址 `https://vip.dytt-tvs.com/...` 并开始下载。19:36 查 `exoplayer_internal.db`：12 条全部 state=3（COMPLETED），合计 6566 MB。下载页一度显示「下载中 (12)」「已完成 (0)」，随后全部完成
- 说明：用户此前报「还是失败」时，设备装的是 18:32 的 fe20b35 构建——既不含 ee8c4a6 的地址修复，也不含 5eb573a 的自愈。新代码在 19:10 与 19:17 才提交，19:22 才首次上机
- 观察：Mac 上直连 booksru.net 的详情页/播放页已返回 Cloudflare 403「Just a moment」（19:24 实测），但 App 侧带 `cf_clearance` 预热与设备代理，解析正常通过。若哪天预热失效，自愈会停在「获取地址失败」占位，用户可点重试
- 状态更新：2026-11-10 done

### T-0015 · 竖屏播放页重排：标题置顶、播放区吃满中部、删重复信息、修进度条竖条与简介连排

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码）
- 状态：in-progress
- 范围：ui/VideoPlayer.kt（竖屏分支重排、自绘 SeekBar、简介显示前去重、去掉 nextEntryName 参数）、MainActivity.kt（去掉 nextEntryName 传参）、PlayerDisplayRules.kt / ViewModels.kt（`videoStageAspect` 与 `nextEntryName` 规则失去消费方，连同测试一并删）、VodBlurbParser.kt（`dedupeRepeatedPhrases`）、PreviewGalleryActivity.kt（debug 新增 `player-portrait` 竖屏截图入口）；测试 VodBlurbParserTest.kt、PlayerDisplayRulesTest.kt、PlaybackQueueRulesTest.kt
- 依据：用户原话「图像太靠上了……1 把标题放上边 2 播放框至少做成 4:3……上下可以留一些黑色背景都没关系……整个界面做得协调一些」。现网截图逐条：视频贴状态栏零留白且 16:9 全宽只占屏高 1/4；「第1集 · 第1集」重复；进度条下「下一集：…」与标题一字不差；进度条紫色段右侧一根竖条（M3 Slider 默认「停止指示」画在手柄旁）；简介下约 40% 屏空白；简介里「电视剧」连排三遍
- 方案要点：①页面结构改为 顶部常驻标题（作品名+第 N 集）→ 播放区 `weight(1f)` 吃满标题与详情之间全部空间（圆角黑框，PlayerView FIT：宽画幅上下黑边、竖幅左右黑边，不裁切不拉伸）→ 进度行 → 操作行 → 简介（高度按「页高−播放框最矮 4:3−固定区 270dp」封顶、内部滚动）——空白由播放区吸收，播放框在 9:16 视口恒不低于 4:3；②删「第1集 · 第1集」副标题块与「下一集：…」整行（信息都在标题区）；③竖屏进度条自绘（Canvas 轨道+圆手柄，点击/拖拽落点，手柄圆心与已播段端点严格重合），全屏浮层 Slider 未动；④`VodBlurbParser.dedupeRepeatedPhrases`：连续 ≥3 次的 2–8 字片段合并成一次（两遍叠写不动、单一字符长串不动），解析与显示两侧都过（旧落库简介不用重下）
- 验证：2026-11-10 `./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` 退出码 0（全量 654 用例 0 失败、2 跳过；VodBlurbParserTest 新增 4 例）。模拟器（compat_api33，1080×2400）经 `PreviewGalleryActivity --es screen player-portrait` 前后对比截图：`/tmp/aiplayer-shots/before.png` / `after.png`。像素测量：播放框改前 1080×608（w/h 1.78，贴状态栏，占屏高 25.3%）→ 改后 974×1489（h/w 1.53，即高于 4:3 的下限，占屏高 62%；16:9 画面 974×548 居中，上下黑边各 ~470px，符合「留黑色背景都没关系」）；标题「庆余年 第二季 / 第 8 集」常驻页面顶部；进度条竖条消失、手柄贴合已播段端点；简介「古装剧电视剧电视剧电视剧」→「古装剧电视剧」；页底无大片空白
- 未验证：真机交互（拖动 seek、切集、横屏手势回归）——用户自测；本任务未 adb 装机
- 备注：T-0013（搜索标题混入评分/完结状态）仍 pending——播放页顶部标题沿用的是聚合卡作品名，脏名问题在源头不在本页。简介里「电视剧」若非相邻连排（分散在同一句）不做安全合并，避免误伤正文
- 状态更新：2026-11-10 done（JVM 单测与模拟器截图均过；真机由用户自测）

- 补记（2026-11-10 第二轮，用户原话「标题的庆余年第八季就放在标题栏上呗，别放在视频上面，把视频整个往下移一下」）：竖屏画面浮层左上角的「剧名/第N集」删除（`compact` 分支只留返回/投屏/全屏按钮 + 占位 Spacer）；横屏全屏浮层的片名保留——全屏没有页面标题栏，删了就没任何地方说明在放什么。播放区与标题栏之间加 16dp（连同原 12dp 间距共 28dp），简介区高度预留从 270dp 调到 290dp。`assembleDebug`+`testDebugUnitTest --rerun-tasks` 退出码 0。模拟器复测 `after2.png`：标题文本底边到播放框顶实测 31dp（文本行距余量计入），播放区 974×1447px=371×551dp，页底仍无空白

- 补记（2026-11-10 第三轮，用户原话「这个肯定不对啊，不应该有这样的界面。我说的上面的播放窗口是4:3，不是3:4，还是横向的」）：前两轮把播放区做成 `weight(1f)` 吃满标题与简介之间全部空间，在 1080×2400 上实测 974×1489（h/w 1.53，比 3:4 还窄）——方向理解反了。本轮改为 `fillMaxWidth().aspectRatio(4f / 3f)` 横向定高，`BoxWithConstraints` 失去消费方退回 `Box`；简介列 `weight(1f)`、正文再 `weight(1f)` 内部滚动，删掉原先 56–200dp 的简介封顶。标题区下沿 16dp 间距未动。模拟器 compat_api33（1080×2400）像素实测：播放框 974×731，w/h 1.3324；16:9 片源画面 974×547（w/h 1.7806）居中，上下黑边各 92px；960×720 的 4:3 片源在框内满铺、四周零黑边（反证框确为 4:3）；720×1280 竖幅居中、上下无黑边（左右黑边按框算各约 281px）。框下依次为进度行、上一集/下一集/选集/倍速行、简介；简介按真实剧集长度给（debug 画廊示例文案写长，仍带连排「电视剧」核对去重）实测 10 行到 y≈1830，剩下的是简介区余量、可继续滚动，播放框不被拉伸填空。`assembleDebug` + `testDebugUnitTest --rerun-tasks` 退出码 0（654 用例 0 失败、2 跳过）

### T-0016 · 竖屏切集行改三栏（上一集 / 选集 / 下一集），倍速挪到播放框右上角

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + 模拟器截图取证）
- 状态：done
- 范围：ui/VideoPlayer.kt（竖屏切集行三栏、`InfoButton` 换成 `EpisodeSkipButton`、竖屏倍速进 `PlayerStage` 浮层右上角）、ui/Screens.kt（EpisodeSheet 播放模式高亮正在播的那一集、打开时落在该集所在分页）、ViewModels.kt（`EpisodeSheetUiState.playingEpisode`、`sheetVm.play` 点完即标当前集）、MainActivity.kt（播放页打开面板时带入正在播的集号）、PreviewGalleryActivity.kt（debug：`player-portrait` 打开选集入口 + 42 集假数据面板）
- 依据：用户原话「是不是把播放列表按钮留着，点击了之后可以选其他集，放中间；把"上一集"、"下一集"放左右」
- 方案要点：①切集行用 `Box` 三栏（左 `上一集`、中间 `选集`、右 `下一集`），不用 `SpaceBetween`——两颗切集键文字宽度不同会把中间那颗挤偏；中间是实底 `Button`（主色），左右改成无框 `TextButton` 弱化；②倍速不占切集行，走已有的 `overlay` 变体（圆形 `1.0x`）排在投屏左侧，横竖屏切换仍占最右；全屏（`compact = false`）的倍速仍在底部操作行，未动；③选集面板沿用 `EpisodeSheet`（30 集一页的分页签 + 面板内 `verticalScroll`），播放模式的高亮从 `resumeEpisode` 换成 `playingEpisode ?: resumeEpisode`——`playingEpisode` 由播放页光标带入，落库进度可能还停在前一集；`sheetVm.play` 点完立刻把该集标为当前，解析那一瞬高亮也跟着走；④面板打开时的初始分页 = 当前集所在页（仅 `playingEpisode > 0` 即播放页打开时生效，详情页打开照旧第一页），否则高亮那格在另一页等于没高亮
- 验证：2026-11-10 `./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` 退出码 0（全量 654 用例 0 失败、2 跳过）。模拟器 compat_api33（1080×2400）`PreviewGalleryActivity --es screen player-portrait` 实测：切集行左 `上一集`、中间实底 `选集`、右 `下一集`；`1.0x` 胶囊在播放框内 [766,403][830,466]，点开菜单列出 1.0/1.25/1.5/2.0，当前档带勾；面板 42 集 → 分页签「1-30集 / 31-42集」，第 8 格实底高亮（已下载的 1–6 是 primaryContainer 带勾，两种状态能分开）；把 demo 当前集改成 35，面板直接开在 31-42 页且 35 高亮；点第 12 格后面板从 uiautomator 树里消失（关闭路径）；4:3 播放框未回退，仍是 974×731（w/h 1.3324）
- 未验证：真机交互（点格子切集、倍速档切换、面板拖动翻页）——用户自测；本任务未 adb 装机。画廊里的 42 集与「第 8 集」都是截图假数据，不碰生产数据
- 备注：`EpisodeSheet` 是详情页与播放页共用的面板，本次高亮与初始分页都按 `playingEpisode` 分流，详情页那条路径值恒为 0、行为不变
- 状态更新：2026-11-10 done

### T-0017 · 搜索结果卡片补信息量（海报 / 标题 / 集数 / 来源圆点），点圆点按那一个源直接下载

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + 模拟器截图与 uiautomator 取证）
- 状态：done
- 范围：OnlineVideo.kt（新增 `SearchCardFacts`：集数文案与缺数据降级）、ui/Components.kt（`VodRow` 重排、新增 `SourceDot` 与 `sourceDotColors`、`CoverPlaceholder` 补 `fillMaxHeight`）、ui/Screens.kt（`DiscoverScreen` 新增 `onDownloadResult`，结果列表接线；推荐位不接）、ViewModels.kt（`load(vod, pinnedHit)` 钉源、新增 `enqueueWhole`）、MainActivity.kt（结果卡圆点 → `sheetVm.enqueueWhole` + snackbar 反馈）、ScreenPreviews.kt / PreviewGalleryActivity.kt（debug：`discover-cards` 截图页与三张对照卡）；测试新增 SearchCardFactsTest.kt
- 依据：用户原话「这个搜索结果页面卡片上呈现的信息太少了，看不出来。你把搜索出来的标题、集数、海报、几个圆都呈现出来，点击之后能选一个圆去下载」
- 语义澄清（先读代码再动）：改前代码里**没有任何圆点**——搜索结果卡右侧只有一个「N 个源」计数胶囊（`vod.sourceCount`）。可呈现的真实语义只有 `vod.hits`（按 `source.id` 去重）=「这部剧被哪些订阅源命中」；`VodPlayGroup / VodPlayLine` 是详情页里的另一层概念，不拿来当圆点。圆点因此按「命中源」实现：实心 = 该源在搜索结果里已带线路（`hit.item.playGroups` 非空，点了直接入队），描边 = 该源只给了详情页（`detailUrl`，点了要先抓集数再入队）。没发明新概念
- 方案要点：①卡片 = 左海报（84×120dp，`ContentScale.Crop` 只裁不拉伸；`pic` 为空或图床失败退回 `CoverPlaceholder`）+ 右侧依次标题（最多两行 + Ellipsis）、集数、`年份 · 地区 · remarks`、来源圆点行；②集数文案 `SearchCardFacts.episodeLabel`：先看聚合 remarks 与各源 `vodRemarks`（清洗「第」「空格」后按「更新至 / 全 / 共 + N 集」补空格，话术不是这三种就照源原文显示、不替它编话术），没有就退回该源条数最多的那条线路（「共 N 集」），两头都没有返回空串、整行不出现；remarks 被拿去当集数就不再进元信息行；③圆点配色按 `source.id` 稳定取 8 色表，同一张卡撞色就顺延下一格（改前用 hsl 哈希，实测三个源都成洋红、分不开）；整块（圆 + 源名）`height(44.dp)` 可点，源名超 96dp 省略；源多到超出卡宽时这行 `horizontalScroll` 自己滚，不挤标题；④点卡片本体仍走 `onOpenResult`（未改），点圆点是嵌套 `clickable`、只触发自己；⑤下载链路：圆点 → `sheetVm.load(vod, pinnedHit = hit)`（只用这一个源：带线路走原有直链分支，没线路就抓它自己的详情页）→ 等 `state` 落定（`!loading && (episodes 非空 || error)`）→ `download(剧名, 全部集号)`（复用选集面板那条 `EpisodeDownloadRules.partition` + `OfflineDownloadManager.enqueue` / `enqueueRangeResolving`）→ 文案回 snackbar「《剧名》「源名」：已提交 N 集下载 / 已提交 N 集，正在获取下载地址 / 所选的集都已在下载体系里 / 错误原因」；详情页型源额外先给「《剧名》正在按「源名」取集数…」；⑥`VodRow` 不用 `IntrinsicSize.Min`：Coil 的 `SubcomposeAsyncImage` 底层是 SubcomposeLayout，被问内在尺寸直接崩（模拟器 FATAL `IllegalStateException: Asking for intrinsic measurements of SubcomposeLayout layouts is not supported`）；海报也不用 `matchParentSize`（松约束，图按自身比例缩放、贴不到卡片上下沿，实测 216×330px 缩在卡里），最终固定 84×120dp，卡片高度取海报与文字列里较高的那个
- 验证：2026-11-10 `./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` 退出码 0（全量 662 用例 0 失败、2 跳过；新增 `SearchCardFactsTest` 8 例：三种话术补空格、「第8集」「 更新至 8 集 」「完结24集」的清洗与照原文、「HD / 完结 / 空」不算集数、多源里任一个带集数就取到、只有聚合 remarks 也能出集数、remarks 优先于线路条数、多线路组取条数最多的一组、两头都缺返回空串）。模拟器 compat_api33（1080×2400，density 420）三张取证：
  - `search_cards_demo.png`（debug 画廊 `--es screen discover-cards`，三张对照卡）：海报像素实测内容区横竖同比例 0.55 缩放（原图条距 60px → 33px、条高 20px → 11px），只裁不拉伸；卡1「更新至 24 集」来自 remarks，卡2「共 12 集」来自线路条数（remarks 是「HD」）、卡3 海报 / 年份 / 地区 / remarks / 线路全缺 → 只剩标题 + 一个描边圆点，没有出现假的「共 0 集」；长标题「显微镜下的大明事件簿第一季加长完整版」两行完整显示；四个圆点配色 蓝 / 橙 / 绿 / 描边黄
  - `search_cards_real_source.png`（模拟器真实搜索，唯一订阅源 booksru.net、HTML 型，78 条结果）：海报全是占位块（列表页不返回图）、集数行不出现（remarks 为空），一个描边圆点标「booksru.net」——不崩、不编数据。该源把评分 / 集数 / 分类并进了标题（「1.0 全81集 … 年代穿越」），属 T-0013 的脏名范围，本次不按标题反推集数
  - `search_cards_dot_toast.png`：点第 1 张卡的圆点（点 x=370，落在标签起点 x0=398 左侧的圆上，证明整块可点而非只有文字）→ snackbar 实测文案「《…》正在按「booksru.net」取集数…」；圆点点击区 `height(44.dp)` = 115px（标签文字本身只有 63px 高）
- 未验证：真实源「取完集数后入队」那半段没跑完就 force-stop 了——booksru 要过 Cloudflare（约 17 秒），跑完会给源站压 80 多个下载任务。后半段文案与选集面板的下载按钮是同一条 `download()`，那条链路在 T-0012 / T-0014 的 booksru 下载实测里已过。真机交互（点卡进详情、点圆下载、圆点行横滚）由用户自测；本任务只在无头模拟器上装过
- 备注：推荐位（`recommendationItems`）仍调 `VodRow(vod, onClick)`，`onDownloadFrom = null` → 不画圆点、保留原「N 个源」胶囊；`load(vod, pinnedHit)` 的钉源分支只在点圆时传入，选集面板原有 `load(vod)` 行为不变
- 状态更新：2026-11-10 done（662 单测 0 失败；debug 对照卡 + 真实搜索卡 + 真实 snackbar 三张取证）

### T-0018 · 下载收尾整理名字（`<剧名>/<剧名> 第N集.mp4`），规则挖不出才问模型，可回溯可撤销

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + JVM 对照表 + 模拟器截图取证）
- 状态：done
- 范围：EpisodeTitleRules.kt（新增，纯 JVM 命名与清洗规则）、EpisodeRenameStore.kt（新增，改名台账 + codec）、OfflineStore.kt（`OfflineItem` 加 `year` / `aliases` / `tidiedAt` + 编解码 + `renameItems` 单写批量替换）、OfflineDownloadManager.kt（完成钩子 + 攒批防抖 + 整理一趟 + 撤销 + `namingTidyFlow` + 存量补整理一次）、OfflineLibrary.kt（`sameSeries` 别名匹配 + 显示名口径）、EpisodeNaming.kt（`displayName` 改「剧名 第N集」/「剧名 S2 第N集」）、SubscriptionPipeline.kt + ViewModels.kt（`year` 随下载记录落库、选集面板把搜索结果的年份传下去）、AppContainer.kt（`PlaybackProgressStore.renameSeries`）、EpisodeIndexStore.kt（`moveTitle`）、RecentPlayLog.kt（`rename`）、NetworkStatusMonitor.kt（`DownloadPreferences.tidyNaming` 默认开 + `namingCatchUpDone` 闸门）、ui/Screens.kt + ScreenPreviews.kt + PreviewGalleryActivity.kt（设置「更多设置」新卡片与预览参数）、DeepSeekClient.kt + DeepSeekLinkExtractor.kt（`TidyHint` / `extractTidyHints` / `parseTidyHints` + prompt）、MainActivity.kt（开关接线 + 改名 snackbar 带撤销）；测试新增 EpisodeTitleRulesTest.kt、EpisodeRenameLogTest.kt、DeepSeekTitleTidyTest.kt，EpisodeIndexStoreTest / RecentPlayLogTest 补用例
- 依据：用户原话「我下载的这些剧还有剧集的名字，能不能用大模型给改一下？也就是每次下载完之后重新整理一下，要不然我都不知道看的是哪一部。你看当前这个剧集，前面很长，都跟名字没关系」
- 先说清楚改的是哪一层（不是文件改名）：离线缓存由 Media3 按**资源 URL** 分片存（`files/downloads`，一集就是几百个分片），磁盘上没有「一集一个文件」可以 `renameTo`；`app/src/main` 里原本也没有任何 `renameTo` / `MediaStore` / 落盘单文件的代码，只有统计占用时遍历文件树。离线播放拿原 URL 回查缓存。因此整理落在**下载记录的名字**上：`title` / `episodeName` / `season` / `episodeNumber` 改写，并按命名规则算出目录名与文件名写进台账。`id`（SHA-256(url)）、`url`、请求头一个字节都不动 → 缓存命中、按 id 删除、`pos:<uri>` 播放位置三处不受影响（硬约束那条）。
- 方案要点：
  ①命名规则 `EpisodeTitleRules`：剧集 `<剧名>/<剧名> 第N集.ext`、有季 `剧名 S2 第N集.ext`、电影（没有集号且已知总集数 ≤ 1）`<片名> (<年份>).mp4`（无年份就只留片名）；画质 / 来源 / 广告词 / 集数进度 / 类型词都不进名字，来源仍在 `sourceName` 字段。清洗链：`MediaTitle.core` 剥括号注解 → 剥 `全81集 / 更新至24集 / 完结 / 全集` → 剥 `HD / 1080P / 蓝光` → 循环剥开头评分与画质前缀（评分要求带小数点或「分」，`2012` 这种片名不被误吃）→ 结尾逐段剥类型词（`年代穿越 / 短剧 / 电视剧 / 喜剧`，剥完至少剩 2 字）→ 非法字符 `/ \ : * ? " < > |` 与控制符换空格、首尾去点与空白、剧名按字符截 40、文件名按 UTF-8 字节截 220（留撞名后缀余量，中文名 3 字节/字，按字符截会顶破 255）。
  ②取数顺序：`season` / `episodeNumber` / `resolveIndex` / `totalEpisodes` / `year` 这些落库的结构化字段优先，其次标题里的季与集，**最后才是模型**；`needsModel(item)` = 规则既给不出剧名又给不出集号时才为真。模型兜底 `DeepSeekClient.extractTidyHints(titles)`：整批一次请求（`response_format = json_object`，沿用既有 `HttpLlmTransport` 与 `DeepSeekResponseParser`，没新起一套），返回 `TidyHint(raw, series, season, episode)`，认不出填 0、片名 >60 字丢弃、按 `raw` 去重；`merge` 只补规则没挖到的字段，模型给的集号不覆盖已落库的 `episodeNumber`。规则与模型都给不出名字 → **这条不动**，也不写 `tidiedAt`（以后模型可用了还能再认）。
  ③防抖（同一批只调一次模型）：`onDownloadChanged` 只在 `STATE_COMPLETED` 时把 id 投进 `pendingTidyIds`，每来一条就重置 `NAMING_TIDY_DEBOUNCE_MS = 4s` 的延时，空窗内没有新完成事件才跑一趟；一趟里最多一次模型请求、最多送 40 条标题。整趟包在 `runCatching` 里：改名是收尾的加分项，坏 JSON / 模型返回意外形状都不能连累下载、更不能挂进程。
  ④落库可回溯可撤销：`EpisodeRenameStore`（prefs `episode_rename` / `log_v1`，只留最近 600 条）一条记全 `id / batchId / oldTitle→newTitle / oldEpisodeName→newEpisodeName / oldFileName→newFileName / folder / season / episode / sourceName / at / fromAi`；`fromAi` 用来核对哪些名字真是模型给的。撤销 `undoNamingTidy(batchId)` 按批还原名字、把 `ep:` 键搬回去、台账摘掉这一批；MainActivity 的改名 snackbar 挂「撤销」。撤销后 `tidiedAt` **保留**——用户撤销就是明确不要用自动名字，后续巡检不能再改回去（也覆盖「不动用户手动命名的文件」）。
  ⑤安全：只处理本次完成事件里的 id（不扫全盘、不扫全库）；`tidiedAt > 0` 的条目直接跳过（已整理过 / 撤销过的不再覆盖）；`OfflineStore.renameItems` 一次读一次写，两次读之间被删掉的 id 跳过、只给真正落盘的条目写台账（不会留半截、台账里不会出现库里没有的记录）；撞名在批内与全库既有文件名上都比一遍，加 ` (2) / (3)`，扩展名不参与。
  ⑥播放与续播怎么跟随：`EpisodeIndexStore.moveTitle` 把 `ep:` / `eptotal:` 从旧剧名键搬到新剧名键（先写后删、取较大值不回退、连带清掉老标题分裂出的变体键、99/15 这类越界脏值按原值搬不被掩成 0）；`PlaybackProgressStore.renameSeries` 再顺手改 `last_series` 与 `recent`（`RecentPlayLog.rename` 纯函数，撞名留 `timeMillis` 最新的一条）；`pos:<uri>` 一处没碰。选集面板的「已下载」角标拿的是**源站那串脏标题**去比，改名后只剩干净剧名会对不上 → 改名时把原名与 `$` 别名段写进 `aliases`，`OfflineLibrary.sameSeries` 比当前名 + 别名，再加一层「够长的名字允许被包含」（源站脏标题里通常原样含干净剧名；短于 4 字的名字不走这层，避免误伤）。
  ⑦开关与存量：设置「更多设置」新增卡片「下载完自动整理剧集名」，`DownloadPreferences.tidyNaming` **默认开启**（沿用 `allowMobileData` 那套 prefs + StateFlow + Switch 写法）。第一次升级到本功能时库里已有的脏名字补整一次（`namingCatchUpDone` 闸门，最多 300 条，只读自己的下载记录），之后只有新的完成事件触发。
  ⑧显示名口径：`EpisodeNaming.displayName` 从 `剧名-8` / `剧名S1-3` 改成「剧名 第8集」/「剧名 S2 第3集」——用户要的就是这个形式，`剧名-8` 在一屏几十条里看不出那是集号；目录模式的 `fileName`（`S1-3` / `12`）与 `episodeLabel` 未改，仅 `displayName` 变。
- 验证：2026-11-10 `./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` 退出码 0（全量 705 用例 0 失败、2 跳过）。新增 `EpisodeTitleRulesTest` 15 例（正常剧集 / 标题带季 / 电影带年份与缺年份 / 垃圾标题规则就能剥干净且不调模型 / 只剩画质与集数时交给模型且 `fromAi` / 模型集号不覆盖落库集号 / 撞名加后缀（批内与既有文件名两种） / 非法字符与超长截断 / 整理过的不再改名 / 本来对的条目不出计划但算已整理 / 认不出名字不标记 / 没有集号又不是电影不改名 / 扩展名从 URL 兜底）、`EpisodeRenameLogTest` 7 例（台账记全、按批取回与摘掉、单条坏了只丢那一条、整段坏 JSON 返回空、老库缺 `year/aliases/tidiedAt` 补默认值、别名读回、新名不重复进别名）、`DeepSeekTitleTidyTest` 11 例（模型输出解析与 Key 空不发请求）、`EpisodeIndexStoreTest` +6、`RecentPlayLogTest` +4。
  - 改前/改后对照（同一趟 `planBatch` 真实输出，含台账 JSON）：
    `庆余年 第二季 S2 第8集.m3u8` → `庆余年 S2 第8集.m3u8`；
    `我不是大师（S2 S2 第3集.mp4` → `我不是大师 S2 第3集.mp4`；
    `HD 1080P 热辣滚烫 喜剧 (2024).mp4` → `热辣滚烫 (2024).mp4`（电影，`episodeName` 留空不拼「第0集」）；
    `1.0 全81集 庆余年全世界都以为我是废物太子$庆余年之大凉太子爷 年代穿越 第3集.m3u8` → `庆余年全世界都以为我是废物太子 第3集.m3u8`（规则就够，`ai=false`，别名留下原名与 `$` 后那段）；
    `飞速影院】HD 1080P 更新至24集 完整版.mp4` → `暗刃 第7集.mp4`（规则认不出，模型给名与集号，`ai=true`，这一批只发一次请求）；
    `庆余年 第二季 S2 第8集.m3u8` → `庆余年 S2 第8集 (2).m3u8`（同集两源撞名）；
    另有一条片名本来干净的「三体 (2023)」——没出改名计划、只补 `tidiedAt`（本来对的不乱动）。
  - `naming_tidy_setting.png`（模拟器 compat_api33，debug 画廊 `--es screen sources` 点「更多设置 展开」）：新卡片排在「允许移动数据下载」之后、「AI 智能解析」之前，样式与前者一致，Switch 实测为开（默认值），bounds 标题 [84,1122][458,1185]、说明两行 [84,1193][859,1319]。
  - `downloads_named_rows.png`（debug 画廊 `--es screen downloads`）：下载行标题实测渲染成「三体 第8集」（新口径）。
- 未验证：真机上「下载完成 → 4s 攒批 → 改名 → snackbar 撤销 → 离线播放仍能命中缓存」这条整链没跑完——模拟器上没有任何离线记录，跑通要先从订阅源真下一集（Cloudflare + 给源站压任务），按约定装机与真实下载由用户自测。规则层与台账层是 JVM 直测，`OfflineDownloadManager` 的编排（object + Context）没有单测，与工程里该类既有的测试口径一致。模型那一路只测了解析与「Key 空不发请求」，没真联网。
- 备注：`EpisodeRename.oldFileName` 里的「改前文件名」是按记录**现在的名字**同一套规则拼出来的展示串（缓存里从来没有那个文件），只为对照可读；真正参与匹配的是 `title` / `aliases`。存量补整理一次的上限 300 条，超出的老条目要靠新的完成事件或后续版本再整。
- 状态更新：2026-11-10 done（705 单测 0 失败；7 条改前/改后对照 + 设置开关与下载行两张实测截图）

### T-0019 · 海报统一向元数据源要（原站图降成兜底），卡片滚到哪儿补到哪儿

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + 模拟器真实搜索截图 + `run-as` 读 prefs 取证）
- 状态：done
- 范围：PosterMetadata.kt（新增，纯 JVM：地址规范化与查询 URL 拼法、缓存键 / TTL / 容量、匹配规则、条目 JSON 编解码）、PosterMetadataRepository.kt（新增，`StringPreferences` + `PosterSourceStore` + `PosterCacheStore` + `PosterTextFetcher` + `PosterMetadataRepository` 编排层）、EpisodeTitleRules.kt（新增 `seriesKey` / `seriesSeason` 两个对外口；`PROGRESS_TOKEN` 补裸集号 `第N集`、`QUALITY_TOKEN` 补 `正片 / 国语版 / 中字`、`GENRE_TOKEN` 补 `国产剧 / 国产动漫 / 欧美剧 / 内地剧 …`）、AppContainer.kt（`posterSources` / `posterMetadata`）、ViewModels.kt（`SearchViewModel.ensurePoster` + `applyPoster`；`HomeViewModel.backfillMissingCovers` 改成元数据优先、原站详情页抓图兜底；`SourcesUiState` 加 `posterLookup` / `posterSources` 与四个动作）、ui/Components.kt（`VodRow` 加 `onNeedPoster`）、ui/Screens.kt（`DiscoverScreen` 与 `recommendationItems` 接线；`SourcesScreen` 新增 `PosterSourceCard`）、MainActivity.kt（`onNeedPoster` 接线；在线详情页按片名回查列表里最新那份卡）、ui/ScreenPreviews.kt + app/src/debug/.../PreviewGalleryActivity.kt（预览参数）；测试新增 PosterMetadataTest.kt 19 例、PosterMetadataLookupTest.kt 11 例
- 依据：用户原话「那如果是这样的话，所有的剧集都不从原来的站点取海报了，都从你这个海报会员取，你觉得行吗」。结论：可行，按这个改——订阅源的列表页基本不给图（booksru 实测 78 条结果一屏全是占位块），统一向元数据源要反而一致
- 取图优先级（就是实现顺序）：① 元数据源命中 → 直接替换 `AggregatedVod.pic`，不管原站有没有图；② 没命中 / 超时 / 源挂了 → 不动 `pic`，原站给过图就仍是原站图（回退不是额外一条路径，而是「不 patch」）；③ 两处都没有 → `CoverImage` 画占位图；④ 匹配成功过一次就把「剧名+年份 → 海报 URL」落库，之后读缓存不再联网
- 方案要点：
  ①元数据源是**新类型**，跟播放订阅源分开存（prefs `poster_sources`）：`PosterMetadataSource(id, name, base, enabled)`，默认一条 `https://cj.lziapi.com`；填域名（`https://a.com`）和直接把接口地址粘进来（`…/api.php/provide/vod/?ac=detail&wd=x`）都能用（`normalizeBase` 去查询串与尾斜杠，`searchUrl` 认出已有 `provide/vod` 就不叠第二层）；同一个站按域名去重；用户删空后不再自动种回默认。设置页「更多设置」里新增卡片：总开关 + 地址列表（逐条停用 / 删除）+ 添加框，非 http(s) 的地址不收并给一句提示。
  ②关键词必须先剥干净：卡片上的标题是 `1.0 15集全 三体 国产动漫` 这种源站脏名，原样发过去一条也搜不到。`EpisodeTitleRules.seriesKey` 剥别名段 / 季号 / 画质 / 集数 / 类型词，`PosterMatchRules.trunk` 再剥结尾拼的年份，最后取**第一个空格段**当关键词。三处坑都是模拟器上实测出来的：`1.0 正片 …（国语版）` 的关键词曾是 `正片`、`4.0 第24集完结 …` 的曾是 `第24集`、`1.0 第21集 …` 的曾是 `第21集`，为此给 `PROGRESS_TOKEN` 补了裸集号 `第\s*\d{1,4}\s*[集话期]`、给 `QUALITY_TOKEN` 补了 `正片 / 国语版 / 中字`、给 `GENRE_TOKEN` 补了 `国产剧 / 国产动漫 / 欧美剧 / 内地剧`（这几条同时也让 T-0018 的文件名更干净，改名那 15 条单测一条没坏）。
  ③匹配保守（这类接口 `wd=` 是模糊匹配，实测「我不是大师」返回 2000 条、前三条里两条毫不相干）：候选与查询都归一到主干后**只允许两种相等**——完全相等，或只差「空格后面的标签段」（`三体 国产` ↔ `三体`；`暗刃觉醒` 与 `暗刃` 没有空格边界，仍算两部片）；标签段最多两段、每段 ≤8 字，段里带 `重制 / 剧场版 / 番外 / 导演剪辑` 这类版本标记就不算标签（`凡人修仙传 重制版` 不贴 `凡人修仙传` 的图）；`电影解说 / 预告 / 花絮 / 盛典` 等 25 个词直接排除；年份差 >1 不采用，且**年份字段为空时用名字里拼的那年**（`斗罗大陆2021` vs 元数据站 2018 动画版差 3 年 → 不贴，这条是模拟器截图里抓出来的真错贴）；候选没 `vod_pic` 不选；查询带季号而候选是另一季不选。认不准就返回 null，退回原站图 / 占位图。
  ④缓存分两层：内存 access-order LRU 200 条 + prefs `poster_cache` 落库 200 条（超出按 `savedAt` 淘汰最旧）。命中条目 TTL 90 天，未命中（含 HTTP 异常）只当 1 小时冷却，期内不再为同一个名字打网络，过期允许再认一次（源站可能补了条目）。键是 `归一化剧名|四位年份`，读的时候按「同年 → 差一年内 → 无年份」依次退让；退让到无年份那条时还要核对它命中的年份（`yearFits`），否则同名片不同年会互贴。
  ⑤打站控制：单次硬超时 5s（`withTimeoutOrNull` + connect/read 5s）、`Semaphore(2)` 限同时_in flight_、同一部剧的并发查询用 `CompletableDeferred` 合并成一次、多个源串行试（第一个匹配上就停）。**没动搜索主流程**：`CrossSourceSearch` 的 `coroutineScope/async/awaitAll` 与 transport 的 10s 超时一个字节没改，补图只在 ViewModel 层 aggregate 之后按片名贴回。
  ⑥按需补图（不是整页排队）：`VodRow` 里 `LaunchedEffect(vod.name)` 在卡片组成时、且 `pic` 为空才调 `searchVm.ensurePoster`，所以滚到哪儿补到哪儿；结果列表与「为你推荐」两份列表都接了，`applyPoster` 按片名同时替换两份。这样 78 条结果不会一次全打元数据站，也就不用再设「前 24 条」这种上限（先前那版设了，实测把 `BATCH_LIMIT` 删掉更贴合真实使用）。在线详情页拿的是点卡片时的快照，海报后到就看不到 → 详情页渲染时按片名回查列表里最新那份，图跟上。
  ⑦`vod_play_url` 只存不用：命中时把首条线路前 3 行按 `名字$URL` 存进 `playUrls`（截断 512 字符，实测整串 5KB+）、线路名列表存进 `playFrom`、最大集数存进 `episodeCount`。接线路是下一版的事，本次只作为对照与备用信息。
  ⑧下载记录自愈同步改口径：`HomeViewModel.backfillMissingCovers` 先问元数据源（`poster()`），拿不到且有 `detailUrl` 才回退原来的 `SubscriptionPipeline.fetchPoster(detailUrl, referer)`；下载入队时的封面直接来自已补好的卡片，因此下载列表与搜索结果一致。
- 验证：2026-11-10 `./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` 退出码 0（全量 735 用例 0 失败、2 跳过；新增 `PosterMetadataTest` 19 例：多季按季号选、解说 / 预告不匹配、无空格边界的包含一律拒绝、年份差 >1 不采用、名字里拼的年份参与判定、版本变体标记不互贴、`三体 国产` 这类空格标签段算同一部而过长那段不算、无图候选不选、年份更近优先于原样同名、域名与整条接口地址都能拼 URL、非 http 不收、退让键序、`yearGap`、TTL 边界、200 条淘汰最旧、编解码往返与坏数据；`PosterMetadataLookupTest` 11 例：命中长期复用 / 年份退让 / 差两年重查、只读缓存不联网、5 路并发只发一次、miss 冷却与过期再试、总开关与地址停用都不发请求、HTTP 异常只当没海报、脏标题的关键词只用剧名主干（`正片` / `第39集完结` / `第24集` / 括号注解都不进关键词）、备用线路只存前 3 行且 ≤512 字符、退让到无年份缓存也核对命中那年、源列表增删停用与删空不种回）。
  - 模拟器 compat_api33（1080×2400，density 420）真实搜索取证（唯一订阅源 booksru.net，过 Cloudflare 约 17-25 秒）：
  - `poster_search_douluo.png`（搜「斗罗大陆」，78 条）：`1.0 已完结 斗罗大陆电视剧 国产剧` 与 `1.0 第40集完结 斗罗大陆 国产剧` 都贴上了真海报（后一条正是裸集号那条）；`0.0 已完结 斗罗大陆9528` 与标题只有 `2` 的条目保持占位图；`2.0 已完结 斗罗大陆2021 国产剧` 修年份判定后**不再**被贴 2018 动画版的图。
  - `poster_search_douluo_deep.png`（同一趟往下滚三屏）：滚进视野才补图生效——`4.0 HD 斗罗大陆 动画片`、`5.0 已完结 动态漫画·斗罗大陆4终极斗罗 国产动漫` 有海报，元数据站没有的 `斗罗大陆4终极斗罗` 两个版本与 `5` 仍是占位图。prefs 里对应 9 条：3 命中 / 6 未命中，命中的 `斗罗大陆肖战版|` 记着 `matched_year 2021`、`play_from liangzi,lzm3u8`、`episodeCount 40`、`playUrls` 206 字符。
  - `poster_search_santi.png` + `poster_search_santi_deep.png`（搜「三体」）：`1.0 15集全 三体 国产动漫`、`1.0 正片 碟中谍6：全面瓦解（国语版） 动作片`、`5.0 第39集完结 熟年 国产剧`、`6.0 完结 成为伊丽莎白 欧美剧`、`6.0 全集完结 我老婆是帮派女神` 都出真海报；`6.0 HD 碟中谍6【影视解说】 影视解说` 按解说条目拒贴、`10.0 已完结 它在掌心呼啸而过 短剧`（元数据站没有）保持占位图。
  - `poster_source_setting.png`：设置页「统一海报源」卡片（开关为开 + `cj.lziapi.com` 已启用 + 删除 / 添加地址入口）渲染正常。
  - 「庆余年」也实测了，结论要如实说：booksru 这个源上 78 条结果几乎全是衍生短剧与 SEO 拼串（`庆余年全世界都以为我是废物太子`、`半拍心跳暖余年`、`宠物店的小秘密2021动漫免费观看完整版`），元数据站只有两站都有的那几条（`半拍心跳暖余年`、`岁岁有余年`、`春酒庆团圆` 出图），其余按拒贴规则留占位图——不是补图链路坏了，是这个源上没有正片条目。
- 未验证：真机（用户自测）。元数据源挂了 / 断网时的表现只做了单测级验证（`fetcher` 抛异常 → 只当没海报并进 1 小时冷却，列表照常用原站图 / 占位图），没在模拟器上真拔网线跑一趟；备用线路 `playUrls / playFrom / episodeCount` 存了没用（下一版接线路时才读）；元数据源多于一个时的顺序试法只到单测（两个地址、第一个匹配上就不再打第二个）。
- 备注：①补图完全在 ViewModel 层，`poster()` 任何失败都只返回空串，因此「源挂了整页仍能搜」是靠不 patch 实现的，没有额外降级代码；②详情页 `openDetails` 里 `recordView` 记的仍是点开那一刻的封面（海报后到时靠 `HomeViewModel.backfillMissingCovers` 自愈），这条与 T-0013 的最近浏览补图是同一条路径；③`EpisodeTitleRules` 那三个 token 表是为海报补的，改名（T-0018）共用它们，因此文件名里的 `正片 / 国产剧 / 第N集` 也不会再出现——已整理过（`tidiedAt > 0`）的老记录不回头重改。
- 状态更新：2026-11-10 done（735 单测 0 失败；真实搜索四张截图 + prefs 命中统计；过程中抓到并修掉三处关键词切分缺陷与一处同名不同年的错贴）

### T-0020 · 搜索结果卡海报贴到卡片最左边（上下圆角切齐），占位块换成生成底图

- 提出：2026-11-10
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + 模拟器深浅两套主题截图 + 局部放大核对圆角）
- 状态：done
- 范围：app/src/main/res/drawable-nodpi/poster_placeholder.webp（新增，16K）、ui/Components.kt（`cardCorner` 从 `cardShape` 里提出来、`CoverPlaceholder` 换成底图 + 渐变遮罩、`VodRow` 海报贴左且高度跟随卡片）
- 依据：用户原话两句——「你站位图也做一个好看一点的，你用 image 2.1 生图，生成一个好看一点的站位图，也别空着」；「第一张好看，但是你要顶着搜索结果区块的左侧，不能再留一条背景色，它就很难看…要把海报顶着最左侧边，然后上下用圆角切一下」
- 方案要点：
  ①贴左：`Row` 上去掉 `padding(start = 12.dp)`，海报左边那条 12dp 的卡片底色就没了。整行仍是 `.clip(cardShape)`，海报自己的 `clip` 只负责切右边两个角（8dp），左上 / 左下给 `cardCorner`，与卡片角同心（同圆心同半径，所以不会在海报角和卡片角之间露白缝）。为此把 `val cardShape = RoundedCornerShape(18.dp)` 拆成 `cardCorner = 18.dp` + `cardShape = RoundedCornerShape(cardCorner)`——两处半径各写一遍迟早对不上。
  ②海报高度：只贴左还不够。带来源圆点的那几张卡片约 148dp 高，海报若还是固定 120dp，就等于把「一条背景色」从左边搬到了上下两条。改成海报高度 = `max(120dp, 文字列实测高)`：`Modifier.onSizeChanged` 挂在文字列上（列高只由内容决定，与海报高度互不牵引，不会成环；挂整行就成环——海报越高→行越高→海报越高）。宽度仍 84dp、`ContentScale.Crop` 只裁不拉伸。仍不能用 `IntrinsicSize.Min`（Coil 的 SubcomposeLayout 被问内在尺寸会崩），`matchParentSize` 是 BoxScope 的、且给松约束。文字列左内边距 12→14dp（海报右角切了 8dp，12dp 看着偏挤）。点击区没动：`clickable` 还挂在整行。
  ③占位底图：Qwen-Image 2.1 生成的 `qwen21_00168_.png`（768×1344，PNG 732K）→ `sips -Z 1260` 缩到 720×1260 → `cwebp -q 90` = **16K**，落 `drawable-nodpi/poster_placeholder.webp`（与既有 `noresult.webp` 等同一目录同一套路），APK 仍 24M。`CoverPlaceholder` 改成 `Image(Crop)` 铺满 + 一层 `verticalGradient`（顶部 10% 深、中段透明、底部 35% 深）保证压字可读。三条「没有图」的路（URL 为空 / Coil 加载失败 / 元数据源没命中）都落到这一张，同页不混两种占位。
- 验证：`:app:assembleDebug` + `:app:testDebugUnitTest --rerun-tasks` → 735 tests / 0 failures / 2 skipped（这次没加单测：改的是布局与资源，规则层一行没动）。模拟器 compat_api33（1080×2400，density 420）：
  - `poster_flush_douluo.png`：搜「斗罗大陆」，`1.0 已完结 斗罗大陆电视剧 国产剧`、`1.0 第40集完结 斗罗大陆 国产剧` 的海报顶到卡片最左沿，左边无底色条；`0.0 已完结 斗罗大陆9528`、`2`、`2.0 已完结 斗罗大陆2021`（元数据站拒贴）三张显示新底图。
  - `poster_flush_corner_zoom.png`：局部 3 倍放大，海报左上 / 左下被卡片 18dp 圆角切齐，右上 / 右下 8dp，与卡片角之间无白缝。
  - `poster_placeholder_home.png`：首页大卡（350dp 全宽）与「最近浏览」小卡（56×74）也走同一张底图，大卡里 Crop 取中段（胶片盘上半 + 霓虹勾边），标题压在其上仍可读。
  - 浅色主题另截一张核对（`cmd uimode night no`）：底图是深色，落在白色卡片上像一张真海报，圆角切割一致；已切回深色。
  - 海报仍是共享元素：点开在线详情页，圆角小海报飞到整幅直角海报、落地正常（截图未入库）。
- 未验证：`MiniSeriesCard`（首页横滑小卡）的海报右两角仍是直角，本次按要求只改搜索结果卡；占位底图在 720×1260 用于 945px 宽的首页大卡是 1.3 倍放大，肉眼没看出颗粒，没做像素级对比。
- 备注：①占位底图 720×1260（0.571）与卡片海报位 84×~148dp（0.57）几乎同比例，Crop 基本不裁；②`cardHeight` 初值 120dp，首帧测完文字列再校正一次——行高本来就由较高的那一栏决定，所以卡片不会跳一下；③资源用 `drawable-nodpi` 而不是 `drawable-xxhdpi`：显示尺寸全靠修饰符给，nodpi 不参与密度缩放，与既有三张 empty-state 一致。
- 状态更新：2026-11-10 done（735 单测 0 失败；海报贴左 + 圆角切齐、占位底图 732K→16K）

### T-0021 · 已下载剧集详情页去掉「删除整部」按钮

- 提出：2026-11-12
- 环节：实现 / 验证
- 负责：实现（bmad-build 口径），验证 fei_verify 口径（gradle 单测退出码 + 真机详情页截图）
- 状态：done
- 范围：ui/Screens.kt（`DetailScreen` 删 `onDeleteSeries` 参数与对应的 `TextButton` 块）、MainActivity.kt（离线详情页调用处删 `onDeleteSeries` 实参）
- 依据：用户原话「剧集的详情页，不要弄个删除全剧的按钮，这个太sb了」
- 验证：`./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0，738 用例 0 失败 2 跳过；真机装上后离线详情页只剩「继续播放 / 继续下载 / 剧集网格」，无删除入口
- 未验证：下载管理页分组头上的删除图标保留（用户说的是详情页），没有单独截图核对
- 备注：`OfflineDownloadRules.formatBytes` 与 `Icons.Default.DeleteOutline` 在下载管理页仍在用，未产生无用导入

### T-0022 · 详情页剧集网格混入热播榜里别的剧（第 13 格「120」）

- 提出：2026-11-12
- 环节：实现 / 验证
- 负责：实现 + 解析层单测
- 状态：done
- 范围：EpisodeList.kt（`vodIdOf` / `keepSameVod`）、EpisodeListTest.kt
- 依据：用户原话「怎么会有一个120集，是什么鬼」。真机详情页「已下载 12 / 共 13 集」，网格第 13 格显示「120」。
- 根因：booksru 详情页的播放地址是 `/play/<影片id>/<线路>/<集>.html`（不匹配 `/vodplay/`），解析落到通用兜底；页面底部热播榜 `<a href="/t/1963949.html" title="沧元图第120集免费播放">` 同域名、文字带「第N集」，被当成一集，集号 120。
- 修法：解析时从详情页路径末尾取影片 id（`/video/810179235.html` → 810179235），播放入口里含该 id 的链接够 3 条才只留这些；不够保持原样。MacCMS 分支同样过滤。
- 验证：`./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0，740 用例 0 失败 2 跳过（新增 2 条）；真机 25019PNF3C 装新包后同一详情页显示「已下载 12 / 共 12 集」，网格 1–12 全带勾、无 120。
- 未验证：其它站点（非 `/play/<id>/` 形态、详情页地址末尾不是影片 id）不受该过滤影响，但没有逐站回归。

### T-0023 · 续播进度被站点脏标题分裂成两把键，详情页永远显示第 1 集

- 提出：2026-11-13
- 环节：实现 / 验证
- 负责：实现 + 存储层单测
- 状态：needs-verification
- 范围：MediaTitle.kt（新增 `progressSeriesKey` / `withoutProgressNoise`，`sameProgressSeries` 改用它）、EpisodeIndexStore.kt（`mergeVariantKeys` 分组改用新键）、MediaTitleTest.kt、EpisodeIndexStoreTest.kt
- 依据：用户原话「播放进度的问题还存在，这部剧还是显示播放到第一集」。
- 根因：续播键的同剧判定（`MediaTitle.progressCore`）只剥括号注解与尾部标记，不剥站点拼进标题的评分/集数状态/类型标签。首页大卡带着搜索页标题 `9.0 第12集已完结 把黑夜点燃 悬疑剧` 续播，离线详情页拿下载记录里的 `把黑夜点燃 悬疑剧` 读进度——两边归一不到一起，详情页读到 0 → `offlineResumeIndex` 退回第 1 集起播 → 回写把干净键冻在 1，之后每次都是「看到第 1 集」。真值还可能留在脏标题那把键上，只是读不到。
- 修法：新增 `progressSeriesKey`：在原有剥离基础上再剥评分前缀、集数状态、类型标签（复用 `seriesKey` 的 RATING_PREFIX / STATUS_TAG / GENRE_TAG / RATING_TOKEN），季名括号仍保留；`sameProgressSeries` 与启动合并都改用它，历史分裂键在启动时自动并成一把（集号取大）。
- 验证：2026-11-13 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0，743 用例 0 失败 2 跳过（新增 3 条）。模拟器 compat_api33 注入同形态分裂数据（`ep:9.0 第12集已完结 把黑夜点燃 悬疑剧=8` + `ep:把黑夜点燃 悬疑剧=1`）后装新包启动：prefs 只剩一把键、值 8；首页大卡与最近浏览均显示「上次看到第 8 集」（截图 /tmp/home8.png）。
- 未验证：真机 25019PNF3C 无线调试掉线，未能读出用户手机上的 `playback_progress.xml` 确认实际脏标题形态与真值是否还在；用户手机上的历史数据修复效果需装机后自测。
- 备注：`GENRE_TAG` 会把同名不同载体的剧并成一部（`斗罗大陆 动漫` 与 `斗罗大陆 电视剧` → `斗罗大陆`），与 T-0013 的 `seriesKey` 取舍一致；若日后真出现同名片，再给进度键加载体维度。

### T-0024 · 续播集号被写回第 1 集的两条路径 + 断点反推自愈

- 提出：2026-11-13
- 环节：实现 / 验证
- 负责：实现 + 规则层单测
- 状态：done
- 范围：ViewModels.kt（`resumeFromVod` 两条分支的续播目标取值、`HomeViewModel.publish` 调自愈）、AppContainer.kt（`repairEpisodeFromPositions`）、PlaybackProgressRules.kt（`inferredEpisodeFromPositions` / `repairedEpisode`）、EpisodeIndexStoreTest.kt、PlaybackProgressRulesTest.kt
- 依据：T-0023 修完分裂键后，真机 prefs 里 `ep:把黑夜点燃 悬疑剧` 被反推修成 5 之后又被写回 1，首页仍显示「上次看到第 1 集」。
- 根因（一）：`resumeFromVod` 用**在线源**的集数校验记录（`validatedLastEpisodeOf(title, 源集数)`）。源比离线进度短时记录被判成 0 → 目标集退到第 1 集 → 详情页分支里 `target == 0` 还会把 1 回写进记录。MacCMS 直链分支同样按小线路数取到第 1 条线路，起播后 `publishCurrentEntry` 回写 1。
- 根因（二）：记录一旦被压成 1，记录本身已不可信；但逐集断点（`pos:<uri>`）还在，是唯一能证明看到第几集的证据。
- 修法：①续播目标改用 `lastEpisodeOf`（记录自身已知总集数校验），源集数只用于「目标集不存在时兜底选集」；②新增 `repairEpisodeFromPositions`，每次首页发布时对每部已下载剧从断点反推最大有断点集号，仅在记录 ≤1 且反推 ≥2 时写回。
- 验证：提交 28513b6 / f5deb11。2026-11-13 `./gradlew :app:testDebugUnitTest :app:assembleDebug` 退出码 0，746 用例 0 失败 2 跳过（新增 3 条）。真机 25019PNF3C 装包前后对比：装前 `ep:把黑夜点燃 悬疑剧 = 1`，启动后变 6；按 12 集下载记录的地址逐条比对断点，第 1-6 集分别有 43.7/42.9/42.7/41.1/45.7/14.8 分钟断点、第 7-12 集无断点，反推值 6 与断点一致；连续 force-stop 重启两次后仍为 6，没有被写回 1。模拟器上同一份脏数据首页显示「上次看到第 8 集」，未回退。
- 未验证：手机设了数字密码，锁屏状态下截不到 App 界面，首页大卡「上次看到第 6 集」的画面没截到，只有数据层与模拟器 UI 佐证。
- 备注：自愈按「记录 ≤1 才触发」设计，用户真的重看第 1 集时首页会先显示旧进度（断点仍在后面几集），等看到第 2 集以后自然一致。若日后确认要区分「重看第 1 集」，需要给断点加时间戳。

### T-0025 · 下载管理页缺批量操作（全部暂停 / 全部开始 / 全部重试）

- 提出：2026-12-28
- 环节：设计 / 实现 / 验证
- 负责：实现 + 规则层单测 + 真机截图
- 状态：done
- 依据：用户原话「现在下载页面缺少批量操作按钮，比如全部暂停全部开始，你设计一下，增加一下」。
- 范围：OfflineDownloadRules.kt（新增 `batchTargets`）、ViewModels.kt（`pauseAll`/`resumeAll`/`retryAll`）、ui/Screens.kt（DownloadsScreen 批量栏）、MainActivity.kt（接线）、OfflineDownloadRulesTest.kt
- 设计：批量栏在筛选 chip 下方、右对齐文字按钮，跟随当前 tab——「下载中」出 [全部暂停 (n)] [全部开始 (n)]，「失败」出 [全部重试 (n)]，「已完成」无批量操作（组头已有删整部）。n=状态允许该动作的任务数，为 0 时禁用。语义：全部暂停只碰排队/下载中；全部开始碰已暂停/等待网络/等待 WiFi（仍走网络闸门）；全部重试把所有失败重入队（获取地址失败走重新解析，与单条重试同路径）。
- 验证：`./gradlew testDebugUnitTest assembleDebug` + 真机截图（下载中/失败两个 tab）
- 验证：2026-12-28 `./gradlew testDebugUnitTest assembleDebug` 退出码 0，OfflineDownloadRulesTest 33 用例 0 失败（新增 1 条）。真机 25019PNF3C 装包后截图：下载中 tab 全部暂停/全部开始置灰（0 目标）、失败 tab 全部重试 (5) 可用、已完成 tab 无批量栏（见 verification-ledger 2026-12-28T19:50）。
- 未验证：批量按钮真机点击效果（下载中 0 任务；点全部重试会真实启动 5 个下载，未代点）。用户下次有下载任务时可自测全部暂停/开始。

### T-0026 · 失败任务批量删除

- 提出：2026-12-28
- 环节：实现 / 验证
- 负责：实现 + 真机点测
- 状态：done
- 依据：用户原话「失败应该可以全部删除」（T-0025 批量栏只配了重试）。
- 范围：ui/Screens.kt（失败 tab 加「全部删除 (n)」，error 色、放最右）、MainActivity.kt（复用 `pendingEpisodeDelete` 确认弹窗 → `removeBatch`）
- 验证：2026-12-28 `./gradlew testDebugUnitTest assembleDebug` 退出码 0。真机截图确认按钮渲染；实点「全部删除」出确认框（「删除 5 集？共 0 B」），点「取消」任务仍在（见 verification-ledger 2026-12-28T19:52）。
- 未验证：确认框点「删除」的实际删除效果（不代删用户数据；`removeBatch` 为「删整部」线上已有路径）。

### T-0027 · 「已完成」按剧折叠，集目直接列在剧名下

- 提出：2026-12-28
- 环节：设计 / 实现 / 验证
- 负责：实现 + 真机截图
- 状态：done
- 依据：用户原话「应该可以按剧折叠，一集一集就不要分区域了，就直接在剧集名下以列表展示」。
- 范围：ui/Screens.kt（`SeriesCompletedCard` 取代 `SeriesGroupHeader`+逐集 `DownloadRow`：一张卡=组头(折叠箭头/剧名/集数体积/删整部)+集目列表行(播放/删除)；`collapsedSeries` 记住折叠；组内按集号排序）
- 验证：2026-12-28 `./gradlew testDebugUnitTest assembleDebug` 退出码 0。真机截图：展开列表（/tmp/completed_card.png）、点组头折叠（/tmp/collapsed.png）、集号 1-15 顺序正确（uiautomator 复核）。
- 未验证：折叠状态在离开页面后不保留（按屏内 remember，重进下载页恢复全展开）——如需跨会话记忆另开任务。

### T-0028 · 缓存占用把播放缓存算进下载（72G 误导）

- 提出：2026-12-28
- 环节：实现 / 验证
- 负责：实现 + 真机核对
- 状态：done
- 依据：用户原话「下载里缓存占用统计有误吧，现在统计有72g」。
- 根因：播放与下载共用一个 SimpleCache（`filesDir/downloads`，`NoOpCacheEvictor` 永不淘汰），`cacheSpaceBytes` 扫整个目录。真机缓存库核对：91,795 个分片共 72 GB，下载记录只有 27 条——大头是在线播放写入的分片，不是下载。
- 范围：OfflineDownloadManager.kt（新增 `cacheBreakdownFlow`：下载占用=任务快照 sizeBytes 之和，播放缓存=目录总量-下载占用）、ViewModels.kt、MainActivity.kt、ui/Screens.kt（下载页文案「缓存占用 总数（下载 X · 播放缓存 Y）」；首页仍只显示总数）
- 验证：2026-12-28 gradle 退出码 0。真机显示「缓存占用 72.2 GB（下载 12.3 GB · 播放缓存 59.9 GB）」；`du -s` 目录实测 72.4 GB 对得上。
- 未验证：播放缓存清理与上限——分片键全是 URL，下载与播放混在同一命名空间，按键区分不可靠；要清理或加上限需先把播放缓存拆到独立目录（另开任务，待用户确认）。

### T-0029 · 播放缓存独立目录 + LRU 2GB + 设置页清理按钮

- 提出：2026-12-28
- 环节：设计 / 实现 / 验证
- 负责：实现 + 真机端到端
- 状态：done
- 依据：用户原话「设置里加『清理播放缓存』按钮，给播放缓存设 LRU 上限（比如 2 GB，超了自动淘汰最久没碰的）」（T-0028 遗留项）。
- 范围：OfflineDownloadManager.kt（`playbackCache()` 独立目录 `files/playback_cache` + `LeastRecentlyUsedCacheEvictor(2GB)`、`clearPlaybackCache` 逐键 removeResource、`playbackCacheBytes` 用 getCacheSpace 不扫盘）、NetworkMediaSourceFactory.kt（按 offlineOnly 分流：离线读下载缓存，在线读写播放缓存；media3 1.11 CacheDataSource 只支持单缓存）、PlayerEngine.kt（注入两个缓存）、ViewModels.kt/MainActivity.kt（文案流+接线）、ui/Screens.kt（设置页「播放缓存」卡片+清理按钮）
- 验证：2026-12-28 `./gradlew testDebugUnitTest assembleDebug` 退出码 0。真机端到端：①离线播放回归——已完成集起播带「离线」标、断点 44:03 正确；②在线播放——发现页《凡人修仙传》第1集在线播，`files/playback_cache` 从 4KB 涨到 10.5MB；③设置页卡片显示「当前占用 10.5 MB」，点「清理播放缓存」后卡片变「当前占用 0 B」、snackbar「播放缓存已清理」、目录 du 剩 32KB（仅库文件）。
- 未验证：LRU 2GB 实际淘汰——需要连续在线播放攒满 2GB 才能触发，未实测；evictor 为 Media3 标准 LeastRecentlyUsedCacheEvictor。旧下载目录里 59.9 GB 历史播放分片无法按键区分（键全是 URL，与下载混存），要释放只能清空下载缓存重下 25 集，待用户决定。

### T-0030 · 清空下载缓存（含旧版残留播放分片）

- 提出：2026-12-28
- 环节：执行 / 验证
- 负责：执行 + 真机核对
- 状态：done
- 依据：用户原话「清空整个下载缓存，把现在已经下载都删了」「不用了，直接删吧」（不备份清单）。
- 执行：下载任务记录已清空（`offline_downloads.xml` items_v1=[]，用户侧/界面删除已完成）；force-stop 后 `run-as rm -rf files/downloads` + 删 `exoplayer_internal.db*`（下载 SimpleCache 索引与 59.9 GB 无主播放分片一并抹掉；播放缓存表顺带清，当时仅 32KB）。
- 验证：重启无崩溃；下载管理页 下载中(0)/已完成(0)/失败(0)、缓存占用 0 B（下载 0 B · 播放缓存 0 B）；首页「已下载 0 部 · 0 B」空态正常；`files/` 实测剩 39KB；手机 /data 空闲从 ~608GB 涨到 ~666GB。播放进度记录（凡人修仙传 上次看到第 1 集）按设计保留。
- 未验证：无（破坏性范围即用户指定范围）。

### T-0031 · 独播库播放页 base64 混淆流地址导致「获取地址失败」

- 提出：2026-12-28
- 环节：实现 / 验证
- 负责：实现 + 单测 + 真机端到端
- 状态：done
- 依据：用户原话「我现在下载低智商犯罪，还是下载不了啊」。真机复现：独播库《低智商犯罪》第1集任务落「失败 · 获取地址失败」。
- 根因：dbku.tv 播放页（/vodplay/144727-1-1.html）把流地址写成 base64 混淆（`url":"aHR0cHMlM0Ev...=="`，解码后 percent-decode 得 `https://vid.dbokutv.com/.../chunklist.m3u8`）。`WebLinkParser` 现有提取模式（HTML 属性/引号/JS 变量）全部要求字面量含 `.m3u8`，不认 base64 → `extractStreamCandidates` 空 → NO_STREAM → 失败。此前独播库「HLS 清单 200」的结论来自浏览器实测，未覆盖 app 的 HTTP 解析路径。
- 范围：WebLinkResolver.kt（新增 base64 候选提取：url 类键后跟 `[A-Za-z0-9+/]{20,}={0,2}` 候选 → Base64 解码 → 手动 percent-decode（不碰 `+`）→ `looksLikeStreamUrl` 校验后纳入候选链）、WebLinkResolverTest.kt（真实 dbku 样本单测）
- 过关条件：`./gradlew testDebugUnitTest assembleDebug` 退出码 0；真机重试《低智商犯罪》第1集进入下载中/已完成。
- 验证：2026-12-29 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（WebLinkResolverTest 34 条全绿，含 3 条新增 base64 用例；首跑 2 条失败——正则没匹配 JSON 引号键 `"url":"`，补 `["']?` 后全绿）。装机（Streamed Install Success）后真机端到端：失败 tab「全部重试 (1)」→ 任务即进入「下载中 (1)」（不再「获取地址失败」）→ 约 2 分钟后「已完成 (1) · 528.7 MB」→ 点播放，进度 00:06→00:18 前进、画面出真实视频帧（/tmp/player.png）。
- 未验证：其他 MacCMS 混淆站点未抽样；base64 候选排在字面量候选之后，若同页同时存在两种形态优先用字面量（单测未覆盖该共存场景）。

### T-0032 · 下载风控：集级并发闸门 + 按站点分片节奏 + 设置页节奏选项

- 提出：2026-12-29
- 环节：设计 / 实现 / 验证
- 负责：实现 + 单测 + 真机
- 状态：doing
- 依据：用户原话「会不会下载速度过快，同时下载过多，会导致被封禁？如果这样的话是否可以做一个放风控的策略」。
- 现状风险：分片并发全局 24；集级并发无上限（media3 同跑全部未暂停任务）；已有保护仅单分片 3 次退避重试 + 累计 3 次 403 后全局降并发到 2（进程内）。代码注释已记「该 CDN 防护是按 IP 概率/速率性的」——403 实测发生过。
- 方案：
  1. 集级闸门：新停因 STOP_REASON_THROTTLED=4，mapState 映射为「排队」；纯函数 throttlePlan(entries, cap) 算出要挂起/放行的 id（FIFO，不碰用户暂停与网络停因）；OfflineDownloadManager.refresh() 后应用。
  2. 分片节奏：SegmentThrottle 改按 host 计并发（快速 24 / 标准 6 / 保守 2），请求启动加最小间隙+抖动；429 与 403 同等触发退化。
  3. 设置页「下载节奏」三档（快速/标准/保守，默认标准），prefs 键 download_pace；集级上限 无限/2/1。
- 过关条件：throttlePlan 单测全绿；gradle 退出码 0；真机连下 3 集确认同时只有 2 集在跑、其余显示排队、先完成的自动放行。
- 验证（部分）：2026-12-29 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（OfflineDownloadRulesTest 38 条全绿，含 throttlePlan 4 条 + DownloadPace 1 条）。新 APK 已装机（Streamed Install Success）。
- 未验证：真机闸门行为未观察到——用户当时已手动暂停全部 8 集（行显示「已暂停」，闸门按设计不碰用户暂停的任务），且用户正在用手机处理其他 App，未继续代操作。待用户空闲时点「全部开始」核对：2 集下载中带进度、6 集排队、先完成自动放行。
- 补充（2026-12-30）：拉取设备 ExoPlayerDownloads 表 + ThrottleGate 日志核实——闸门工作正常：当前节奏档是「保守」（cap=1），所以同时只跑 1 集、其余 5 集 stop_reason=4 排队，符合设置。用户「没有速度和进度」的真因：HLS 流 content_length=UNSET，旧版行详情在 totalBytes<=0 时整段隐藏字节数，行上只剩「下载中」；进度条其实按 percent 在走（日志实测 8 秒 56%→77%，约 15 MB/s）。修复：OfflineDownload 新增 speedBytesPerSec（doRefresh 里取 speedTracker 差分），DownloadRow 下载中恒显「已下载量 [/ 总量] · 速度/s」。装机含诊断日志 ThrottleGate（D 级，暂留）。
- 补充 2（2026-12-30，用户澄清「没有显示进度百分比」）：DownloadRow 文案加百分比——下载中/排队且 percent>=0 时显示「下载中 · 35% · 198 MB · 3.4 MB/s」「排队 · 16%」。gradle 退出码 0；装机真机截图 /tmp/dlpage3.png：第18集「下载中 · 4% · 0 B」、第19集「排队 · 16%」、其余「排队 · 0%」，百分比已上屏。注：force-stop 重启后 bytesDownloaded 从 0 重新计（缓存分片不重复计字节），percent 会随已缓存分片快速回涨，属下载器既有口径。
- 附带发现：用户报告「下载中看不到速度和进度」时，8 条任务实际都处于「已暂停」；暂停任务本就不显示进度/速度（速度只进 MIUI 焦点岛，行上只有「下载中 · X / Y」且需 totalBytes>0）。8 集并发（约 192 路分片连接）疑似已触发按 IP 限速，正是本任务要治的场景。

### T-0033 · 设置页重排：分组规范化

- 提出：2026-12-29
- 环节：设计 / 实现 / 验证
- 负责：设计 + 实现 + 真机截图
- 状态：doing
- 依据：用户原话「你看看配置页，现在配置页太乱了，重新设计一下，规范一下」。
- 范围：ui/Screens.kt SourcesScreen（先真机截图盘点现有卡片顺序与混乱点，再按功能分组重排：统一卡片样式、分组标题、折叠策略）
- 过关条件：gradle 退出码 0；真机逐屏截图核对分组清晰、无布局错乱、所有原有功能可达。
- 改动：ui/Screens.kt SourcesScreen——新增 SettingsSectionHeader 统一分组标题；分三组「订阅源 / 下载 / 解析与海报」；帮助卡默认收起；成功源清单卡改标准行（标题+计数 / 分割线 / 开关行 / 同步消息+手动同步按钮）；删「更多设置」折叠壳，卡片直接按组排；防风控策略卡排下载组首位；小米超级岛调试卡按用户要求隐藏（MiuiFocusDebugCard 调用移除，函数保留）。
- 验证：2026-12-29 `./gradlew assembleDebug` 退出码 0。装机真机逐屏截图：/tmp/new1.png（订阅源组：帮助卡收起、成功源清单分行）、/tmp/new2.png（下载组：防风控第一、快速/标准/保守 chips 标准选中）、/tmp/new3.png（解析与海报组 + 页脚，小米超级岛卡已消失）。
- 未验证：帮助卡点击展开（代码未改、仅默认值 true→false；测试时手机被用户切去其他 App 未补点）。

### T-0034 · AI 设置：自定义接口地址 + 连接测试（支持 qwen 等 OpenAI 兼容端点）

- 提出：2026-12-30
- 环节：实现 / 验证
- 负责：实现 + 真机
- 状态：doing
- 依据：用户原话「现在模型api我们只测了DeepSeek，我现在测试qwen3.8，但是设置界面上没有测试api的功能」。
- 范围：AiSettingsStore（新增 baseUrl，默认 deepseek 端点）、AppContainer（transport 注入端点）、ViewModels（AiSettingsUi 加 baseUrl + testAiConnection）、ui/Screens.kt AiSettingsCard（接口地址行 + 测试按钮 + 结果文案）、新增 LlmConnectionTest（最小 POST，不带 response_format，返回可读结果）。
- 过关条件：gradle 退出码 0；真机填 qwen 端点点测试出结果。
- 验证（部分）：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（767 条单测全绿，新增 AiEndpointTest 9 条：地址规范化 4 条 + 测试结果解读 5 条）。装机真机截图 /tmp/ai5.png：AI 卡出现「接口地址」行（api.deepseek.com/chat/completions）、「测试连接」按钮、副标题改为「OpenAI 兼容接口（DeepSeek / qwen 等）」。
- 真机发现并修掉的布局缺陷：SettingValueRow 的 label 用 weight(1f)、长值不压缩，导致「接口地址」被挤成一字一行。改为 label 不压缩 + 值 weight(1f) 右对齐 ellipsis；`assembleDebug` 退出码 0，重新装机（Streamed Install Success）。
- 未验证：真机用 qwen 端点 + 用户 Key 点「测试连接」出结果——需要用户提供 qwen 的 API Key，尚未拿到。DeepSeek 端点的测试按钮也未点过。

### T-0035 · 设置页整体重设计（分组/卡片/行/操作层级统一）

- 提出：2026-12-30
- 环节：设计（ui-ux-pro-max）/ 实现 / 验证
- 负责：设计 + 实现 + 真机逐屏截图
- 状态：doing
- 依据：用户原话「整体上设置的布局太丑了，你还是重新设计一下，所有的新增、修改、删除、验证，包括分区分块都用ui skill重新设计」。
- 设计口径（来自 ui-ux-pro-max 的 native app 规范；--design-system 给的是 web landing 页方案，与本 App 既有 Material3 紫色主题不符，已弃用，只取 app 侧规则）：
  - 4/8dp 节奏：组间 24dp、组内卡片 8dp、卡内行 10dp；卡 padding 14dp 统一。
  - 触控目标 ≥48dp；图标尺寸 token 化（卡头容器 38dp + 图标 20dp，行内图标 20dp），不再 34/38/46 混用。
  - 状态不只靠颜色：健康状态加图标（通过/失败/停用），颜色只做加强。
  - 操作层级统一：主操作用实心胶囊、次操作用描边胶囊、危险操作用 error 色图标钮 + 确认。
  - 表单错误就近显示在字段下方。
- 范围：ui/Screens.kt 设置页——新增 SettingsGroup / SettingsCard / SettingsCardHeader / SettingsSwitchRow / SettingsActionRow 统一构件；重写「订阅源 / 我的订阅源 / 下载 / 解析与海报」四组的卡片与行；SourceRow 状态与操作重排；HowToAddCard、成功源清单卡、防风控卡、海报源卡、AI 卡全部改用统一构件。
- 过关条件：gradle 退出码 0；真机逐屏截图核对四组清晰、无换行错乱、所有新增/编辑/删除/验证动作可达且有反馈。
- 改动：ui/Screens.kt——删除 SettingsSectionHeader，新增 SettingsGroup（3dp 紫色竖条 + 14sp SemiBold + 右侧计数/动作）、SettingsCard（surface + cardShape + tonalElevation 2dp + padding 14dp）、SettingsCardHeader（38dp 圆容器 + 20dp 图标）、SettingsSwitchRow（整行可点）、SettingsActionRow（TextButton，destructive 走 error 色）、SettingsDivider、MiniAction（替代 MiniPill）；SourceRow 改两行制（上行复选框+图标+站名/域名+开关，分割线下状态图标+状态文字+重新探测）；SourcesScreen 新增 onEnterManage / onSaveAi(4 参) / onTestAi；MainActivity 与预览调用点同步补参。
- 真机发现的回归并修掉：AI 卡不再是 LazyColumn 最后一项后，点「接口地址」编辑时旧代码 `animateScrollToItem(totalItemsCount - 1)` 把输入框滚出屏幕。改为字段自身 `bringIntoView()` + 按钮 `buttonsReveal.bringIntoView()`。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（767 条单测全绿，无新增失败）。`adb install -r` Success。真机逐屏截图：/tmp/s1.png（订阅源组：全宽添加胶囊、帮助卡、成功源清单）、/tmp/s3.png（下载组：防风控单独卡 + 三开关合一卡）、/tmp/s5.png（解析与海报：AI 卡在前、海报源卡在后）、/tmp/s11.png（我的订阅源组头带「管理」）、/tmp/s12.png（管理模式：复选框、已选 0 个、全选、完成、删除选中禁用态）、/tmp/s9.png（AI 接口地址编辑态：输入框、其余行、取消/保存均在键盘上方）。
- 未验证：效果图三版（/tmp/settings-mockups/shot-v1-top.png、shot-v2-top.png、shot-v3.png）尚未得到用户确认；用户确认前不再改设置页代码。当前实现对应 v1 口径。

### T-0036 · 新增订阅源批次（远端清单 version 2，共 13 条）

- 提出：2026-12-30
- 环节：实现（数据）/ 验证
- 负责：子 agent 搜集 + 本机脚本复核
- 状态：doing
- 依据：用户原话「你再派出几个子agent，再更新一批新的订阅源，我需要测试」「那你就继续找其他的源」。
- 范围：app/src/main/assets/source_catalog.json（version 1→2，updatedAt 2026-12-30，5 条→13 条）。
- 可放性判定口径（本轮新建，写在 /tmp/srccheck/verify_stream.py 与 verify_maccms.py，退出码 0 才算可用）：m3u8 清单可取 → 下钻嵌套清单 → 分片首字节必须 0x47（真 TS），或清单声明 `#EXT-X-KEY:METHOD=AES-128` 且密钥能取到 16/32 字节（ExoPlayer 原生支持）。HTTP 200 不等于能放。搜索侧另加「双片名对比」，排除忽略 wd 参数的站点。
- 新增 8 条（每条 verification 字段都记了搜索命中/剧集解析/清单/分片四步实测值）：电影天堂资源 caiji.dyttzyapi.com、量子资源 cj.lziapi.com、非凡资源 cj.ffzyapi.com、金鹰资源 jyzyapi.com、红牛资源 www.hongniuzy2.com（以上 MAC_CMS_API）、影夕影视 yingxivod.com（CUSTOM）、好片严选 haopianwang.com（MACCMS，分片 548960B 首字节 0x47）、APP影院 www.appmovie.art（MACCMS，嵌套清单 551 分片，分片 243460B 首字节 0x47）。
- 淘汰记录（避免以后重复捡）：apibdzy（首字节 0xff 私有密文）、hhzyapi / huyaapi / jszyapi / guangsuapi / subocaiji / jisuzyv 系 CDN（两出口均 444）、bfzyapi（404）、m3u8.apiyhzy（403）、ikunzyapi / 360zy / mdzyapi / dadiapi / ukuapi / zuidapi / moduapi（所有播放源放不出来）、suoniapi / sdzyapi / tyyszy（不支持搜索）、zuidazy.me / api.wujinapi.com（忽略 wd）。
- 取证纠错：先前我判红牛/金鹰「分片是密文放不出来」是错的——grep 到了旧文件。实际清单带 `#EXT-X-KEY:METHOD=AES-128,URI="enc.key"`，密钥 HTTP 200 / 16 字节，属标准加密 HLS，可放。
- 验证：2026-12-30 本机 `python3 /tmp/srccheck/verify_stream.py` / `verify_maccms.py` 逐源退出码 0；`./gradlew assembleDebug` 退出码 0；`adb install -r` Success。
- 未验证：真机设置页里 13 条源的显示与「成功源清单」计数（装机后未截图）；App 内实际搜索与播放未点验。远端 https://raw.githubusercontent.com/afeicn/aiplayer/main/... 仍是 version 1 / 5 条，推送需用户批准。

### T-0037 · 设置页改二级结构（v3：主页三张摘要卡 + 三个子页）

- 提出：2026-12-30
- 环节：设计（已定稿 v3 效果图）/ 实现 / 验证
- 负责：实现 + 真机逐屏截图
- 状态：doing
- 依据：用户在三版效果图里选定「v3」。
- 范围：ui/Screens.kt SourcesScreen——主页只留三张摘要卡（订阅源 / 下载 / 解析与海报，副标题显示当前取值），点卡片进对应子页；子页承载原来的四组内容；系统返回键与返回箭头先回设置主页。摘要副标题口径：订阅源「共 N 个站点 · M 个长期不可用」（不可用数走 error 色）、下载「档位 · 播放缓存 X MB」、解析与海报「模型 · 海报源 域名」。
- 过关条件：gradle 退出码 0；真机截图核对主页一屏三卡、三个子页各自完整、返回键回主页不退出设置。

#### T-0036 补充 · 第二批 4 条（换出口 agent 回报后我本机复测）

- 新增 4 条（累计 17 条）：猫逗影视 madouse.la、风华资源 fhapi9.com、精品影视 www.jingpinx.com、蓝豆资源 apilsbzy1.com（均 MACCMS / maccms）。apiyutu.com 与 apilsbzy1.com 返回同一个 detail id（同后端），不重复入册。
- 我自己的判定脚本有两处 bug，修掉后多放行 3 条（不是站点变好，是尺子错了）：
  1. `#EXT-X-KEY:METHOD=NONE` 被当成「有 KEY 但没 URI」直接 FAIL → 现在只认 METHOD=AES-128/256，NONE 走明文分支（分片必须 0x47）。
  2. `resolve()` 里 `scheme, _, rest = base_url.split('//', 1)` 对任何 `https://` 地址解包失败（只有 2 段）→ 嵌套清单是根相对路径时直接 ValueError。改成按段数判断。
- 复核口径：每条都跑 `--seg-index 0/2/5`（或 0/3/7），分片大小随分片变化才认（防占位分片）；搜索侧跑「双片名对比」四条全部 wd 生效。fhapi9 换「庆余年」之前 FAIL 是上面第 1 条 bug 造成的，现已 PASS。
- 三个 http:// 站点能入册的前提：`AndroidManifest.xml:32` 有 `android:usesCleartextTraffic="true"`。
- 验证：2026-12-30 `python3 -I /tmp/srccheck/verify_stream.py` 逐条退出码 0；`./gradlew assembleDebug` 退出码 0；`adb install -r` Success。
- 未验证：这 17 条在 App 内的实际搜索与播放；远端清单仍是 version 1 / 5 条（未推送，等用户批准）。

### T-0038 · 发现页顶栏缺「下载管理」入口

- 提出：2026-12-30
- 环节：实现 / 验证
- 负责：实现 + 真机
- 状态：doing
- 依据：用户原话「在发现页面，搜索到了内容，点击下载了之后，右上角是没有下载按钮的，没法直接进入下载界面」。
- 定位：ui/Screens.kt:249 `ScreenHeader("发现", onSources = onSources)`——只传了设置入口，没传 onDownloads 与 downloadCount；首页（Screens.kt:96）两个都传了。所以在发现页提交下载后，顶栏既看不到进行中的数量，也没有跳转入口。
- 范围：DiscoverScreen 新增 onDownloads / downloadCount 参数并接进 ScreenHeader；MainActivity 的 Page.DISCOVER 调用点补 onDownloads = { page = Page.DOWNLOADS } 与 downloadCount = inFlight。
- 过关条件：gradle 退出码 0；真机在发现页搜一片、点来源圆点提交下载，顶栏出现带角标的下载钮，点它进下载管理页。
- 改动：ui/Screens.kt DiscoverScreen 新增 `onDownloads: (() -> Unit)? = null` 与 `downloadCount: Int = 0`，接进 `ScreenHeader("发现", onDownloads = …, downloadCount = …)`；MainActivity 的 Page.DISCOVER 调用点补 `onDownloads = { page = Page.DOWNLOADS }` 与 `downloadCount = inFlight`；ScreenPreviews.kt 3 处、PreviewGalleryActivity.kt 4 处预览调用点补参数。
- 踩坑：第一次补预览参数用了无差别替换 `onSources = {}`，误伤 HomeScreen 调用点（那里已经有 downloadCount），编译报「Argument already passed for this parameter」。改成先撤销再从 `DiscoverScreen(` 起向后找第一个 `onSources = {}` 才补上。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0。`adb install -r` Success。真机：/tmp/t0038-1-discover.png 发现页右上角出现下载管理图标；点它 /tmp/t0038-3-downloads.png 进入「下载管理」（下载中 0 / 已完成 24 / 失败 0）。
- 未验证：提交下载后角标数字的增长路径没走通——设备上 5 个源全部「网络异常（连续失败 10~15 次）暂时跳过」，搜「庆余年」返回 0 条（/tmp/t0038-2-results.png），没有结果卡可点来源圆点。要补这条得先让设备拿到新源（远端清单仍是 5 条，未推送）。

### T-0039 · 清单解析放开 http，并给清单地址加时间戳绕开 CDN 缓存

- 提出：2026-12-30
- 环节：实现 / 验证
- 负责：实现 + 真机
- 状态：doing
- 依据：界面显示「14 个已核验来源」而清单有 17 条；用户随后反馈「远端清单，还是同步了5个」。
- 两个独立原因：
  1. `SourceCatalogSync.kt` 解析只收 `https://` 开头的 base，三条 http 站点被整条丢掉（17→14）。
  2. 推送后手机同步仍拿到 5 条：`raw.githubusercontent.com` 的 edge 缓存 `max-age=300`，手机走移动网络出口命中旧副本；同一时刻本机 curl 已是 17 条（`cache-control: max-age=300`、`x-cache: HIT`）。
- 改动：解析里 base 改为 http/https 都收；`parse` 挪进 companion 标 internal（单测不用造 Context）；新增 `catalogUrl(timestamp)` 给清单地址加 `?ts=` 时间戳绕开 edge 缓存。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0；新增 `SourceCatalogSyncTest` 5 条（http/https 都收、非 http 丢掉、partial 丢掉、末尾斜杠去掉、URL 带时间戳）。真机：放开协议后 /tmp/t0039-1-catalog17.png 显示「17 个已核验来源」（此前 14）；加时间戳后点同步 /tmp/t0040-1-sync.png 显示「远端清单已同步 17 个成功源：新增 12，更新 0」，「我的订阅源 共 18 个站点」；搜「庆余年」/tmp/t0040-3-search2.png 出片，来源显示「影夕影视」「蓝豆资源」（都是新入册的源）。
- 未验证：新源的实际下载与播放（只确认搜索出片、详情页能拉到集数）；发现页提交下载后的角标数字（当时没有下载中任务，角标本就不显示）。

### T-0040 · 竖屏剧全屏不转横屏

- 提出：2026-12-30
- 环节：规格 / 实现 / 验证
- 负责：实现 + 真机
- 状态：todo
- 依据：用户原话「播放界面最大化，如果是竖屏的剧，不应该旋转」。
- 现状：PlayerDisplayRules 把「全屏」等同于「横屏」——手动全屏请求 SENSOR_LANDSCAPE，系统转到横屏也自动进全屏。竖屏剧点最大化会被转成横屏，画面变成中间一条加两侧黑边。
- 方案：全屏按片源画幅分流。`isPortraitVideo(w,h)`（h>w）为真时：手动全屏只铺满竖屏（PlayerStage 已经是 fillMaxSize，不用改布局），方向请求锁 PORTRAIT；播放页期间竖屏剧锁竖屏，物理转手机不再触发横屏全屏。横屏剧行为不变。videoWidth/videoHeight 已在 playback 状态里（ViewModels.kt:1431）。
- 过关条件：gradle 退出码 0（PlayerDisplayRulesTest 补竖屏/横屏两条以上）；真机用竖屏短剧点最大化不旋转、画面铺满，横屏剧仍进横屏全屏。

### T-0041 · 首页「最近浏览」加清除入口

- 提出：2026-12-30
- 环节：实现 / 验证
- 负责：实现 + 真机
- 状态：doing
- 依据：用户原话「最近浏览要有清理功能，就在最近浏览四个字最右侧，增加一个x号，稍微弱一些，点击之后确认是否要清除最近浏览记录」。
- 范围：PlaybackProgressStore.clearRecentPlays()（只清 `recent` 键，不动集号进度与播放断点）；HomeViewModel.clearRecent()；HomeSectionHeader 加 trailing 插槽，HomeScreen 在「最近浏览」标题右侧挂一个弱化 x（onSurfaceVariant + 32dp），仅在有记录时出现；MainActivity 用 SoftDialog 二次确认，文案进 DestructiveCopy；BackHandler 纳入该确认态。
- 过关条件：gradle 退出码 0（DestructiveActionsTest 补文案一条）；真机点 x → 确认 → 最近浏览清空、已下载与续播进度不受影响。
- 改动：AppContainer.kt 新增 `PlaybackProgressStore.clearRecentPlays()`（只 `remove("recent")`，不碰 `ep:*` 集号进度、`pos:*` 断点、`last_series`）；ViewModels.kt HomeViewModel 新增 `clearRecent()`（清完 publish 立刻刷新）；DestructiveActions.kt DestructiveCopy 加 `clearRecentTitle/clearRecentBody/clearedRecentToast`；Screens.kt HomeSectionHeader 加 trailing 插槽 + 新增 SectionClearButton（Close 图标、onSurfaceVariant 压 25% 透明度、18dp 图标 / 34dp 触控区），HomeScreen 加 `onClearRecent`（仅有记录时挂出）；MainActivity 加 pendingRecentClearConfirm + SoftDialog + BackHandler 纳入。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（DestructiveActionsTest 新增文案断言 1 条）。`adb install -r` Success。真机四步：/tmp/t0041-5-home4.png 有记录时标题右侧出现弱化 x → /tmp/t0041-6-dialog.png 点 x 弹「清除最近浏览记录？」正文带条数与「已下载的视频和每集的续播进度不受影响」，取消/清除两颗 → /tmp/t0041-7-cleared.png 点清除后「最近浏览」回到空态、snackbar「已清除 1 条最近浏览记录」，同屏「已下载 1 部 · 12.3 GB」「低智商 下载到第 24 集」不受影响 → 空态下 x 不再出现（/tmp/t0041-3-home2.png）。
- 未验证：清除后重新点进详情页能否再记一条（顺带在 /tmp/t0041-5 那条就是新记的，算间接过）；系统返回键关掉确认弹窗未单独点验（已纳入 BackHandler 条件）。

### T-0042 · 热门搜索换成当期榜单片名

- 提出：2026-12-30
- 环节：调研 / 实现 / 验证
- 负责：调研 agent + 本机逐源验证 + 实现
- 状态：done（2026-12-30）
- 依据：用户原话「热门搜索里，你看看有没有一些官方榜单，我们就从榜单选一些近期热门」。
- 调研（agent，产物在 orca chat-scratch 的 rankings/ 目录，未入库）：抓到猫眼全网热度榜（12-30 实时）、骨朵热度指数日榜（12-28）、腾讯视频热搜榜、爱奇艺风云榜、优酷/芒果首页角标；云合与微博只有新浪/官微转述的二手数据（已标注），豆瓣热搜榜本体抓不到、用 tophub 镜像的「实时热门电视」替代。
- 本机复核：`python3 -I /tmp/srccheck/hot_check.py` 拿清单里 17 个源逐条搜候选片名。第一版计数口径错了（搜索页会把关键词回显在输入框、还常驻「猜你喜欢」链接，整页含片名就算命中），改成只认「详情链接的锚文本带片名」后，12 个候选全部 6/17 个源命中。
- 选定 6 条（跨榜 5 个及以上 + 近 30 天开播 + 源上搜得到）：美顺与长生、紫色大丽花、心诉、新聊斋、云初令、明日乐园。替补：此刻的生活（同为 5 榜）、完美世界（腾讯动漫榜#1，想留动漫时用）。
- 过关条件：gradle 退出码 0；真机发现页「热门搜索」显示新 6 条且点击能出结果。
- 验证：2026-12-30 gradle 退出码 0；装机后 /tmp/t0042-2-hot.png 显示新 6 条；点击第 1 条补验在 Pad 上 /tmp/t0042-5-hotclick2.png（搜索框填入「美顺与长生」、跑出「1 部作品」，来源 独播库 / 酷播，并列出被跳过的源）。手机上当时只留了 /tmp/t0042-3-click.png（搜索历史里新增「美顺与长生」，说明点击确实发起搜索），结果页没单独截图。
- 未验证：其余 5 条片名的点击结果。

### T-0043 · 推荐流与热搜脱钩，缓存随种子池失效

- 提出：2026-12-30
- 环节：实现 / 验证
- 负责：实现 + 真机
- 状态：done（2026-12-30）
- 依据：用户原话「为你推荐是不是也要修改一下」。
- 诊断：① `loadRecommendations()` 的种子直接取 `HotSearchCatalog.prefetch()`，与「热门搜索」同一批 6 条词，推荐层等于把热搜再渲染一遍；② 换榜后 12 小时缓存不失效，真机 /tmp/t0042-3-click.png 里热搜已是新 6 条、「为你推荐」仍是旧关键词的凡人修仙传 / 庆余年。
- 方案：新增 `RecommendationSeeds` 独立种子池（当期榜单第 7 名往后 + 动漫，与热搜 6 条不重叠），`loadRecommendations()` 改用它；`RecommendationStore` 落盘时记种子池指纹，读盘与空结果冷却都按指纹判定，换池子立刻作废旧缓存，不用等 TTL。
- 种子池口径：与 T-0042 一致，先过榜单交叉，再过订阅源。12 条候选用 `python3 -I /tmp/srccheck/hot_check.py` 逐源跑过，全部 ≥6/17 个源命中（此刻的生活/隐瞒之事/广州风云/士兵荣耀/两京十五日/古乐风华录/大王别慌张2/风生水起/小城良方/兰香如故/完美世界/仙逆）。
- 过关条件：gradle 退出码 0（DiscoverRecommendationsTest 补「种子池与热搜不重叠」「指纹失配即作废」）；真机发现页「为你推荐」不再出现热搜 6 条的片名，且换池子后当次就刷新（不等 12 小时）。
- 改动：`DiscoverRecommendations.kt` 新增 `RecommendationSeeds`（12 条种子池 + `PICK_COUNT=3` + `fingerprint()`），`HotSearchCatalog` 删掉 `prefetch/PREFETCH_COUNT`；`RecommendationRules` 加 `cacheMatchesSeeds(savedStamp, seedStamp)`、`MAX_PER_SEED=3`，`merge()` 改成「排序 → 按 `MediaTitle.progressCore` 去 `[全集]` 这类括号注解重 → 按种子配额筛」；`RecommendationStore.kt` 新增 `seed_stamp` 键，`cached/save/markEmptyAttempt/inEmptyCooldown` 都带种子指纹（老版本没记指纹一律作废）；`ViewModels.kt` 的 `loadRecommendations()` 改用种子池并把指纹传进缓存。顺带修 `OnlineVideo.kt`：`vod_year/vod_area/vod_remarks` 也过一次 `MediaTitle.clean`（源站把 `&nbsp;` 写进 vod_area，卡片上原样显示「2026 · &nbsp;」），JSON 与 HTML 两条解析路径都补。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 三次退出码 0；`DiscoverRecommendationsTest` 13 → 18 tests / 0 failures，`MacCmsParserTest` 12 tests / 0 failures。真机（手机不在 adb 列表，改用公司 Pad 172.16.0.216:40859）：换池子后旧缓存当次作废（/tmp/t0043-3-discover-loading.png「正在挑选…」→ /tmp/t0043-4-reco.png 出大王别慌张2 / 仙逆剧场版，热搜 6 条零重叠，凡人修仙传 / 庆余年 消失）；单种子配额（/tmp/t0043-9-final1.png + /tmp/t0043-10-final2.png 完美世界系正好 3 张）；`run-as cat shared_prefs/discover_recommendations.xml` 里 `seed_stamp` 已落盘、7 张卡片；再进发现页直接读缓存不再「正在挑选…」。详见 verification-ledger 2026-12-30 条目。
- 未验证：括号注解去重只有单测覆盖（这一轮真机没召回同名 `[全集]` 对）；`&nbsp;` 修复在真机上没有复现样本；手机（非 Pad）上的推荐流；同名不同作品被合并的既有问题（「完美世界」卡片显示 2018 · 日本，是把同名日本电影和国漫按精确同名合成了一张卡）——属 `VodAggregator` 的既有口径，未动，需要时单开一条。

### T-0044 · 推荐流里的脏标题卡（分类标签 / 评分前缀）

- 提出：2026-12-30
- 环节：规格 / 实现 / 验证
- 状态：todo
- 依据：T-0043 手机侧落盘核对发现 8 张卡里两张是脏数据：「动漫」（4 个源都把它当片名返回）、「1 6.8 一闪一闪亮星星」（评分前缀没剥）。
- 待决：① 片名是纯类型/分类标签（动漫、综艺、纪录片、电影…）时直接丢卡——`MediaTitle` 里已有 `GENRE_TAG`，需要暴露成判定函数；② 展示名要不要剥评分前缀（`MediaTitle.progressSeriesKey` 会剥，但那是续播比对键，直接拿来改展示名会牵动搜索页标题，得先定口径）。
- 过关条件：单测覆盖两条；真机推荐流里不再出现「动漫」这类卡。

### T-0045 · 海报源改成云端清单，设置页只留开关

- 提出：2026-12-30
- 环节：规格 / 实现 / 验证
- 状态：doing
- 依据：用户原话「不要让大家手工添加海报源了，直接也改成云端同步吧」「直接打开关闭就行，直接从咱们云端地址，不让大家有感知」。
- 范围：`source_catalog.json` 加 `posterSources` 段（与订阅源同一个文件、同一次同步、同样带 ?ts= 绕缓存）；`SourceCatalogSyncManager` 解析并写入 `PosterSourceStore`；`PosterSourceStore` 去掉 add/remove/setSourceEnabled，改成 `replaceCatalogSources()` 覆盖式写入，只保留总开关；设置页海报卡删掉地址列表与输入框，只留开关与一行说明；`parseSummary` 里海报段改成「已开启/已关闭」。
- 海报源取证：`python3 -I /tmp/srccheck/verify_poster.py` 拿 17 个订阅源逐个试 `api.php/provide/vod/?ac=detail&wd=剧名`，6 个返回带 `vod_pic` 的 JSON（dyttzy / lzi / ffzy / jyzy / hongniu / jingpinx）；`verify_poster2.py` 换第二个剧名复跑 5/6 有结果（jingpinx 没有这部剧，正常），并逐个 `curl` 海报直链确认 200 + image/webp|jpeg。
- 过关条件：gradle 退出码 0（`SourceCatalogSyncTest` 补 parsePosterEntries 三条；`PosterMetadataLookupTest` 改成覆盖式写入的断言）；真机设置页海报卡只有开关、没有输入框和列表；点同步后海报源清单来自云端；搜索页海报仍能补上。
- 未验证：无（做完补）。

### T-0046 · 结果内容筛选（敏感词拦截不适宜内容）

- 提出：2026-12-30
- 环节：规格 / 实现 / 验证
- 状态：done（2026-12-30，真机证据见验证条目）
- 依据：用户原话「你看有些源里有不健康的内容，这个你能否加一层内容筛选。通过一些敏感词进行拦截」。
- 触发样本：真机推荐流里出现「东南亚 / 中文剧情 / 中文字幕 / 为国争光 / 主播网红」这类分类标签卡（来源标 精品影视），点进去是空详情页。
- 口径（已定）：① 三层判定——站点分类名（`type_name` + 线路名 + remarks）命中成人分类词即拦；片名命中明确成人词拦；整条标题等于导航标签（「东南亚」「中文字幕」）拦。② 词表先内置在 `ContentFilter`，暂不做云端覆盖。③ 拦掉的条目不进卡片，搜索页给一句「已过滤 N 条不适宜内容」。
- 误伤边界（取证决定）：「伦理」「少妇」「成人」「主播」只进分类词表、不进片名词表——「愤怒的伦理学」（恐怖片）、「少妇恋情」「不良少妇」「成人礼」「主播女孩重度依赖」都是正片；「性爱」「脱衣」也从片名词表里去掉（「性爱自修室」是正剧）；「日本片」「网红」不进分类词表（正常分类名，会误杀整类）。导航标签只按整串相等判，「古灵精怪东南亚」「非常私人东南亚」不受影响。
- 源级红线（用户追加要求「拦截的时候也看下是哪个源…触碰红线就把源下线」）：`SourceContentPolicy` 纯函数定阈值——累计样本 ≥6 且（拦截占比 ≥0.5 或绝对数 ≥10）即下线；`SourceContentStore`（prefs `source_content_v1`）按源累计 returned/blocked 并记下线原因；`SourceContentGuard.review(hits)` 超线就 `sourceStore.setEnabled(id, false)`。用户手动重新启用时清掉计数与标记（`setEnabled` 里 `clear(id)`），否则旧账会让他刚开又被关。
- 改动：新增 `ContentFilter.kt`（词表 + `reason(item)` + `SourceContentPolicy` + `SourceContentStore` + `SourceContentGuard`）；`VodItem` 新增 `typeName`，`parseVodItem` 读 `type_name`/`type_name1`，`RecommendationCodec` 编解码带上；`VodAggregator.aggregate` 先 `filterNot { ContentFilter.blocked }`（搜索、推荐、最近浏览重搜都走这一层）；`AppContainer` 挂 `sourceContentStore/sourceContentGuard`；`ViewModels.kt` 三处搜索链路（主动搜索、推荐流预取、`searchRecentVod`）都调 `review()`，搜索页 note 追加「已过滤 N 条不适宜内容」「X 触碰内容红线，已自动下线」；推荐流读缓存后再过一遍筛选（旧版本存的缓存不能绕过）；`SourceRowUi.healthText` 增加「已停用 · 内容不适宜」。
- 过关条件：gradle 退出码 0（`ContentFilterTest` 覆盖命中与误伤两类样本、`SourceContentPolicyTest` 覆盖阈值边界）；真机搜索与推荐流里不再出现样本里的条目，正常片名不被误杀，成人源在「我的订阅源」显示「已停用 · 内容不适宜」。
- 词表评测（用户追问「有没有开源敏感词项目直接用」后实测，脚本与词表在 `/tmp/swcheck/`）：从清单 7 个源 × 5 个关键词抓 471 条真实返回，按站点 `type_name` 分 262 条成人分类 / 162 条正常分类。`fwwdn/sensitive-stop-words` 色情类（304 词）与 `SpaceGather/worldwide-sensitive-word-collection` zh-CN/pornography（290 词）单独用召回都只有 51%，漏的是同一类——片名不露骨（「东南亚嫩妹」「十三号天使EP8东南亚越妹情」），露骨信息在分类名里，而第三方审核词库没有「站点分类名」这一维。并进自建片名词表：召回 98%→99%，代价是新增误杀《美少妇韩燕的出轨自白》[AI短剧]（词表含「美少妇」）。结论：不引第三方词库，自建词表补 4 个分类名（有码/网曝/黑料/国产sm）后召回 100%、正常分类误杀 0（脚本报的 2 条是源把成人片标在「3D动漫/精品推荐」下，不是误杀）。`houbb/sensitive-word`（6 万词 DFA）位置不对：适合拦用户输入，不适合拦结果。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 多次退出码 0（`ContentFilterTest` 10 tests、`SourceContentPolicyTest` 4 tests）。装机手机 25019PNF3C + Pad 24018RPACC。真机（手机）：搜「东南亚」→ /tmp/t0049-5-phone-final.png「33 部作品 · 已过滤 7 条不适宜内容」，留下的全是正片（《非常私人东南亚》韩国综艺、《东南亚强人沉浮录》纪录片、《筷意东南亚》）；搜「新聊斋」→ /tmp/t0049-1-results-collapsed.png「已过滤 1 条不适宜内容」。源级红线：`run-as cat shared_prefs/source_content_v1.xml` 里 `catalog-jingpinx` returned 6 / blocked 4（67% ≥ 50%、样本 6 ≥ 6）→ `offline:true, offlineReason:"内容不适宜，已自动下线"`；订阅源列表 /tmp/t0049-7-offline-row.png 精品影视开关关闭、状态显示「已停用 · 内容不适宜」（同屏对照：手动关的「追影 TV」只显示「已停用」）。
- 遗留（词表覆盖，不是策略问题）：`catalog-fhapi9` 返回 35 条只拦 6 条（17%，未触红线）——madouse.la / fhapi9.com 这类整库成人站，片名与分类名还有词表没收的写法；`catalog-jyzy`、`catalog-hongniu` 各 6/2（33%）符合预期（只在伦理片分类混成人片）。补词走 T-0048 的云端 `contentFilter` 段，不用发版。

### T-0047 · 搜索失败/跳过源的提示默认折叠

- 提出：2026-12-30
- 环节：实现 / 验证
- 状态：done（2026-12-30）
- 依据：用户原话「搜索结果下面会有很多搜索失败的提示……可以隐藏折叠，点击上面结果可能不全 那里再展开」。
- 诊断：结果页顶部连着排两坨文字——`Screens.kt` 的「N 个源本次搜索失败，结果可能不全」一行，加 `searchNote` 里把降级说明与 `skippedSourcesNote()` 用「；」拼成的整段（每个被跳过的源各一句：站方封锁 / 需要验证 / 连续失败 N 次）。17 个源里冷却一半时，这一坨能把结果卡顶出首屏。
- 方案：`SearchUiState` 新增 `skippedSources: List<String>`（明细不再拼成长句），`skippedSourcesNote()` 改名 `skippedSourcesNotes()` 返回列表；失败计数与跳过明细合成一个可点击的 surfaceVariant 圆角块，默认一行「N 个源本次搜索失败 · M 个源被跳过，结果可能不全」+「展开」，点开逐条列明细（没有逐条原因时写「失败源没有逐条原因（超时或无响应）」）；降级说明、内容过滤与自动下线仍常显。展开状态放在 `DiscoverScreen` 层而不是列表项里，滚动来回不丢。
- 过关条件：gradle 退出码 0；真机结果页默认只有一行提示，点击展开能看到逐条原因。
- 顺带（用户说「搜索结果那里不好看」后一并改）：结果卡补 1dp `outlineVariant` 描边（原来只靠白底对浅紫页面，边界发虚）；文字列改 `spacedBy(4.dp, CenterVertically)`，内容少的卡不再上半空着；只有标题+圆点的卡（Pad 上明显）海报最小高度 120dp→96dp；「N 部作品」改成 primaryContainer 小胶囊，跟卡片上的「N 个源」同一语言。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0；装机手机 + Pad。真机收起态 /tmp/t0049-1-results-collapsed.png（一行「1 个源失败 · 11 个源被跳过，结果可能不全」+ 右侧「展开 ⌄」，白卡细描边）；展开态 /tmp/t0049-2-results-expanded.png（分隔线下逐条 10 条原因，右上「收起 ⌃」）；Pad 横屏 /tmp/t0049-3-pad-results.png 与收紧卡片后 /tmp/t0049-4-pad-tight.png。
- 未验证：折叠状态在切页返回后是否保持（状态挂在 `DiscoverScreen` 层，预期切 tab 会重置，未单独点验）。

### T-0048 · 内容筛选词表进云端清单（contentFilter 段）

- 提出：2026-12-30
- 环节：实现 / 验证
- 状态：doing
- 依据：用户「按你的建议修改」——建议原文是把词表塞进 `source_catalog.json` 加 `contentFilter` 段，跟订阅源同一次同步下发。
- 口径：云端下发的是**增删**而不是整表覆盖。整表覆盖时云端漏发一段，本机保护就跟着塌；增删语义下漏发最多是少拦几个词。`Remove` 这一维是给误杀留的远程出口——线上误杀一部正片，改清单就行，不用发版。内置词表打底，清单缺省段时沿用本机上一次结果（缺段多半是清单回滚，不是要撤保护）。
- 改动：`ContentFilter` 三张表改 `defaultXxx` + `@Volatile` 生效快照，新增 `configure(rules)` / `resetToDefaults()` / `effectiveSizes()`；新增 `ContentFilterRules`（六个数组）与 `ContentFilterStore`（prefs `content_filter_v1`）；`SourceCatalogSyncManager` 构造器加 `contentFilterStore`，`syncNow()` 解析 `contentFilter` 段并落盘生效；`parseContentFilter()` 读六个数组；`AppContainer.init` 冷启动先 `configure(store.load())` 再按日程同步；`source_catalog.json` version 3→4，加 `contentFilter` 段（`categoryAdd` 先带上有码/网曝/黑料/国产sm，其余数组留空占位）。
- 过关条件：gradle 退出码 0（`ContentFilterTest` 补云端加词/撤词/不影响误伤样本三条 + `@After` 还原进程级词表；`SourceCatalogSyncTest` 补解析六个数组、缺段返回空规则、assets 那段能解析三条）；真机同步一次后 `content_filter_v1.xml` 落盘、词表规模变化。
- 验证：2026-12-30 `./gradlew testDebugUnitTest assembleDebug` 退出码 0（`ContentFilterTest` 10 tests、`SourceCatalogSyncTest` 13 tests）。APK 已装手机与 Pad。
- 未验证：云端下发这条链路本身——GitHub 上的远端清单还没有 `contentFilter` 段（要 push 才生效，需用户批准），设备侧 `shared_prefs/content_filter_v1.xml` 尚未生成；当前真机上的拦截全部来自内置词表。
