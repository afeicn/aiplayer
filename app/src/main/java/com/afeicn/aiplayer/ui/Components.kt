package com.afeicn.aiplayer.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil3.compose.SubcomposeAsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import com.afeicn.aiplayer.AggregatedVod
import com.afeicn.aiplayer.DownloadedSeries
import com.afeicn.aiplayer.R
import com.afeicn.aiplayer.SearchCardFacts
import com.afeicn.aiplayer.SourceHit

// 海报要贴着卡片左沿画，卡片半径单独留一个口：贴边那张图的左上左下必须跟它同一个值，
// 各写一遍迟早对不上（对不上就是海报角和卡片角之间露白缝）。
val cardCorner = 18.dp
val cardShape = RoundedCornerShape(cardCorner)
val heroShape = RoundedCornerShape(26.dp)

/**
 * 主题化 Snackbar：替代 Material 默认深色条，与底部胶囊导航同一套语言——
 * 白色悬浮胶囊、细描边、紫点标记、紫色动作按钮。所有 Snackbar 统一走这里。
 */
@Composable
fun ThemedSnackbar(data: SnackbarData, modifier: Modifier = Modifier) {
    val palette = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.padding(horizontal = 24.dp),
        shape = RoundedCornerShape(100.dp),
        color = palette.surface.copy(alpha = .97f),
        contentColor = palette.onSurface,
        border = BorderStroke(.5.dp, palette.outline.copy(alpha = .4f)),
        shadowElevation = 10.dp,
        tonalElevation = 2.dp
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp,
                end = if (data.visuals.actionLabel != null) 4.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(palette.primary))
            Text(
                data.visuals.message,
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            data.visuals.actionLabel?.let { label ->
                TextButton(
                    onClick = { data.performAction() },
                    colors = ButtonDefaults.textButtonColors(contentColor = palette.primary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
fun SoftPage(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    // 纯色底：此前底部渐变 + 漂移光晕在浅紫底上叠出灰紫色雾块，白色卡片像蒙了层脏底，已整体移除。
    Box(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        content()
    }
}

/** 影视图床常直接拒绝非浏览器 UA 的请求（浏览器能开、App 打不开），图片请求统一伪装成浏览器。 */
private const val IMAGE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

/**
 * 封面图：URL 有效走 Coil 加载（搜索结果 vod_pic / 离线条目 cover），
 * 为空或加载失败退回渐变占位块，绝不留空洞。
 */
@Composable
fun CoverImage(url: String, description: String, modifier: Modifier = Modifier) {
    if (url.isBlank()) {
        CoverPlaceholder(modifier)
    } else {
        val context = androidx.compose.ui.platform.LocalContext.current
        val request = remember(url) {
            coil3.request.ImageRequest.Builder(context)
                .data(url)
                .httpHeaders(NetworkHeaders.Builder().add("User-Agent", IMAGE_UA).build())
                // 解码尺寸不写死：Coil 按组件实际显示约束自动降采样，
                // 小卡片省流量、详情页大海报保清晰，两头都照顾到。
                .build()
        }
        SubcomposeAsyncImage(
            model = request,
            contentDescription = description,
            contentScale = ContentScale.Crop,
            modifier = modifier,
            // 图床挂了/超时不再留白，退回占位块。
            error = { CoverPlaceholder(Modifier.fillMaxSize()) }
        )
    }
}

/**
 * 没海报时的底图（Qwen-Image 2.1 生成的胶片盘，`drawable-nodpi/poster_placeholder.webp`）。
 *
 * 三种「没有图」都落到这一张：URL 为空、图床加载失败、元数据源没命中。表现必须一致，
 * 否则同一页里两种占位块混着，看着像坏了。
 */
@Composable
private fun CoverPlaceholder(modifier: Modifier = Modifier) {
    Box(
        // 两个方向都要填：卡片里的占位块走 matchParentSize，那给的是松约束，
        // 只 fillMaxWidth 的话高度会退回图片自身比例，占位块缩成中间一小块。
        modifier.fillMaxWidth().fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Image(
            painterResource(R.drawable.poster_placeholder), null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        // 底图四周压一层轻暗渐变：卡片上偶尔要压字（大卡标题、返回钮），压暗了对比才够。
        Box(
            Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to Color(0x1A05081A), 0.5f to Color.Transparent, 1f to Color(0x5905081A)
            ))
        )
    }
}

@Composable
fun ToolbarButton(image: ImageVector, description: String, onClick: () -> Unit, count: Int = 0) {
    Box {
        Surface(
            onClick = onClick,
            color = MaterialTheme.colorScheme.surface,
            shape = CircleShape,
            shadowElevation = 2.dp,
            modifier = Modifier.size(38.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(image, contentDescription = description, modifier = Modifier.size(19.dp))
            }
        }
        if (count > 0) {
            val palette = MaterialTheme.colorScheme
            Box(
                Modifier.align(Alignment.TopEnd).size(16.dp).background(palette.primary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                // 数字要在圆圈正中：行高贴字号 + 去字体内边距，否则基线留白让数字看着偏上。
                // 用 onPrimary 而非固定白色：深色主题主色是浅紫，白字会掉到 2:1。
                Text(count.toString(),
                    style = TextStyle(color = palette.onPrimary, fontSize = 9.sp, lineHeight = 9.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false))
                )
            }
        }
    }
}

@Composable
fun ScreenHeader(
    title: String,
    onSearch: (() -> Unit)? = null,
    onDownloads: (() -> Unit)? = null,
    onSources: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    downloadCount: Int = 0,
    logoMark: Boolean = false
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
        }
        // 首页标题带品牌标记：logo 文字部分深色主题下看不清，只放紫色三角标记。
        if (logoMark) {
            Image(painterResource(R.drawable.app_mark), null,
                modifier = Modifier.height(26.dp))
        }
        Text(
            title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-.5).sp),
            maxLines = 1
        )
        if (onSearch != null) ToolbarButton(Icons.Default.Search, "搜索", onSearch)
        if (onDownloads != null) ToolbarButton(Icons.Default.FileDownload, "下载管理", onDownloads, downloadCount)
        // 设置入口全局同一个图标：首页/发现页与下载管理页都跳同一个设置页。
        if (onSources != null) ToolbarButton(Icons.Default.Settings, "设置", onSources)
        if (onSettings != null) ToolbarButton(Icons.Default.Settings, "设置", onSettings)
    }
}

