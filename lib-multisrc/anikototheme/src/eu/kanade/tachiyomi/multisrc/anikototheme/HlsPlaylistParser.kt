package eu.kanade.tachiyomi.multisrc.anikototheme

import java.net.URI
import java.util.Locale

internal data class VariantInfo(
    val url: String,
    val bandwidth: Int,
    val quality: String,
    val resolution: Int,
    val audioGroupId: String? = null,
    val subtitlesGroupId: String? = null,
)

internal data class AudioRenditionInfo(
    val url: String,
    val groupId: String,
    val name: String,
    val language: String,
    val isDefault: Boolean,
    val autoSelect: Boolean,
)

internal data class SubtitleRenditionInfo(
    val url: String,
    val groupId: String,
    val name: String,
    val language: String,
)

/**
 * Shared parser for HLS playlists.
 *
 * Both [AnikotoExtractor] (initial resolve) and [LocalProxyServer] (periodic re-mint of expiring
 * segment URLs, and master-level re-mint when the variant URL itself dies) turn playlist bodies
 * into structured data here instead of duplicating parsing logic.
 */
internal object HlsPlaylistParser {

    fun parseVariantSegments(text: String, variantUrl: String): List<LocalProxyServer.SegmentInfo> {
        val result = mutableListOf<LocalProxyServer.SegmentInfo>()
        var pendingDuration: Double? = null
        var pendingByteRange: String? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.substringAfter("#EXTINF:").substringBefore(",").trim().toDoubleOrNull() ?: 0.0
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    pendingByteRange = line.substringAfter("#EXT-X-BYTERANGE:").trim()
                }

                !line.startsWith("#") && pendingDuration != null -> {
                    val fullUrl = resolveUrl(variantUrl, line)
                    result.add(LocalProxyServer.SegmentInfo(fullUrl, pendingDuration, pendingByteRange))
                    pendingDuration = null
                    pendingByteRange = null
                }
            }
        }
        return result
    }

    fun parseInitMap(text: String, variantUrl: String): String? {
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-MAP:")) {
                val attrs = parseAttributes(line.substringAfter("#EXT-X-MAP:"))
                val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: continue
                return resolveUrl(variantUrl, uri)
            }
        }
        return null
    }

    fun parseMasterPlaylist(text: String, masterUrl: String): List<VariantInfo> {
        val result = mutableListOf<VariantInfo>()
        var pendingAttrs: Map<String, String>? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    pendingAttrs = parseAttributes(line.substringAfter("#EXT-X-STREAM-INF:"))
                }

                !line.startsWith("#") && pendingAttrs != null -> {
                    val attrs = pendingAttrs
                    pendingAttrs = null
                    val bandwidth = attrs["AVERAGE-BANDWIDTH"]?.toIntOrNull()?.takeIf { it > 0 }
                        ?: attrs["BANDWIDTH"]?.toIntOrNull()
                        ?: 0
                    val resolution = attrs["RESOLUTION"]
                        ?.substringAfter('x', "")
                        ?.toIntOrNull()
                        ?: 0
                    var quality = attrs["NAME"].orEmpty().trim()
                    if (quality.isBlank() || quality.equals("Unknown", ignoreCase = true)) {
                        quality = if (resolution > 0) "${resolution}p" else "Unknown"
                    }
                    result.add(
                        VariantInfo(
                            url = resolveUrl(masterUrl, line),
                            bandwidth = bandwidth,
                            quality = quality,
                            resolution = resolution,
                            audioGroupId = attrs["AUDIO"],
                            subtitlesGroupId = attrs["SUBTITLES"],
                        ),
                    )
                }
            }
        }
        return result
    }

    fun parseAudioRenditions(text: String, masterUrl: String): List<AudioRenditionInfo> {
        val result = mutableListOf<AudioRenditionInfo>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = parseAttributes(line.substringAfter("#EXT-X-MEDIA:"))
            if (!attrs["TYPE"].equals("AUDIO", ignoreCase = true)) continue
            val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: continue
            val groupId = attrs["GROUP-ID"].orEmpty()
            val name = attrs["NAME"]?.takeIf { it.isNotBlank() } ?: attrs["LANGUAGE"].orEmpty().ifBlank { "Audio" }
            val language = attrs["LANGUAGE"].orEmpty()
            result.add(
                AudioRenditionInfo(
                    url = resolveUrl(masterUrl, uri),
                    groupId = groupId,
                    name = name,
                    language = language,
                    isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
                    autoSelect = attrs["AUTOSELECT"].equals("YES", ignoreCase = true),
                ),
            )
        }
        return result
    }

    fun parseSubtitleRenditions(text: String, masterUrl: String): List<SubtitleRenditionInfo> {
        val result = mutableListOf<SubtitleRenditionInfo>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = parseAttributes(line.substringAfter("#EXT-X-MEDIA:"))
            if (!attrs["TYPE"].equals("SUBTITLES", ignoreCase = true)) continue
            val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: continue
            val groupId = attrs["GROUP-ID"].orEmpty()
            val name = attrs["NAME"]?.takeIf { it.isNotBlank() } ?: attrs["LANGUAGE"].orEmpty().ifBlank { "Subtitle" }
            val language = attrs["LANGUAGE"].orEmpty()
            result.add(
                SubtitleRenditionInfo(
                    url = resolveUrl(masterUrl, uri),
                    groupId = groupId,
                    name = name,
                    language = language,
                ),
            )
        }
        return result
    }

    fun resolveUrl(baseUrl: String, entry: String): String {
        val trimmed = entry.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return runCatching {
            URI(baseUrl).resolve(trimmed).toString()
        }.getOrElse {
            val basePrefix = baseUrl.substringBefore('?').substringBeforeLast('/')
            "$basePrefix/${trimmed.trimStart('/')}"
        }
    }

    internal fun parseAttributes(input: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var idx = 0
        val n = input.length
        while (idx < n) {
            while (idx < n && (input[idx] == ',' || input[idx].isWhitespace())) idx++
            if (idx >= n) break
            val eqIdx = input.indexOf('=', idx)
            if (eqIdx < 0) break
            val key = input.substring(idx, eqIdx).trim().uppercase(Locale.ROOT)
            idx = eqIdx + 1
            if (idx >= n) break
            val value = if (input[idx] == '"') {
                idx++
                val sb = StringBuilder()
                while (idx < n && input[idx] != '"') {
                    if (input[idx] == '\\' && idx + 1 < n) idx++
                    sb.append(input[idx])
                    idx++
                }
                if (idx < n && input[idx] == '"') idx++
                sb.toString()
            } else {
                val commaIdx = input.indexOf(',', idx)
                val end = if (commaIdx < 0) n else commaIdx
                val raw = input.substring(idx, end).trim()
                idx = end
                raw
            }
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }
}
