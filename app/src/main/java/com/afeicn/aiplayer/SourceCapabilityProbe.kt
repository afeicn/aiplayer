package com.afeicn.aiplayer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** 搜索之外的端到端能力探查结果。*/
data class DownloadCapabilityResult(
    val episodeCount: Int = 0,
    val streamUrl: String = "",
    val isHls: Boolean = false,
    val mediaReachable: Boolean = false,
    val detail: String = ""
)

/** 新订阅源统一走「搜索 → 详情 → 集数 → 播放地址 → 媒体请求」探查。 */
object SourceCapabilityProbe {

    suspend fun probe(
        context: Context,
        source: OnlineVideoSource,
        search: SourceProbeOutcome,
        fetcher: PageFetcher = defaultPageFetcher(context),
        ai: DeepSeekClient? = null,
        onEvent: ((ProbeEvent) -> Unit)? = null
    ): DownloadCapabilityResult = withContext(Dispatchers.IO) {
        if (!search.success || search.items.isEmpty()) {
            return@withContext DownloadCapabilityResult(detail = "搜索入口没有返回可供继续探查的影片")
        }

        var fetched: DetailFetch? = null
        var detailReferer = ""
        for (candidate in search.items.take(3)) {
            onEvent?.invoke(ProbeEvent("探查「${candidate.title}」详情页…", ProbeStepStatus.RUNNING))
            val detail = runCatching {
                SubscriptionPipeline.fetchEpisodesWithFallback(candidate.url, candidate.title, source, fetcher, ai)
            }.getOrNull()
            if (detail?.page != null && detail.episodes.isNotEmpty()) {
                fetched = detail
                detailReferer = candidate.url
                break
            }
            onEvent?.invoke(ProbeEvent("该详情页没有识别到集数，继续试下一条", ProbeStepStatus.FAIL))
        }
        val details = fetched
        if (details == null || details.page == null || details.episodes.isEmpty()) {
            onEvent?.invoke(ProbeEvent("详情页已抓取，但没有识别到集数", ProbeStepStatus.FAIL))
            return@withContext DownloadCapabilityResult(detail = "详情页没有可解析的集数")
        }
        val episodes = details.episodes
        onEvent?.invoke(ProbeEvent("识别到 ${episodes.size} 集${if (details.aiAssisted) "（AI 辅助）" else ""}", ProbeStepStatus.OK))

        val episode = episodes.first()
        onEvent?.invoke(ProbeEvent("解析第${episode.index}集播放地址…", ProbeStepStatus.RUNNING))
        val streamResult = resolveWebLink(episode.url, context) { hint ->
            onEvent?.invoke(ProbeEvent(hint, ProbeStepStatus.RUNNING))
        }
        val resolvedStream = (streamResult as? WebLinkResult.Success)?.stream
        if (resolvedStream == null) {
            val failure = streamResult as? WebLinkResult.Failure
            val detail = failure?.message ?: "播放地址解析失败"
            onEvent?.invoke(ProbeEvent(detail, ProbeStepStatus.FAIL))
            return@withContext DownloadCapabilityResult(episodes.size, detail = detail)
        }
        val hasReferer = resolvedStream.headers.keys.any { it.equals("Referer", ignoreCase = true) }
        val stream = if (hasReferer) resolvedStream else resolvedStream.copy(
            headers = buildRequestHeaders(referer = source.referer.ifBlank { detailReferer }, userAgent = DEFAULT_DESKTOP_UA, extra = resolvedStream.headers)
        )
        onEvent?.invoke(ProbeEvent("已解析到播放地址（${stream.extension.ifBlank { "媒体流" }}）", ProbeStepStatus.OK))

        onEvent?.invoke(ProbeEvent("检查播放清单、加密密钥和首个媒体片段…", ProbeStepStatus.RUNNING))
        val media = MediaReachabilityProbe.inspect(stream)
        onEvent?.invoke(ProbeEvent(media.detail, if (media.reachable) ProbeStepStatus.OK else ProbeStepStatus.FAIL))
        DownloadCapabilityResult(
            episodeCount = episodes.size,
            streamUrl = stream.url,
            isHls = media.isHls,
            mediaReachable = media.reachable,
            detail = media.detail
        )
    }
}

private data class MediaReachability(
    val reachable: Boolean,
    val isHls: Boolean,
    val detail: String
)

