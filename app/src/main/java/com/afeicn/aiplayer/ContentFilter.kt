package com.afeicn.aiplayer

import android.content.Context
import org.json.JSONObject

/**
 * 内容筛选：把订阅源返回的不适宜内容挡在界面外。
 *
 * 判定分三层，从强到弱：
 * ① 站点自己的分类（`type_name` 与线路名）——成人分类名是站点固定的，命中即拦，不看片名；
 * ② 片名里的明确成人词——只收「正常片名里不会出现」的词。反例说明取舍：「愤怒的伦理学」是恐怖片，
 *    所以「伦理」只当分类词用，不进片名词表；「成人礼」是正片，所以「成人」也不进片名词表；
 * ③ 整条标题就是导航标签（「东南亚」「中文字幕」）——有的源不认 `wd`，把分类行当结果返回。
 *
 * 词表按 2026-12-30 的实测样本整理（`/tmp/srccheck/content_probe.py`，正常词与敏感词各搜一遍）：
 * madouse.la / fhapi9.com / jingpinx.com / apilsbzy1.com 整库是成人内容；
 * jyzyapi.com / hongniuzy2.com / cj.lziapi.com 只在「伦理片」这类分类里混成人片。
 */
/**
 * 云端可下发的词表增删（`source_catalog.json` 的 `contentFilter` 段）。
 *
 * 刻意做成「加词 / 撤词」而不是整表覆盖：整表覆盖时，云端只要漏发一段，
 * 本机保护就跟着塌掉；增删语义下漏发最多是少拦几个词。
 * 撤词这一维是给误杀留的远程出口——线上误杀一部正片，改清单就行，不用发版。
 */
data class ContentFilterRules(
    val categoryAdd: List<String> = emptyList(),
    val categoryRemove: List<String> = emptyList(),
    val titleAdd: List<String> = emptyList(),
    val titleRemove: List<String> = emptyList(),
    val junkAdd: List<String> = emptyList(),
    val junkRemove: List<String> = emptyList()
) {
    val isEmpty: Boolean
        get() = categoryAdd.isEmpty() && categoryRemove.isEmpty() &&
            titleAdd.isEmpty() && titleRemove.isEmpty() &&
            junkAdd.isEmpty() && junkRemove.isEmpty()
}

object ContentFilter {

    /** ① 分类与线路名：站点自己的成人分类，命中即拦。 */
    private val defaultCategoryWords = listOf(
        "伦理片", "伦理三级", "三级片", "情色", "色情", "成人", "无码", "无套", "内射", "中出",
        "口交", "自慰", "淫", "乱伦", "约炮", "嫖", "援交", "探花", "裸聊", "黄播",
        "性奴", "群p", "媚黑", "肉便器", "楼凤", "人妻", "学生妹", "萝莉", "童颜巨乳",
        "丝袜", "主播网红", "主播秀色", "国产自拍", "国产裸聊", "国产盗摄", "国产乱伦",
        "偷拍", "盗摄", "自拍", "流出", "麻豆", "日本视频", "av",
        // 2026-12-30 用 471 条真实源返回复跑时漏掉的分类名（`/tmp/swcheck/compare.py`）
        "有码", "网曝", "黑料", "国产sm",
        // 第二轮取证（`/tmp/swcheck/missed.py`，fhapi9 / jingpinx / apilsbzy1 共 766 条）漏的分类名
        "性爱", "国产大制作", "燃烧荷尔蒙", "片商"
    )

    /** ② 片名里的明确成人词（刻意不含「伦理 / 成人 / 少妇 / 主播」这类会误伤正片的词）。 */
    private val defaultTitleWords = listOf(
        "无码", "无套", "内射", "中出", "口交", "自慰", "手淫", "淫乱", "淫荡", "骚货", "骚穴",
        "粉穴", "肥穴", "舔逼", "骑脸", "奶子", "鸡巴", "狂操", "爆操", "被操", "操逼", "做爱",
        "乱伦", "约炮", "嫖", "援交", "探花", "裸聊", "黄播", "黄片", "毛片", "色情",
        "情色", "三级", "性奴", "群p", "3p", "4p", "媚黑", "肉便器", "连续高潮", "绝顶高潮",
        "潮吹", "抽插", "啪啪", "车震", "楼凤", "开苞", "破处", "全裸", "摸胸",
        "上门按摩", "按摩spa", "女技师", "援交妹", "换妻", "人妻",
        // 第二轮取证漏掉的片名写法（`/tmp/swcheck/missed.py`）
        "爽操", "偷情", "骚宝", "性服", "榨精", "肉棒", "足交", "巨乳", "白虎", "神鲍",
        "阳痿", "荡妇", "操少妇", "饥渴", "操到"
    )

    /** ③ 整条标题就是导航标签：只有完全相等才算，避免吃掉「古灵精怪东南亚」这类正片。 */
    private val defaultJunkTitles = setOf(
        "东南亚", "中文字幕", "中文剧情", "更新列表", "本站推荐", "更多", "首页",
        "排行榜", "最新", "国产", "港台", "欧美", "日韩", "剧情", "伦理", "精选", "推荐"
    )

