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