/** 小范围 GET 探查媒体端点，不下载完整视频。 */
private object MediaReachabilityProbe {
    private data class Response(val status: Int, val body: ByteArray)

    fun inspect(stream: NetworkStream): MediaReachability = runCatching {
        if (stream.isHls) inspectHls(stream)
        else inspectDirectMedia(stream)
    }.getOrElse { e ->
        MediaReachability(false, stream.isHls, "媒体请求失败：${e.message ?: "网络异常"}")
    }

    private fun inspectHls(stream: NetworkStream): MediaReachability {
        var playlistUrl = stream.url
        var playlist = read(playlistUrl, stream.headers, maxBytes = 1_000_000)
        if (playlist.status !in 200..299) return failed(true, "播放清单返回 HTTP ${playlist.status}")
        var text = playlist.body.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        if (!text.trimStart().startsWith("#EXTM3U")) return failed(true, "播放地址响应不是 HLS 播放清单")
        val keyResources = HlsPlaylist.encryptionKeys(text, playlistUrl).toMutableList()

        if (HlsPlaylist.isMaster(text)) {
            playlistUrl = HlsPlaylist.bestVariantUri(text, playlistUrl)
                ?: return failed(true, "主播放清单没有可用清晰度")
            playlist = read(playlistUrl, stream.headers, maxBytes = 1_000_000)
            if (playlist.status !in 200..299) return failed(true, "媒体播放清单返回 HTTP ${playlist.status}")
            text = playlist.body.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            keyResources += HlsPlaylist.encryptionKeys(text, playlistUrl)
        }
        if (!text.trimStart().startsWith("#EXTM3U")) return failed(true, "媒体播放清单格式无法识别")

        val segments = HlsPlaylist.segments(text, playlistUrl)
        if (segments.isEmpty()) return failed(true, "媒体播放清单里没有分片")

        val keys = keyResources.filter { it.method != "NONE" }
        val remoteKeys = keys.mapNotNull { it.uri?.takeIf(::isHttpUrl) }.distinct().take(3)
        val inlineKeyAvailable = keys.any { it.uri?.startsWith("data:", true) == true }
        val keyAccessible = if (keys.isEmpty()) null else {
            (remoteKeys.isNotEmpty() || inlineKeyAvailable) && remoteKeys.all { keyUrl ->
                val response = read(keyUrl, stream.headers, maxBytes = 64)
                response.status in 200..299 && response.body.isNotEmpty()
            }
        }

        val sample = read(segments.first().uri, stream.headers, maxBytes = 1024, range = "bytes=0-1023")
        val segmentAccessible = sample.status in 200..299 && sample.body.isNotEmpty()
        val reachable = segmentAccessible && keyAccessible != false
        val detail = when {
            !segmentAccessible -> "HLS 播放清单可读，首个媒体片段请求失败（HTTP ${sample.status}）"
            keyAccessible == false -> "HLS 清单与媒体片段可读，加密密钥请求失败"
            keyAccessible == true -> "HLS 清单、加密密钥和首个媒体片段均可读"
            else -> "HLS 清单和首个媒体片段均可读"
        }
        return MediaReachability(reachable, true, detail)
    }

    private fun inspectDirectMedia(stream: NetworkStream): MediaReachability {
        val response = read(stream.url, stream.headers, maxBytes = 1024, range = "bytes=0-1023")
        val reachable = response.status in 200..299 && response.body.isNotEmpty()
        val detail = if (reachable) "媒体地址可读，首段数据请求成功" else "媒体地址返回 HTTP ${response.status}"
        return MediaReachability(reachable, false, detail)
    }

    private fun read(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
        range: String? = null
    ): Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "*/*")
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) connection.setRequestProperty(name, value)
            }
            if (range != null) connection.setRequestProperty("Range", range)
            val status = connection.responseCode
            val input = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = input?.use { source ->
                val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
                val buffer = ByteArray(4096)
                while (out.size() < maxBytes) {
                    val read = source.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            } ?: byteArrayOf()
            return Response(status, bytes)
        } finally {
            connection.disconnect()
        }
    }

    private fun isHttpUrl(url: String): Boolean = url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun failed(isHls: Boolean, detail: String) = MediaReachability(false, isHls, detail)
}
