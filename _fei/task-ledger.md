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
