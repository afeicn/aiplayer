package com.afeicn.aiplayer.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.afeicn.aiplayer.AcceleratedSeek
import com.afeicn.aiplayer.CastViewModel
import com.afeicn.aiplayer.MediaEntry
import com.afeicn.aiplayer.MediaKind
import com.afeicn.aiplayer.OrientationToggle
import com.afeicn.aiplayer.PlaybackSpeedRules
import com.afeicn.aiplayer.PlayerDisplayRules
import com.afeicn.aiplayer.PlayerGestureRules
import com.afeicn.aiplayer.VodBlurbParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 播放页：竖屏是默认形态，横屏/手动全屏切到全屏控制层。
 *
 * - 竖屏：顶部标题，中部播放区吃满标题与详情之间的全部空间（播放框不低于 4:3，
 *   宽画幅由 PlayerView 的 FIT 上下留黑边，不裁切不拉伸），下方固定进度、上一/下一集、选集、简介；
 * - 全屏：沿用原来的手势 + 控制层，整屏显示；
 * - PiP：只保留视频画面（详情区不缩进小窗）；
 * - 音频条目：竖屏显示音频卡片，不再转横屏黑屏。
 *
 * 播放器来自 [androidx.media3.session.MediaController]（后台播放服务），
 * 页面销毁不再 stop/release 播放器。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun VideoPlayerScreen(
    entry: MediaEntry,
    player: Player?,
    isFullscreen: Boolean,
    isInPip: Boolean,
    workTitle: String,
    blurb: String,
    hasEpisodePicker: Boolean,
    hasPrev: Boolean,
    hasNext: Boolean,
    onBack: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onEpisodes: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onSaveProgress: () -> Unit
) {
    val context = LocalContext.current
    val motionOn = rememberMotionEnabled()

    if (player == null) {
        ConnectingPlayer()
        return
    }

    var playing by remember { mutableStateOf(player.isPlaying) }
    var position by remember { mutableLongStateOf(player.currentPosition) }
    var duration by remember { mutableLongStateOf(player.duration.coerceAtLeast(0L)) }
    var scrubbing by remember { mutableStateOf(false) }
    var scrubPosition by remember { mutableLongStateOf(0L) }
    // 倍速控件是唯一入口：状态从播放器当前速度回推，重进页面不会错误显示 1.0x。
    var speedIndex by remember(player) {
        mutableIntStateOf(PlaybackSpeedRules.indexOf(player.playbackParameters.speed))
    }
    var speedMenuOpen by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }

    // ==================== 投屏（DLNA） ====================
    val castVm: CastViewModel = viewModel()
    val castState by castVm.state.collectAsStateWithLifecycle()
    var castSheetOpen by remember { mutableStateOf(false) }
    val castActive = castState.activeDevice != null
    // 投屏时按钮图标跟电视端走（本地播放器已经暂停），否则跟本地播放器。
    val displayPlaying = if (castActive) !castState.paused else playing

    // ==================== 手势层状态（行为对齐 104vplayer GesturePlayerView） ====================
    val activity = remember(context) { context.findActivity() }
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    val uiScope = rememberCoroutineScope()
    var speedOverlay by remember { mutableStateOf<Float?>(null) }
    var seekPreview by remember { mutableStateOf<SeekPreview?>(null) }
    var levelOverlay by remember { mutableStateOf<LevelOverlay?>(null) }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    // 长按倍速是临时改速，松手恢复到按下时的倍速。
    var gestureBaseSpeed by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(gestureHint) {
        if (gestureHint != null) { delay(900); gestureHint = null }
    }
    LaunchedEffect(levelOverlay) {
        if (levelOverlay != null) { delay(900); levelOverlay = null }
    }

    fun togglePlay() {
        // 投屏中：播放/暂停发给电视，本地保持暂停。
        if (castActive) {
            castVm.togglePlay()
            return
        }
        // MediaController 的播放状态经 Binder 异步回传，这里先乐观更新按钮图标。
        if (player.isPlaying) {
            player.pause()
            playing = false
        } else {
            player.playWhenReady = true
            player.play()
            playing = true
        }
    }
    /** 本地与电视共用同一个进度：投屏时两边一起跳，停止投屏后位置不跳回。 */
    fun seekTo(target: Long) {
        player.seekTo(target)
        position = target
        if (castActive) castVm.seekTo(target)
    }
    fun seekBy(deltaMs: Long) {
        val total = player.duration.coerceAtLeast(0L)
        val target = (player.currentPosition + deltaMs).coerceIn(0L, if (total > 0) total else Long.MAX_VALUE)
        seekTo(target)
    }
    fun openCastSheet() {
        castSheetOpen = true
        controlsVisible = true
        if (!castState.searched && !castActive && !castState.discovering) castVm.discover()
    }
    fun selectSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        speedIndex = PlaybackSpeedRules.indexOf(speed)
        speedMenuOpen = false
    }
    fun setSpeedMenuOpen(open: Boolean) {
        speedMenuOpen = open
        if (open) controlsVisible = true
    }

    LaunchedEffect(player, entry) {
        while (isActive) {
            if (!scrubbing) position = player.currentPosition
            duration = player.duration.coerceAtLeast(0L)
            playing = player.isPlaying
            delay(500)
        }
    }
    // 倍速可能被手势长按临时改掉；长按浮层在场时不回写控件，松手恢复后再同步。
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (speedOverlay == null) {
                    speedIndex = PlaybackSpeedRules.indexOf(playbackParameters.speed)
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // 开始投屏：本地播放器暂停（电视在播），避免手机外放和电视同时出声。
    LaunchedEffect(castState.activeDevice) {
        if (castState.activeDevice != null && player.isPlaying) player.pause()
    }
    // 投屏中切下一集：本地队列的 entry 变了，把新一集重新投到同一台电视。
    LaunchedEffect(entry.uri, castState.activeDevice) {
        val device = castState.activeDevice ?: return@LaunchedEffect
        if (entry.isNetwork && castState.castingUri != entry.uri.toString()) {
            castVm.cast(device, entry)
        }
    }
    // 离开播放页就结束投屏，别让电视继续播而手机侧没有入口可停。
    DisposableEffect(Unit) {
        onDispose { castVm.stopCasting() }
    }
    LaunchedEffect(displayPlaying, controlsVisible, speedMenuOpen) {
        // 控制层显示 3 秒后自动隐藏（暂停态保持可见；倍速菜单打开时先别收）。
        if (displayPlaying && controlsVisible && !speedMenuOpen) { delay(3000); controlsVisible = false }
    }
    LaunchedEffect(controlsVisible) {
        // 控制层被双击等操作收起时，菜单状态跟着复位，否则下次打开控制层会一直不自动隐藏。
        if (!controlsVisible) speedMenuOpen = false
    }
    LaunchedEffect(isFullscreen) {
        // 竖屏/全屏切换会换一个 SpeedControl 实例，菜单不跨形态保留。
        speedMenuOpen = false
    }
    // 进度保存已经搬进 PlaybackService（周期兜底 + 切集/暂停/停止落盘）。
    // 这里只在离开播放页时补一次「立即存」命令，不直接读写播放器。
    DisposableEffect(Unit) {
        onDispose { onSaveProgress() }
    }

    // 常亮与亮度恢复成对处理：视频播放页在前台就常亮（暂停也常亮，方便看画面找东西），
    // 音频不常亮（听书/听歌一般锁屏后台听）。页面不可见（ON_PAUSE/ON_STOP）立即清除 flag。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, activity, player, entry.kind, castActive) {
        val window = activity?.window
        fun syncKeepScreenOn() {
            // 投屏中本地播放器是暂停的，但仍处在播放会话里，屏幕保持常亮方便随时操作。
            val keep = entry.kind == MediaKind.VIDEO &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                (castActive || (
                    player.playbackState != Player.STATE_IDLE &&
                        player.playbackState != Player.STATE_ENDED
                    ))
            if (keep) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> syncKeepScreenOn()
                else -> Unit
            }
        }
        val playerListener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) = syncKeepScreenOn()
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        player.addListener(playerListener)
        syncKeepScreenOn()
        onDispose {
            player.removeListener(playerListener)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // 手势调过的亮度只作用于播放窗口，退出播放页恢复系统亮度。
            restoreSystemBrightness(activity)
        }
    }

    val shownPosition = if (scrubbing) scrubPosition else position
    val sliderValue = if (duration > 0) shownPosition.toFloat() / duration else 0f
    val isVideo = entry.kind == MediaKind.VIDEO

    /** 视频画面 / 音频卡片。 */
    @Composable
    fun ContentCanvas(modifier: Modifier) {
        if (isVideo) {
            AndroidView(
                factory = { viewContext ->
                    PlayerView(viewContext).apply {
                        useController = false
                        // 画幅不匹配时留黑边，不拉伸、不裁切（字幕通常烧在画面下方）。
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        // 视频画面以外的区域必须是不透明黑色：默认透明会把页面浅色背景透出来，
                        // 4:3 / 超宽片源看起来就是「左右两条白边」。
                        setBackgroundColor(android.graphics.Color.BLACK)
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setPlayer(player)
                    }
                },
                update = { it.setPlayer(player) },
                onRelease = { view -> view.setPlayer(null as Player?) },
                modifier = modifier
            )
        } else {
            AudioCanvas(
                modifier = modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { controlsVisible = !controlsVisible }
            )
        }
    }

    /** 手势 + 控制层 + 浮层，竖屏/全屏共用；compact 影响间距，且竖屏不画浮层里的进度条与底部操作行。 */
    @Composable
    fun PlayerStage(modifier: Modifier, compact: Boolean) {
        // 播放区底色固定黑色：视频画面之外无论留哪边，都不会露出页面的浅色背景。
        Box(modifier.background(Color.Black)) {
            ContentCanvas(Modifier.fillMaxSize())
            if (isVideo) {
                // 手势层：盖在画面上、垫在控件下面——落在按钮/滑块上的点击先被控件自己吃掉。
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        val slop = viewConfiguration.touchSlop
                        val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
                        val longPressTimeout = viewConfiguration.longPressTimeoutMillis
                        val doubleTapSlop = 64.dp.toPx()
                        var lastTapUpTime = 0L
                        var lastTapPos = Offset.Zero
                        var tapSeq = 0

                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            if (firstDown.isConsumed) return@awaitEachGesture
                            var tracked = firstDown
                            var downPos = firstDown.position
                            var startTime = firstDown.uptimeMillis
                            var axis = PlayerGestureRules.Axis.NONE
                            var longPress = false
                            var claimed = false
                            var cancelled = false
                            var total = Offset.Zero
                            var lastPos = downPos
                            var upPos = downPos
                            var upTime = startTime

                            var accelerated: AcceleratedSeek? = null
                            var seekStartMs = 0L
                            var seekDurationMs = 0L
                            var seekTargetMs = 0L
                            var levelSide: PlayerGestureRules.Side? = null
                            var levelStart = 0f

                            // 横屏是双手握持：先落屏的手掌/拇指会拿到第一个 down，真正按下的那根手指没人跟踪，
                            // 长按倍速整个不触发。长按成立或拖拽锁向之前（claimed 未置真）改跟最后按下的手指。
                            fun adopt(newDown: PointerInputChange) {
                                tracked = newDown
                                downPos = newDown.position
                                startTime = newDown.uptimeMillis
                                total = Offset.Zero
                                lastPos = newDown.position
                            }

                            // 原先长按只看事件到达：手指按住不动就没有 ACTION_MOVE，计时永远到不了点。
                            // 补一个 View 版 onTouchEvent 同款的计时器，到点仍未被拖拽认领就进长按倍速。
                            fun armLongPress() = uiScope.launch {
                                delay(longPressTimeout)
                                if (!claimed) {
                                    longPress = true
                                    claimed = true
                                    gestureBaseSpeed = player.playbackParameters.speed
                                    player.setPlaybackSpeed(1.5f)
                                    speedOverlay = 1.5f
                                }
                            }
                            var armJob = armLongPress()
                            var gestureFinalized = false

                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (!claimed) {
                                        event.changes.lastOrNull {
                                            it.pressed && !it.previousPressed &&
                                                it.id != tracked.id && !it.isConsumed
                                        }?.let { newDown ->
                                            adopt(newDown)
                                            // 换跟新的手指后重新计一次长按时长
                                            armJob.cancel()
                                            armJob = armLongPress()
                                        }
                                    }
                                    val change = event.changes.firstOrNull { it.id == tracked.id } ?: break
                                    if (!change.pressed) {
                                        upPos = change.position
                                        upTime = change.uptimeMillis
                                        if (claimed) change.consume() else if (change.isConsumed) cancelled = true
                                        break
                                    }
                                    if (!claimed && change.isConsumed) { cancelled = true; break }
                                    total += change.position - lastPos
                                    lastPos = change.position

                                    if (longPress) {
                                        change.consume()
                                        val speed = PlayerGestureRules.longPressSpeed(total.y / density)
                                        if (speed != null && speed != speedOverlay) {
                                            player.setPlaybackSpeed(speed)
                                            speedOverlay = speed
                                        }
                                        continue
                                    }

                                    if (!claimed) {
                                        if (change.uptimeMillis - startTime >= longPressTimeout) {
                                            longPress = true
                                            claimed = true
                                            change.consume()
                                            gestureBaseSpeed = player.playbackParameters.speed
                                            val speed = PlayerGestureRules.longPressSpeed(total.y / density) ?: 1.5f
                                            player.setPlaybackSpeed(speed)
                                            speedOverlay = speed
                                            continue
                                        }
                                        axis = PlayerGestureRules.axisOf(total.x, total.y, slop)
                                        if (axis == PlayerGestureRules.Axis.NONE) continue
                                        claimed = true
                                        change.consume()
                                        when (axis) {
                                            PlayerGestureRules.Axis.HORIZONTAL -> {
                                                val durationMs = player.duration.coerceAtLeast(0L)
                                                if (durationMs > 0) {
                                                    seekDurationMs = durationMs
                                                    seekStartMs = player.currentPosition.coerceIn(0L, durationMs)
                                                    seekTargetMs = seekStartMs
                                                    accelerated = AcceleratedSeek(seekStartMs, durationMs)
                                                    seekPreview = SeekPreview(seekStartMs, seekTargetMs, seekDurationMs)
                                                }
                                            }
                                            PlayerGestureRules.Axis.VERTICAL -> {
                                                levelSide = PlayerGestureRules.sideOf(downPos.x, size.width.toFloat())
                                                levelStart = when (levelSide) {
                                                    PlayerGestureRules.Side.BRIGHTNESS -> currentWindowBrightness(activity)
                                                    else -> currentVolume(audioManager)
                                                }
                                            }
                                        }
                                    } else {
                                        change.consume()
                                    }

                                    when (axis) {
                                        PlayerGestureRules.Axis.HORIZONTAL -> accelerated?.let { seek ->
                                            seekTargetMs = seek.move(total.x / density)
                                            seekPreview = SeekPreview(seekStartMs, seekTargetMs, seekDurationMs)
                                        }
                                        PlayerGestureRules.Axis.VERTICAL -> levelSide?.let { side ->
                                            val fraction = -total.y / size.height.coerceAtLeast(1)
                                            when (side) {
                                                PlayerGestureRules.Side.BRIGHTNESS -> {
                                                    val level = PlayerGestureRules.adjustLevel(levelStart, fraction, min = 0.05f)
                                                    setWindowBrightness(activity, level)
                                                    levelOverlay = LevelOverlay(side, level)
                                                }
                                                PlayerGestureRules.Side.VOLUME -> {
                                                    val level = PlayerGestureRules.adjustLevel(levelStart, fraction)
                                                    applyVolume(audioManager, level)
                                                    levelOverlay = LevelOverlay(side, level)
                                                }
                                            }
                                        }
                                        else -> Unit
                                    }
                                }

                                gestureFinalized = true
                                when {
                                    longPress -> {
                                        player.setPlaybackSpeed(gestureBaseSpeed)
                                        // 监听器在浮层在场时会跳过临时速度；松手时显式把控件恢复到用户选的档位。
                                        speedIndex = PlaybackSpeedRules.indexOf(gestureBaseSpeed)
                                        speedOverlay = null
                                    }
                                    axis == PlayerGestureRules.Axis.HORIZONTAL -> {
                                        if (!cancelled && accelerated != null && seekDurationMs > 0) {
                                            player.seekTo(seekTargetMs)
                                            position = seekTargetMs
                                        }
                                        seekPreview = null
                                    }
                                    axis == PlayerGestureRules.Axis.VERTICAL -> Unit
                                    !claimed && !cancelled -> {
                                        if (upTime - startTime >= longPressTimeout) {
                                            // 长按到底没滑就松手：既不调速也不当单击。
                                        } else {
                                            val isDouble = upTime - lastTapUpTime in 1..doubleTapTimeout &&
                                                (upPos - lastTapPos).getDistance() <= doubleTapSlop
                                            if (isDouble) {
                                                lastTapUpTime = 0L
                                                tapSeq++
                                                when (PlayerGestureRules.doubleTapZone(upPos.x, size.width.toFloat())) {
                                                    PlayerGestureRules.DoubleTapZone.BACK -> {
                                                        seekBy(-PlayerGestureRules.EDGE_SEEK_MS)
                                                        gestureHint = "后退 10 秒"
                                                    }
                                                    PlayerGestureRules.DoubleTapZone.FORWARD -> {
                                                        seekBy(PlayerGestureRules.EDGE_SEEK_MS)
                                                        gestureHint = "前进 10 秒"
                                                    }
                                                    PlayerGestureRules.DoubleTapZone.CENTER -> togglePlay()
                                                }
                                            } else {
                                                lastTapUpTime = upTime
                                                lastTapPos = upPos
                                                val seq = ++tapSeq
                                                uiScope.launch {
                                                    delay(doubleTapTimeout + 60L)
                                                    if (seq == tapSeq) controlsVisible = !controlsVisible
                                                }
                                            }
                                        }
                                    }
                                }
                            } finally {
                                // 长按中途转屏会重建手势层，指针协程被取消，上面的收尾不会跑：
                                // 这里兜底，别把临时倍速和「Nx」浮层永久留在屏幕上。
                                armJob.cancel()
                                if (!gestureFinalized && longPress) {
                                    player.setPlaybackSpeed(gestureBaseSpeed)
                                    speedIndex = PlaybackSpeedRules.indexOf(gestureBaseSpeed)
                                    speedOverlay = null
                                }
                            }
                        }
                    }
                )
            }

            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn(tween(motionDuration(motionOn, Motion.CONTROLS))),
                exit = fadeOut(tween(motionDuration(motionOn, Motion.CONTROLS))),
                label = "playerControls"
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(MediaOverlayColors.ControlGradient)
                        )
                    )
                    Row(
                        Modifier.fillMaxWidth().align(Alignment.TopCenter)
                            .padding(horizontal = if (compact) 14.dp else 25.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp)
                    ) {
                        PlayerIcon(Icons.Default.ArrowBack, "返回", onBack)
                        // 竖屏页面顶部已有常驻标题栏，画面里不再叠一层「剧名/第N集」；
                        // 全屏没有页面标题栏，片名只能留在浮层里。
                        if (compact) {
                            Spacer(Modifier.weight(1f))
                        } else {
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, color = MediaOverlayColors.TextPrimary,
                                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                if (entry.title.isNotBlank()) {
                                    Text(entry.title, color = MediaOverlayColors.TextSecondary,
                                        fontSize = 12.sp, maxLines = 1)
                                }
                            }
                        }
                        if (entry.offlineOnly) {
                            Text("离线", fontSize = 10.sp, color = MediaOverlayColors.TextSecondary)
                        }
                        // 竖屏的倍速从切集行挪到这里，和投屏、全屏同一组；全屏仍留在底部操作行。
                        if (compact) {
                            SpeedControl(
                                speed = PlaybackSpeedRules.speedAt(speedIndex),
                                expanded = speedMenuOpen,
                                onExpandedChange = ::setSpeedMenuOpen,
                                onSpeedSelected = ::selectSpeed,
                                overlay = true
                            )
                        }
                        // 投屏放在方向切换左侧：最右边的位置仍然只留给横竖屏切换。
                        if (entry.isNetwork) {
                            PlayerIcon(
                                if (castActive) Icons.Default.CastConnected else Icons.Default.Cast,
                                if (castActive) "投屏中" else "投屏",
                                ::openCastSheet
                            )
                        }
                        when (PlayerDisplayRules.orientationToggle(entry.kind, isFullscreen)) {
                            OrientationToggle.ENTER_FULLSCREEN -> PlayerIcon(
                                Icons.Default.Fullscreen, "全屏", onToggleFullscreen
                            )
                            OrientationToggle.EXIT_FULLSCREEN -> PlayerIcon(
                                Icons.Default.FullscreenExit, "退出全屏", onToggleFullscreen
                            )
                            OrientationToggle.NONE -> Unit
                        }
                    }
                    Row(
                        Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 30.dp else 65.dp)
                    ) {
                        PlayerIcon(Icons.Default.Replay10, "快退10秒",
                            { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0L)) },
                            if (compact) 28.dp else 34.dp)
                        Surface(
                            color = MediaOverlayColors.ControlCircle, shape = CircleShape,
                            modifier = Modifier.size(if (compact) 58.dp else 74.dp),
                            onClick = { togglePlay() }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Crossfade(targetState = displayPlaying,
                                    animationSpec = tween(motionDuration(motionOn, Motion.ICON_STATE)),
                                    label = "playPause") { isPlaying ->
                                    Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "暂停或播放",
                                        tint = MediaOverlayColors.TextPrimary,
                                        modifier = Modifier.size(if (compact) 34.dp else 43.dp))
                                }
                            }
                        }
                        PlayerIcon(Icons.Default.Forward10, "快进10秒",
                            { player.seekTo((player.currentPosition + 10_000).coerceAtMost(duration)) },
                            if (compact) 28.dp else 34.dp)
                    }
                    // 竖屏不画浮层进度条：视频下方详情区已有唯一的一条，画面里再放一条就成了两处可拖进度。
                    // 这一整块（时间 + 进度条 + 底部操作行）只在全屏出现，全屏没有详情区，进度条只此一处。
                    if (!compact) {
                        Column(
                            Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                                .padding(horizontal = 28.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(formatTime(shownPosition), color = MediaOverlayColors.TextPrimary, fontSize = 12.sp)
                                Slider(
                                    value = sliderValue,
                                    onValueChange = {
                                        scrubbing = true
                                        scrubPosition = (it * duration).toLong()
                                    },
                                    onValueChangeFinished = {
                                        seekTo(scrubPosition)
                                        scrubbing = false
                                    },
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp).height(30.dp),
                                    colors = SliderDefaults.colors(
                                        thumbColor = MediaOverlayColors.Accent,
                                        activeTrackColor = MediaOverlayColors.Accent,
                                        inactiveTrackColor = MediaOverlayColors.TrackInactive
                                    )
                                )
                                Text(formatTime(duration), color = MediaOverlayColors.TextPrimary, fontSize = 12.sp)
                            }
                            // 方向切换只在右上角，这里不再放「退出全屏」；倍速也只保留一个控件。
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                PlayerAction(Icons.Default.SkipPrevious, "上一集", enabled = hasPrev, onClick = onPrev)
                                Spacer(Modifier.width(20.dp))
                                PlayerAction(Icons.Default.List, "选集", onClick = onEpisodes)
                                Spacer(Modifier.weight(1f))
                                SpeedControl(
                                    speed = PlaybackSpeedRules.speedAt(speedIndex),
                                    expanded = speedMenuOpen,
                                    onExpandedChange = ::setSpeedMenuOpen,
                                    onSpeedSelected = ::selectSpeed,
                                    overlay = true
                                )
                                Spacer(Modifier.width(20.dp))
                                PlayerAction(Icons.Default.SkipNext, "下一集", enabled = hasNext, onClick = onNext)
                            }
                        }
                    }
                }
            }

            // 投屏状态条：画面顶部居中，不占右上角（那里是横竖屏切换）。
            castState.activeDevice?.let { device ->
                CastingBanner(
                    deviceName = device.friendlyName,
                    paused = castState.paused,
                    onClick = ::openCastSheet,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 58.dp)
                )
            }

            // ==================== 手势浮层（无点击处理，不拦截触摸） ====================
            speedOverlay?.let { speed ->
                Surface(
                    color = MediaOverlayColors.Scrim, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 66.dp, end = 16.dp)
                ) {
                    Text(
                        "${speed}x", color = MediaOverlayColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                    )
                }
            }
            seekPreview?.let { preview ->
                val delta = preview.targetMs - preview.startMs
                Surface(
                    color = MediaOverlayColors.Scrim, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        Text(
                            "${formatTime(preview.targetMs)} / ${formatTime(preview.durationMs)}",
                            color = MediaOverlayColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold
                        )
                        Text(
                            when {
                                delta > 0L -> "快进 +${formatTime(delta)}"
                                delta < 0L -> "快退 -${formatTime(-delta)}"
                                else -> "当前位置"
                            },
                            color = MediaOverlayColors.TextSecondary, fontSize = 12.sp
                        )
                    }
                }
            }
            gestureHint?.let { hint ->
                Surface(
                    color = MediaOverlayColors.Scrim, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Text(
                        hint, color = MediaOverlayColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                    )
                }
            }
            levelOverlay?.let { level ->
                val isVolume = level.side == PlayerGestureRules.Side.VOLUME
                Surface(
                    color = MediaOverlayColors.Scrim, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .align(if (isVolume) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 24.dp)
                ) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp).width(150.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (isVolume) Icons.Default.VolumeUp else Icons.Default.Brightness6,
                                null, tint = MediaOverlayColors.TextPrimary, modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (isVolume) "音量" else "亮度",
                                color = MediaOverlayColors.TextPrimary, fontSize = 13.sp)
                            Spacer(Modifier.weight(1f))
                            Text("${(level.level * 100).roundToInt()}%",
                                color = MediaOverlayColors.TextPrimary, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { level.level },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                            color = MediaOverlayColors.Accent, trackColor = MediaOverlayColors.TrackOnScrim,
                            gapSize = 0.dp, drawStopIndicator = {}
                        )
                    }
                }
            }
        }
    }

    // PiP：只画视频，不把详情区缩进小窗。
    if (isInPip) {
        ContentCanvas(Modifier.fillMaxSize().background(MediaOverlayColors.Canvas))
        return
    }

    if (isFullscreen) {
        PlayerStage(Modifier.fillMaxSize(), compact = false)
    } else {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                    .padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 标题只在页面顶部这一处（竖屏画面浮层里的同名片段已删），
                // 底部再留 16dp，播放区不贴着标题栏。
                val headerTitle = workTitle.ifBlank { entry.title.ifBlank { entry.name } }
                Column(
                    Modifier.padding(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        headerTitle, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold, maxLines = 1
                    )
                    entry.episodeNumber?.let {
                        Text(
                            "第 $it 集", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 播放框横向 4:3：宽就是页面内容宽，高 = 宽 × 0.75，不再吃满标题到简介的全部高度。
                // 画幅比 4:3 宽（16:9、超宽）时 PlayerView 的 FIT 在框内上下留黑边，更窄时左右留——不裁不拉。
                PlayerStage(
                    Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(RoundedCornerShape(12.dp)),
                    compact = true
                )

                // 进度条唯一且自绘：M3 Slider 默认实现会在拖动手柄旁多画一根「停止指示」竖条，
                // 位置跟着手柄错位，观感像手柄画歪。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(shownPosition), style = MaterialTheme.typography.labelMedium)
                    SeekBar(
                        fraction = sliderValue,
                        enabled = duration > 0,
                        onScrub = { fraction ->
                            scrubbing = true
                            scrubPosition = (fraction * duration).toLong()
                        },
                        onScrubEnd = {
                            seekTo(scrubPosition)
                            scrubbing = false
                        },
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                    )
                    Text(formatTime(duration), style = MaterialTheme.typography.labelMedium)
                }

                // 切集行三栏：左「上一集」、中间实底「选集」、右「下一集」。
                // 用 Box 对齐而不是 SpaceBetween——左右按钮文字宽度不同也不会把中间那颗挤偏。
                // 倍速不在这行里，挪到播放框右上角和投屏/全屏放一起。
                Box(Modifier.fillMaxWidth()) {
                    EpisodeSkipButton(
                        Icons.Default.SkipPrevious, "上一集", hasPrev, onPrev,
                        modifier = Modifier.align(Alignment.CenterStart)
                    )
                    if (hasEpisodePicker) {
                        Button(
                            onClick = onEpisodes,
                            modifier = Modifier.align(Alignment.Center),
                            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.List, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("选集", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    EpisodeSkipButton(
                        Icons.Default.SkipNext, "下一集", hasNext, onNext,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }

                // 简介吃掉播放框定高后剩下的全部高度：多显示几行，页底不再出现死白，也不反过来拉伸播放框。
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("简介", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        // 旧版本落库的简介没做过连排去重，显示前再清一遍，别逼用户删记录重下。
                        VodBlurbParser.dedupeRepeatedPhrases(blurb).ifBlank { "暂无简介" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().weight(1f)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }

    if (castSheetOpen) {
        CastSheet(
            state = castState,
            onDismiss = { castSheetOpen = false },
            onDiscover = { castVm.discover() },
            // 从手机当前进度开始投，不把已经在看的内容拉回片头。
            onCast = { device -> castVm.cast(device, entry, player.currentPosition) },
            onTogglePlay = { castVm.togglePlay() },
            onStop = { castVm.stopCasting() }
        )
    }
}

@Composable
private fun ConnectingPlayer() {
    Box(
        Modifier.fillMaxSize().background(MediaOverlayColors.Canvas),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(color = MediaOverlayColors.Accent)
    }
}

/** 音频条目：竖屏也不再是一块黑屏，给一个稳定的音频卡片。 */
@Composable
private fun AudioCanvas(modifier: Modifier) {
    Box(
        modifier.background(
            Brush.verticalGradient(listOf(Color(0xFF1B2338), Color(0xFF0C1325)))
        ),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.MusicNote,
                contentDescription = null,
                tint = MediaOverlayColors.TextPrimary,
                modifier = Modifier.size(52.dp)
            )
            Spacer(Modifier.height(10.dp))
            Text("音频播放中", color = MediaOverlayColors.TextSecondary, fontSize = 13.sp)
        }
    }
}

/** 切集行左右两颗：无边框、文字小，视觉让位给中间的「选集」主按钮；跟随页面主题而非视频浮层配色。 */
@Composable
private fun EpisodeSkipButton(
    image: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Icon(image, null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 12.sp)
    }
}

/**
 * 竖屏自绘进度条：点击/拖拽都直接落点，手柄圆心与已播段端点严格重合。
 * 不用 M3 Slider——它的默认轨道会在已播段末端多画一根「停止指示」竖条，
 * 看起来像手柄错位，且颜色参数无法关掉。
 */
@Composable
private fun SeekBar(
    fraction: Float,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier.fillMaxWidth().height(28.dp)
            .then(
                if (enabled) Modifier.pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        onScrub((down.position.x / size.width).coerceIn(0f, 1f))
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            onScrub((change.position.x / size.width).coerceIn(0f, 1f))
                        }
                        onScrubEnd()
                    }
                } else Modifier
            )
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val thumbRadius = 7.dp.toPx()
            val trackHeight = 4.dp.toPx()
            val centerY = size.height / 2f
            val startX = thumbRadius
            val span = (size.width - thumbRadius * 2f).coerceAtLeast(0f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(startX, centerY - trackHeight / 2f),
                size = Size(span, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f)
            )
            val thumbX = startX + fraction.coerceIn(0f, 1f) * span
            if (thumbX > startX) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(startX, centerY - trackHeight / 2f),
                    size = Size(thumbX - startX, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f)
                )
            }
            drawCircle(color = activeColor, radius = thumbRadius, center = Offset(thumbX, centerY))
        }
    }
}