@Composable
fun CapsuleNavigation(selected: String, onHome: () -> Unit, onDiscover: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(100.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = .98f),
        shadowElevation = 14.dp,
        tonalElevation = 4.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .height(64.dp)
    ) {
        Row(
            Modifier.fillMaxSize().padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            NavItem("首页", Icons.Default.Home, selected == "home", onHome, Modifier.weight(1f))
            NavItem("发现", Icons.Default.Explore, selected == "discover", onDiscover, Modifier.weight(1f))
        }
    }
}

@Composable
private fun NavItem(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    // 选中态不跳变：两个等宽槽位各自 220ms 变色，背景块不跨槽平移（平移易抖，变色视觉等效）。
    val motionOn = rememberMotionEnabled()
    val palette = MaterialTheme.colorScheme
    val container by animateColorAsState(
        if (selected) palette.primaryContainer else Color.Transparent,
        motionTween(motionOn, Motion.TAB_SWITCH), label = "navContainer"
    )
    val accent by animateColorAsState(
        if (selected) palette.primary else palette.onSurfaceVariant,
        motionTween(motionOn, Motion.TAB_SWITCH), label = "navAccent"
    )
    Row(
        modifier = modifier.fillMaxHeight()
            .clip(RoundedCornerShape(100.dp))
            .background(container)
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(7.dp))
        Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp, color = accent)
    }
}

/**
 * 统一对话框：保持 M3 居中样式（简单表单居中更合理），补 220ms 淡入 + 0.92→1 缩放进场。
 * 添加订阅源、删除源确认都走它，替代裸 AlertDialog。
 */
@Composable
fun SoftDialog(
    onDismissRequest: () -> Unit,
    title: String,
    text: @Composable ColumnScope.() -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    dismissText: String? = null
) {
    val motionOn = rememberMotionEnabled()
    Dialog(onDismissRequest = onDismissRequest) {
        var shown by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { shown = true }
        val scale by animateFloatAsState(if (shown) 1f else 0.92f,
            motionTween(motionOn, Motion.DIALOG), label = "dialogScale")
        val alpha by animateFloatAsState(if (shown) 1f else 0f,
            tween(motionDuration(motionOn, Motion.DIALOG)), label = "dialogAlpha")
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                text()
                Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (dismissText != null) {
                        TextButton(onClick = onDismissRequest) { Text(dismissText) }
                    }
                    TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                        // 不写死颜色：TextButton 自己会给禁用态 38% onSurface，写死 primary 会让禁用钮看着可点。
                        Text(confirmText)
                    }
                }
            }
        }
    }
}