    // 实际生效的三张表：内置打底，云端清单增删后由 configure() 换掉。
    // 搜索在 IO 线程跑、同步在另一条线程写，所以读的是不可变快照而不是原地改。
    @Volatile private var categoryWords: List<String> = normalizeWords(defaultCategoryWords)
    @Volatile private var titleWords: List<String> = normalizeWords(defaultTitleWords)
    @Volatile private var junkTitles: Set<String> = normalizeWords(defaultJunkTitles).toSet()

    /** 生效中的词表规模（设置页与日志核对用）。 */
    fun effectiveSizes(): Triple<Int, Int, Int> =
        Triple(categoryWords.size, titleWords.size, junkTitles.size)

    /**
     * 应用云端增删：内置词表打底，云端加词补漏、云端撤词修误杀。
     * 清单里没有 `contentFilter` 段时不调用它，本机继续用内置词表。
     */
    fun configure(rules: ContentFilterRules) {
        categoryWords = applyDelta(defaultCategoryWords, rules.categoryAdd, rules.categoryRemove)
        titleWords = applyDelta(defaultTitleWords, rules.titleAdd, rules.titleRemove)
        junkTitles = applyDelta(defaultJunkTitles.toList(), rules.junkAdd, rules.junkRemove).toSet()
    }

    fun resetToDefaults() {
        categoryWords = normalizeWords(defaultCategoryWords)
        titleWords = normalizeWords(defaultTitleWords)
        junkTitles = normalizeWords(defaultJunkTitles).toSet()
    }

    private fun applyDelta(base: List<String>, add: List<String>, remove: List<String>): List<String> {
        val removed = normalizeWords(remove).toSet()
        return (normalizeWords(base) + normalizeWords(add)).filterNot { it in removed }.distinct()
    }

    private fun normalizeWords(words: List<String>): List<String> =
        words.map { MediaTitle.clean(it).lowercase() }.filter { it.isNotBlank() }

    private fun normalizeWords(words: Set<String>): List<String> = normalizeWords(words.toList())

    /** 命中原因（null = 放行）。原因给日志与「已过滤 N 条」提示用。 */
    fun reason(item: VodItem): String? {
        val name = normalize(item.vodName)
        if (name.isEmpty()) return "空标题"
        if (name in junkTitles) return "分类导航被当结果"
        titleWords.firstOrNull { name.contains(it) }?.let { return "片名含「$it」" }
        val category = (listOf(item.typeName) + item.playGroups.map { it.label })
            .map { normalize(it) }.filter { it.isNotBlank() }.joinToString(" ")
        if (category.isNotBlank()) categoryWords.firstOrNull { category.contains(it) }?.let { return "分类「$it」" }
        val remarks = normalize(item.vodRemarks)
        if (remarks.isNotBlank()) categoryWords.firstOrNull { remarks.contains(it) }?.let { return "备注含「$it」" }
        return null
    }

    fun blocked(hit: SourceHit): Boolean = reason(hit.item) != null

    private val SEPARATORS = Regex("[\\s.·_\\-、,，!！?？/\\\\|~～]+")

    /**
     * 匹配用的归一化：清洗 → 小写 → 去掉分隔符。
     * 去分隔符是为了成人标题里常见的规避写法（「性服.务」「享.受」「模.」），
     * 只影响匹配用的副本，卡片上显示的还是原文。
     */
    private fun normalize(text: String): String =
        MediaTitle.clean(text).lowercase().let { SEPARATORS.replace(it, "") }
}

/**
 * 云端词表增删的落盘（prefs `content_filter_v1`）。
 *
 * 同步成功一次就存下来，下次冷启动直接复用，不必等网络；
 * 远端清单撤掉 `contentFilter` 段时保留上一次的结果（撤段多半是清单回滚，不是要撤保护）。
 */
class ContentFilterStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("content_filter_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun save(rules: ContentFilterRules) {
        prefs.edit().putString(
            KEY_RULES, JSONObject().apply {
                put("categoryAdd", rules.categoryAdd.toJSONArray())
                put("categoryRemove", rules.categoryRemove.toJSONArray())
                put("titleAdd", rules.titleAdd.toJSONArray())
                put("titleRemove", rules.titleRemove.toJSONArray())
                put("junkAdd", rules.junkAdd.toJSONArray())
                put("junkRemove", rules.junkRemove.toJSONArray())
            }.toString()
        ).apply()
    }

    fun load(): ContentFilterRules {
        val obj = runCatching { JSONObject(prefs.getString(KEY_RULES, "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        return ContentFilterRules(
            categoryAdd = obj.optStringArray("categoryAdd"),
            categoryRemove = obj.optStringArray("categoryRemove"),
            titleAdd = obj.optStringArray("titleAdd"),
            titleRemove = obj.optStringArray("titleRemove"),
            junkAdd = obj.optStringArray("junkAdd"),
            junkRemove = obj.optStringArray("junkRemove")
        )
    }

    private fun List<String>.toJSONArray(): org.json.JSONArray =
        org.json.JSONArray().also { arr -> forEach { arr.put(it) } }

    private fun JSONObject.optStringArray(key: String): List<String> {
        val arr = optJSONArray(key) ?: return emptyList()
        return buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }.filter { it.isNotBlank() }
    }

    companion object {
        private const val KEY_RULES = "rules"
    }
}