/**
 * 唯一的倍速控件：按钮本身显示当前档位（如 1.0x），点开才选档。
 *
 * 全屏控制层（[overlay] = true，压在视频上）与竖屏详情区（false，跟随 Material 主题）
 * 共用同一份状态与同一个下拉菜单，避免两处各显示一份倍速。
 */
@Composable
private fun SpeedControl(
    speed: Float,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSpeedSelected: (Float) -> Unit,
    overlay: Boolean,
    modifier: Modifier = Modifier
) {
    Box(modifier) {
        if (overlay) {
            Surface(
                color = MediaOverlayColors.ButtonTint,
                shape = CircleShape,
                onClick = { onExpandedChange(!expanded) }
            ) {
                Text(
                    PlaybackSpeedRules.label(speed),
                    color = MediaOverlayColors.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
                )
            }
        } else {
            OutlinedButton(
                onClick = { onExpandedChange(!expanded) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Speed, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(PlaybackSpeedRules.label(speed), fontSize = 12.sp)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            PlaybackSpeedRules.OPTIONS.forEach { option ->
                DropdownMenuItem(
                    text = { Text(PlaybackSpeedRules.label(option)) },
                    trailingIcon = {
                        if (option == speed) {
                            Icon(Icons.Default.Check, null, modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = { onSpeedSelected(option) }
                )
            }
        }
    }
}

/** 横向拖动时的预览状态：起拖位置、当前预览位置与总时长。 */
private data class SeekPreview(val startMs: Long, val targetMs: Long, val durationMs: Long)

/** 亮度/音量浮层：调的是哪一侧、当前值（0-1）。 */
private data class LevelOverlay(val side: PlayerGestureRules.Side, val level: Float)

/** 从 Context 找宿主 Activity（窗口亮度要改它）。 */
private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/** 播放页调亮度：只改当前窗口亮度（不动系统设置），退出播放页时恢复系统亮度。 */
private fun setWindowBrightness(activity: Activity?, value: Float) {
    val window = activity?.window ?: return
    window.attributes = window.attributes.apply { screenBrightness = value.coerceIn(0.05f, 1f) }
}

/** 当前窗口亮度：没单独设过（跟随系统）时读系统亮度（0-255 → 0-1）。 */
private fun currentWindowBrightness(activity: Activity?): Float {
    val override = activity?.window?.attributes?.screenBrightness ?: -1f
    if (override in 0f..1f) return override
    val raw = runCatching {
        Settings.System.getInt(activity?.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrDefault(128)
    return (raw / 255f).coerceIn(0.05f, 1f)
}

/** 退出播放页恢复系统亮度（手势调过的窗口亮度不留在别的页面）。 */
private fun restoreSystemBrightness(activity: Activity?) {
    val window = activity?.window ?: return
    window.attributes = window.attributes.apply {
        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }
}

private fun currentVolume(audio: AudioManager?): Float {
    if (audio == null) return 0f
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
}

private fun applyVolume(audio: AudioManager?, level: Float) {
    if (audio == null) return
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    runCatching {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).roundToInt().coerceIn(0, max), 0)
    }
}

private fun formatTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

@Composable
private fun PlayerIcon(image: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, size: androidx.compose.ui.unit.Dp = 24.dp) {
    IconButton(onClick = onClick, modifier = Modifier.size(43.dp)) {
        Icon(image, contentDescription = label, tint = MediaOverlayColors.TextPrimary,
            modifier = Modifier.size(size))
    }
}

@Composable
private fun PlayerAction(
    image: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val tint = if (enabled) MediaOverlayColors.TextPrimary else MediaOverlayColors.Disabled
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clip(RoundedCornerShape(15.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(7.dp)
    ) {
        Icon(image, null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, fontSize = 12.sp, color = tint)
    }
}