/** 首页大卡：正在播放（或兜底的最近下载）的一部作品；点主体进详情，点圆钮直接续播。 */
@Composable
fun HeroCard(label: String, title: String, subtitle: String, cover: String,
             onDetail: () -> Unit, onPlay: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    // 播放钮的呼吸光晕：2.6 秒一呼一吸，暗示「可以点」。
    val pulseTransition = rememberInfiniteTransition(label = "fab")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2600), RepeatMode.Reverse),
        label = "breathe"
    )
    Box(
        modifier = Modifier.fillMaxWidth().height(350.dp)
            .clip(heroShape).clickable(onClick = onDetail)
    ) {
        // 共享元素两端各自声明形状：卡片端 26dp 圆角、详情页直角，转场中连续插值。
        CoverImage(cover, "${title}海报",
            modifier = Modifier.fillMaxSize().posterSharedElement(posterKey(title)).clip(heroShape))
        // 海报上的固定前景：底色是图片 + 固定深色羽化，不随深浅主题变化（两套主题下都是白字压深底）。
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent, Color(0xD90C0C20)))))
        Column(
            Modifier.align(Alignment.BottomStart).padding(start = 20.dp, bottom = 22.dp, end = 88.dp)
        ) {
            Text(label, color = Color.White.copy(alpha = .86f), fontSize = 12.sp)
            Spacer(Modifier.height(5.dp))
            Text(title, color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = Color.White.copy(alpha = .95f), fontSize = 13.sp)
        }
        // 呼吸光晕：光圈从按钮边缘向外扩散并淡出，与按钮同心（中心同为距边 46/52dp）。
        Box(
            Modifier.align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 10.dp).size(84.dp)
                .scale(0.72f + 0.28f * pulse)
                .background(
                    Brush.radialGradient(
                        listOf(palette.primary.copy(alpha = 0.4f * (1f - pulse)), Color.Transparent)
                    ),
                    CircleShape
                )
        )
        Surface(
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 24.dp).size(56.dp)
                .shadow(12.dp, CircleShape),
            shape = CircleShape,
            color = palette.primary,
            onClick = onPlay
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Default.PlayArrow, contentDescription = "直接续播",
                    tint = palette.onPrimary, modifier = Modifier.size(31.dp))
            }
        }
    }
}

/** 首页横滑小卡：与「为你推荐」同款结构缩小一档——海报在左、标题副题在右。
 * sharedKey 传 null 表示这张与首页大卡是同一部作品，共享元素让给大卡，避免同页重复 key。 */
