package com.afeicn.aiplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一条改名记录：原文件名 → 新文件名 → 剧名 → 季集号 → 来源，一次记全。
 *
 * 缓存里没有单文件可改名（见 [EpisodeTitleRules] 的说明），记的是下载记录层面的改名，
 * 用 [id]（SHA-256(url)）定位到具体那条记录。
 *
 * @param batchId 同一批（一次下载收尾攒出来的那一波）共用一个 id，撤销按批整批还原
 * @param fromAi 这一条的剧名/集号是模型给的（规则认不出才调模型，核对兜底效果时用它）
 */
data class EpisodeRename(
    val id: String,
    val batchId: String,
    val oldTitle: String,
    val newTitle: String,
    val oldEpisodeName: String,
    val newEpisodeName: String,
    val oldFileName: String,
    val newFileName: String,
    val folder: String,
    val season: Int,
    val episode: Int,
    val sourceName: String,
    val at: Long,
    val fromAi: Boolean
)

/**
 * 改名台账（SharedPreferences + JSON）。存在只为两件事：
 *  1. 回溯：改名前后对照随时能查，出问题能定位是哪一批、哪一条、名字是从规则还是模型来的；
 *  2. 撤销：按 [EpisodeRename.batchId] 整批还原。
 *
 * 只记账，不改数据：写入时机是 [OfflineStore] 已经落盘之后，台账里不会出现库里没有的条目。
 * 只留最近 [MAX_ENTRIES] 条（一部剧几十条，600 条够回溯最近十几批，也不会把 prefs 撑大）。
 */
class EpisodeRenameStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("episode_rename", Context.MODE_PRIVATE)

    fun all(): List<EpisodeRename> =
        prefs.getString(KEY, null)?.let { EpisodeRenameCodec.decode(it) } ?: emptyList()

    @Synchronized
    fun append(entries: List<EpisodeRename>) {
        if (entries.isEmpty()) return
        val merged = all() + entries
        prefs.edit()
            .putString(KEY, EpisodeRenameCodec.encode(merged.takeLast(MAX_ENTRIES)))
            .apply()
    }

    fun entriesOf(batchId: String): List<EpisodeRename> =
        all().filter { it.batchId == batchId }

    /** 撤销成功后把这一批从台账里摘掉（台账只记「还生效着」的改名）。 */
    @Synchronized
    fun removeBatch(batchId: String) {
        val rest = all().filterNot { it.batchId == batchId }
        prefs.edit().let { editor ->
            if (rest.isEmpty()) editor.remove(KEY) else editor.putString(KEY, EpisodeRenameCodec.encode(rest))
        }.apply()
    }

    private companion object {
        const val KEY = "log_v1"
        const val MAX_ENTRIES = 600
    }
}

/** [EpisodeRename] 的 JSON 编解码（纯函数，方便纯 JVM 单测；单条坏了只丢那一条）。 */
object EpisodeRenameCodec {

    fun encode(entries: List<EpisodeRename>): String {
        val array = JSONArray()
        entries.forEach { entry -> array.put(encodeEntry(entry)) }
        return array.toString()
    }

    fun encodeEntry(entry: EpisodeRename): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("batchId", entry.batchId)
        put("oldTitle", entry.oldTitle)
        put("newTitle", entry.newTitle)
        put("oldEpisodeName", entry.oldEpisodeName)
        put("newEpisodeName", entry.newEpisodeName)
        put("oldFileName", entry.oldFileName)
        put("newFileName", entry.newFileName)
        put("folder", entry.folder)
        put("season", entry.season)
        put("episode", entry.episode)
        put("sourceName", entry.sourceName)
        put("at", entry.at)
        put("fromAi", entry.fromAi)
    }

    fun decode(raw: String): List<EpisodeRename> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: continue
                if (obj.optString("id").isNotBlank()) add(decodeEntry(obj))
            }
        }
    }.getOrDefault(emptyList())

    fun decodeEntry(obj: JSONObject): EpisodeRename = EpisodeRename(
        id = obj.optString("id"),
        batchId = obj.optString("batchId"),
        oldTitle = obj.optString("oldTitle"),
        newTitle = obj.optString("newTitle"),
        oldEpisodeName = obj.optString("oldEpisodeName"),
        newEpisodeName = obj.optString("newEpisodeName"),
        oldFileName = obj.optString("oldFileName"),
        newFileName = obj.optString("newFileName"),
        folder = obj.optString("folder"),
        season = obj.optInt("season"),
        episode = obj.optInt("episode"),
        sourceName = obj.optString("sourceName"),
        at = obj.optLong("at"),
        fromAi = obj.optBoolean("fromAi")
    )
}