/**
 * 源级内容红线：一个源返回的结果里不适宜内容占比过高，就把这个源下线（停用），
 * 而不是只在结果列表里逐条拦——整库是成人内容的源，拦到最后一条也不该再打它。
 *
 * 阈值取「样本够 + 占比高」两个条件同时成立，或拦截绝对数很高：
 * 单次搜索样本少（正常源也可能一条不适宜），累计计数才够判。
 */
object SourceContentPolicy {

    /** 累计样本少于这个数不判红线（一次搜索几条结果不足以说明整库）。 */
    const val MIN_SAMPLES = 6

    /** 拦截占比达到这个值即红线。 */
    const val OFFLINE_RATIO = 0.5

    /** 拦截绝对数超过这个值，不看占比直接红线。 */
    const val OFFLINE_COUNT = 10

    const val REASON = "内容不适宜，已自动下线"

    fun shouldTakeOffline(returned: Int, blocked: Int): Boolean =
        returned >= MIN_SAMPLES &&
            (blocked >= OFFLINE_COUNT || blocked.toDouble() >= returned * OFFLINE_RATIO)
}

/** 每个源的「返回 / 拦截」累计计数与下线标记（prefs `source_content_v1`）。 */
class SourceContentStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("source_content_v1", Context.MODE_PRIVATE)

    /** 累加一次搜索的样本，返回累计的 (returned, blocked)。 */
    @Synchronized
    fun record(sourceId: String, returned: Int, blocked: Int, now: Long): Pair<Int, Int> {
        val obj = read(sourceId)
            .optJSONObject("stats")
            ?: JSONObject()
        val totalReturned = obj.optInt("returned") + returned
        val totalBlocked = obj.optInt("blocked") + blocked
        val entry = read(sourceId)
            .put("stats", JSONObject().put("returned", totalReturned).put("blocked", totalBlocked))
            .put("lastAt", now)
        prefs.edit().putString(sourceId, entry.toString()).apply()
        return totalReturned to totalBlocked
    }

    fun stats(sourceId: String): Pair<Int, Int> {
        val obj = read(sourceId).optJSONObject("stats") ?: return 0 to 0
        return obj.optInt("returned") to obj.optInt("blocked")
    }

    @Synchronized
    fun markOffline(sourceId: String, reason: String, now: Long) {
        prefs.edit().putString(sourceId, read(sourceId)
            .put("offline", true)
            .put("offlineReason", reason)
            .put("offlineAt", now).toString()).apply()
    }

    /** 因内容红线被下线的说明；不是这条原因（用户自己关的）返回 null。 */
    fun offlineReason(sourceId: String): String? =
        read(sourceId).takeIf { it.optBoolean("offline", false) }?.optString("offlineReason")
            ?.takeIf { it.isNotBlank() }

    /** 用户手动重新启用这个源时清掉计数与标记，给他一次重新证明的机会。 */
    @Synchronized
    fun clear(sourceId: String) {
        prefs.edit().remove(sourceId).apply()
    }

    private fun read(sourceId: String): JSONObject =
        runCatching { JSONObject(prefs.getString(sourceId, "{}") ?: "{}") }
            .getOrDefault(JSONObject())
}

/**
 * 搜索后过一遍：按源统计「返回 / 拦截」，超红线的源停用并记下原因。
 *
 * 放在搜索链路而不是聚合层里，是因为聚合层只关心「这次显示什么」，
 * 而红线要跨多次搜索累计，还得能改源状态。
 */
class SourceContentGuard(
    private val store: SourceContentStore,
    private val sourceStore: OnlineSourceStore
) {

    /** 返回这次因内容红线新下线的源名（已经停用的不重复报）。 */
    fun review(hits: List<SourceHit>, now: Long = System.currentTimeMillis()): List<String> {
        if (hits.isEmpty()) return emptyList()
        val taken = mutableListOf<String>()
        hits.groupBy { it.source.id }.forEach { (sourceId, list) ->
            val blocked = list.count { ContentFilter.blocked(it) }
            if (blocked == 0) return@forEach
            val (returned, totalBlocked) = store.record(sourceId, list.size, blocked, now)
            if (!SourceContentPolicy.shouldTakeOffline(returned, totalBlocked)) return@forEach
            val source = list.first().source
            if (!source.enabled) {
                store.markOffline(sourceId, SourceContentPolicy.REASON, now)
                return@forEach
            }
            sourceStore.setEnabled(sourceId, false)
            store.markOffline(sourceId, SourceContentPolicy.REASON, now)
            taken += source.name
        }
        return taken
    }
}
