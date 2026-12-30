package com.afeicn.aiplayer

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.net.URLEncoder

/** Kubb's search API returns the episode playlist with each result, while the HTML page is a JS shell. */
object KubbVideoAdapter {
    private const val API_HOST = "https://rankv21.kubb.tv"
    private const val SEARCH_PATH = "/v3/list/briefsearch"
    const val PROBE_KEYWORD = "报告山长，有怪物！"

    fun supports(url: String): Boolean = runCatching {
        URL(url).host.lowercase().let { it == "kubb.tv" || it.endsWith(".kubb.tv") }
    }.getOrDefault(false)

    fun searchRule(): SearchRule = SearchRule(
        kind = SearchRuleKind.CUSTOM,
        method = SearchMethod.POST,
        urlTemplate = "$API_HOST$SEARCH_PATH?tags={kw}&orderby=4&page=1&size=36&desc=1&isserial=-1&v=1",
        keywordParam = "tags",
        resultParser = "kubb"
    )

    /** Uses a public title search to read the playlist; playback URLs remain ordinary Kubb page URLs. */
    fun fetchEpisodes(title: String, detailUrl: String): List<EpisodeLink> {
        val cleanedTitle = MediaTitle.clean(title)
        val slug = runCatching { URL(detailUrl).path.trimEnd('/').substringAfterLast('/') }.getOrDefault("")
        if (cleanedTitle.isBlank() || !slug.matches(Regex("[A-Za-z0-9]{10,24}"))) return emptyList()

        val rule = searchRule()
        val encoded = URLEncoder.encode(cleanedTitle, "UTF-8")
        val request = SearchHttpRequest(
            url = SearchRuleDetector.substituteTemplate(rule.urlTemplate, detailUrl.substringBefore("/play/"), cleanedTitle),
            method = rule.method.name,
            body = "${rule.keywordParam}=$encoded",
            contentType = "application/x-www-form-urlencoded; charset=UTF-8",
            referer = detailUrl
        )
        val response = runCatching { HttpSearchTransport().execute(request) }.getOrNull()
            ?: return emptyList()
        if (response.status !in 200..299 || response.body.isBlank()) return emptyList()

        val root = runCatching { JSONTokener(response.body.trim()).nextValue() as? JSONObject }.getOrNull()
            ?: return emptyList()
        val results = collectResults(root)
        val selected = results.firstOrNull { it.optString("contxt") == slug }
            ?: results.firstOrNull { MediaTitle.clean(it.optString("title")).equals(cleanedTitle, ignoreCase = true) }
            ?: return emptyList()
        val playlist = selected.optJSONObject("languagesPlayList")?.optJSONArray("playList") ?: return emptyList()
        val base = detailUrl.substringBefore("/play/").trimEnd('/')
        return playlist.toEpisodeLinks(base, slug)
    }

    private fun collectResults(root: JSONObject): List<JSONObject> {
        val data = root.optJSONObject("data") ?: return emptyList()
        val infos = data.optJSONArray("info") ?: JSONArray()
        return buildList {
            for (i in 0 until infos.length()) {
                val info = infos.optJSONObject(i) ?: continue
                val items = info.optJSONArray("result") ?: continue
                for (j in 0 until items.length()) items.optJSONObject(j)?.let(::add)
            }
        }
    }

    private fun JSONArray.toEpisodeLinks(base: String, slug: String): List<EpisodeLink> = buildList {
        for (i in 0 until length()) {
            val item = optJSONObject(i) ?: continue
            val key = item.optString("key").trim()
            if (key.isBlank()) continue
            val name = item.optString("name").trim().ifBlank { "%02d".format(i + 1) }
            add(EpisodeLink(i + 1, name, "$base/play/$slug?id=${URLEncoder.encode(key, "UTF-8")}"))
        }
    }
}