@Composable
fun MiniSeriesCard(title: String, cover: String, subtitle: String, onClick: () -> Unit,
                   modifier: Modifier = Modifier,
                   sharedKey: String? = posterKey(title)) {
    val palette = MaterialTheme.colorScheme
    Surface(
        onClick = onClick, modifier = modifier.width(186.dp), shape = cardShape,
        color = palette.surface, shadowElevation = 3.dp,
        border = BorderStroke(.5.dp, palette.outline.copy(alpha = .14f))
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val coverModifier = if (sharedKey != null)
                Modifier.width(56.dp).height(74.dp).posterSharedElement(sharedKey)
            else Modifier.width(56.dp).height(74.dp)
            CoverImage(cover, "${title}封面", coverModifier)
            Column(Modifier.weight(1f).padding(start = 10.dp, end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = palette.onSurfaceVariant, fontSize = 10.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * 搜索结果 / 推荐行：一张同名聚合卡。左边竖版海报，右边依次是标题、集数、年份地区、来源圆点。
 *
 * [onDownloadFrom] 非空才画来源圆点（只有搜索结果页能点圆直接按某个源下载，推荐位不画）。
 */
@Composable
fun VodRow(
    vod: AggregatedVod,
    onClick: () -> Unit,
    onDownloadFrom: ((SourceHit) -> Unit)? = null,
    onNeedPoster: (AggregatedVod) -> Unit = {}
) {
    // 滚到这一张才去要海报：一次搜索几十上百条，一次性全排队打元数据站没必要。
    // 键只用片名，海报贴回来那次重组不再重复触发。
    LaunchedEffect(vod.name) { if (vod.pic.isBlank()) onNeedPoster(vod) }
    val palette = MaterialTheme.colorScheme
    val density = androidx.compose.ui.platform.LocalDensity.current
    val posterWidth = 84.dp
    val episodes = SearchCardFacts.episodeLabel(vod)
    // remarks 已经拿去显示集数就不再重复一遍；「HD」「完结」这类不带集数的 remarks 照旧进元信息
    val remarkAsMeta = vod.remarks.takeIf {
        it.isNotBlank() && SearchCardFacts.remarkEpisodeLabel(vod).isBlank()
    }.orEmpty()
    val meta = listOf(vod.year, vod.area, remarkAsMeta).filter { it.isNotBlank() }.joinToString(" · ")
    // 只有标题和来源圆点的卡（Pad 上尤其明显）被 120dp 撑开会空出一片；
    // 内容少的卡收到 96dp，海报比例也还站得住（84dp 宽 × 96dp 高）。
    val posterMinHeight = if (episodes.isBlank() && meta.isBlank()) 96.dp else 120.dp
    // 海报顶到卡片左沿，高度就得跟卡片一样，否则上下又各露出一条卡片底色。
    // 测的是文字列而不是整行：文字列的高度只由内容决定，和海报高度互不牵引；
    // 测整行就成了回环（海报越高→行越高→海报越高），实测会抖。
    var cardHeight by remember { mutableStateOf(posterMinHeight) }
    val sources = vod.hits.distinctBy { it.source.id }
    val dotColors = sourceDotColors(sources)
    // 海报贴卡片最左边（左边不留一条底色），左上左下跟着卡片半径切、右上右下另给一档。
    // 整行先 clip(cardShape)，海报自己的 clip 只是把右边两个角切出来，左边两角与卡片角同心。
    // 这里不能用 IntrinsicSize.Min，也不能 matchParentSize：Coil 的 AsyncImage 底层是
    // SubcomposeLayout，被问内在尺寸会直接崩；matchParentSize 给的是松约束，
    // 图会按自身比例缩放，贴不到卡片上下沿（都在模拟器上实测过）。
    Row(
        Modifier.fillMaxWidth().clip(cardShape).background(palette.surface)
            // 卡片只靠白底和浅紫页面区分，边界发虚；补一条细描边，卡片轮廓才立得住
            .border(BorderStroke(1.dp, palette.outlineVariant), cardShape)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CoverImage(vod.pic, "${vod.name}海报",
            Modifier.width(posterWidth).height(cardHeight)
                .clip(RoundedCornerShape(topStart = cardCorner, topEnd = 8.dp,
                    bottomEnd = 8.dp, bottomStart = cardCorner))
                .posterSharedElement(posterKey(vod.name)))
        Column(
            Modifier.weight(1f)
                .onSizeChanged { size ->
                    cardHeight = posterMinHeight.coerceAtLeast(with(density) { size.height.toDp() })
                }
                .padding(start = 14.dp, end = 10.dp).padding(vertical = 10.dp),
            // 内容少的卡（没有集数、没有年份）文字贴顶会空出一片，居中后卡片不再显得半空
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
        ) {
            // 长标题最多两行完整显示，不再截成一句半
            Text(vod.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (episodes.isNotBlank()) {
                Text(episodes, fontWeight = FontWeight.Medium, fontSize = 12.sp, color = palette.primary)
            }
            if (meta.isNotBlank()) {
                Text(meta, color = palette.onSurfaceVariant, fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            if (onDownloadFrom != null && sources.isNotEmpty()) {
                // 一排来源圆点：源多到超出卡片宽度时这行自己横向滚，不挤压标题
                Row(
                    Modifier.padding(top = 2.dp).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    sources.forEachIndexed { i, hit -> SourceDot(hit, dotColors[i], onDownloadFrom) }
                }
            }
        }
        if (onDownloadFrom == null) {
            Box(Modifier.padding(end = 12.dp), contentAlignment = Alignment.Center) {
                Surface(color = palette.primaryContainer, shape = CircleShape) {
                    Text("${vod.sourceCount} 个源", color = palette.primary, fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp))
                }
            }
        }
    }
}

/**
 * 一个命中源：实心圆 = 这个源直接带线路，点一下就能入队；描边圆 = 只有详情页，
 * 点了要先抓集数再入队。整块（圆 + 源名）都是点击区，高度 44dp。
 */
@Composable
private fun SourceDot(hit: SourceHit, color: Color, onDownloadFrom: (SourceHit) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val direct = hit.item.playGroups.isNotEmpty()
    Row(
        Modifier.height(44.dp).clip(RoundedCornerShape(12.dp))
            .clickable { onDownloadFrom(hit) }
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            Modifier.size(14.dp).clip(CircleShape)
                .background(if (direct) color else Color.Transparent)
                .border(BorderStroke(2.dp, color), CircleShape)
        )
        Text(
            hit.source.name.ifBlank { hit.source.id },
            fontSize = 12.sp, color = palette.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp)
        )
    }
}

/** 圆点配色表：都是深色卡片上能看清的中亮度色，相邻两个色相离得远。 */
private val SOURCE_DOT_COLORS = listOf(
    Color(0xFF4C9AFF), Color(0xFFFF7A5A), Color(0xFF3FC77F), Color(0xFFF2B84B),
    Color(0xFFB07CFF), Color(0xFF2FC6C6), Color(0xFFFF5C8A), Color(0xFF8FA0FF)
)

/**
 * 按源 id 稳定取色：同一个源在不同卡片上颜色一致，不随刷新变。
 * 同一张卡里两个源撞上同一色位就顺延到下一格，保证一排圆点彼此分得开（源多于色位数时才会重复）。
 */
private fun sourceDotColors(sources: List<SourceHit>): List<Color> {
    val slots = SOURCE_DOT_COLORS.size
    val used = mutableSetOf<Int>()
    return sources.map { hit ->
        var slot = (((hit.source.id.hashCode() % slots) + slots) % slots)
        while (slot in used && used.size < slots) slot = (slot + 1) % slots
        used += slot
        SOURCE_DOT_COLORS[slot]
    }
}

@Composable
fun PrimaryPill(text: String, icon: ImageVector? = null, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    // 呼吸光晕收在胶囊边界内：2.8 秒一呼一吸，底色微微变亮再暗回去，
    // 顶部再压一层 clip 到胶囊形的高光，光不越出按钮之外；禁用态不呼吸。
    val pulseTransition = rememberInfiniteTransition(label = "pillGlow")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2800), RepeatMode.Reverse),
        label = "breathe"
    )
    val palette = MaterialTheme.colorScheme
    val primary = palette.primary
    // 按钮与高光层包进同一个 Box：否则高光层会变成外层 Row 的第二个子节点，
    // 它的 fillMaxWidth 把 weight 平分出来的按钮宽度抢光、按钮塌成 0 宽（详情页双胶囊实测踩坑）。
    Box(modifier) {
        Button(
            onClick = onClick, enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(44.dp), shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp),
            colors = ButtonDefaults.buttonColors(
                // 呼吸色向 onSurface 微调：浅色主题里变深、深色主题里变浅，两个方向都只会抬高文字对比度。
                containerColor = if (enabled) lerp(primary, palette.onSurface, 0.10f * pulse) else primary,
                // 显式给 onPrimary：底是动画插值色，contentColorFor() 匹配不到主色，会退回黑色/环境色。
                contentColor = palette.onPrimary,
                disabledContainerColor = palette.onSurface.copy(alpha = 0.12f),
                disabledContentColor = palette.onSurface.copy(alpha = 0.38f)
            )
        ) {
            if (icon != null) {
                Icon(icon, null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        if (enabled) {
            // 高光层 matchParentSize 贴着按钮尺寸，只提亮胶囊内部上缘，不参与测量、不挡点击。
            Box(
                Modifier.matchParentSize().clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = 0.10f + 0.16f * pulse),
                                Color.Transparent,
                                Color.White.copy(alpha = 0.04f + 0.08f * pulse)
                            )
                        )
                    )
            )
        }
    }
}

@Composable
fun SecondaryPill(text: String, icon: ImageVector? = null, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick, modifier = modifier.height(44.dp), shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp)
    ) {
        if (icon != null) { Icon(icon, null, Modifier.size(17.dp)); Spacer(Modifier.width(5.dp)) }
        Text(text, fontWeight = FontWeight.Medium, fontSize = 14.sp)
    }
}
