package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.getBody
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext

/**
 * Extracteur vidzy.org — même packer que fsvid (port de vidzy_extract_handler).
 *
 * `vidzy.org` répondait 522 le 19/11/2026 ; il est revenu (relevé du 01/12). Depuis, le
 * CDN exige la clé de passage et `Accept-Language` : voir [FsvidGate].
 */
class VidzyExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "vidzy"

    override fun canHandle(url: String): Boolean = url.contains("vidzy", ignoreCase = true)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        val origin = originOf(link.url, "https://vidzy.org")

        runCatching {
            val html = http.getBody(
                link.url,
                mapOf(
                    "User-Agent" to Ua.BROWSER,
                    "Referer" to "$origin/",
                    "Accept" to "text/html,*/*",
                    "Accept-Language" to FsvidGate.STREAM_ACCEPT_LANGUAGE,
                ),
            ) ?: return@runCatching null
            val m3u8 = PackedJs.findM3u8(html, link.url) ?: return@runCatching null
            // Porte exigée par la page mais muette : null, pas un master sans clé (cf. FsvidGate).
            val playable = FsvidGate.playableMaster(http, html, m3u8, preferVidzy = true) ?: return@runCatching null
            PlayableStream(
                url = playable,
                format = StreamFormat.HLS,
                headers = mapOf(
                    "Referer" to "$origin/",
                    "Origin" to origin,
                    "User-Agent" to Ua.BROWSER,
                    "Accept-Language" to FsvidGate.STREAM_ACCEPT_LANGUAGE,
                ),
                language = link.language,
            )
        }.getOrNull()
    }
}
