package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext

/**
 * Extracteur vidmoly (.net/.org/.me/.to…) - port de extractVidmoly (Movix).
 *
 * Le lecteur est un jwplayer dont la source est en clair :
 * `sources: [{ file: 'https://…/master.m3u8?t=…' }]`. Le jeton du master est
 * lié à l'embed, et le CDN veut le Referer du domaine **servi** (vidmoly change
 * de TLD en cours de route), d'où l'URL finale de la réponse.
 *
 * Une source `.mpd` (DASH) est écartée : mieux vaut un échec net qu'une URL
 * que les lecteurs ne savent pas lire (même choix que Movix).
 */
class VidmolyExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "vidmoly"

    override fun canHandle(url: String): Boolean = HOST.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        runCatching {
            val origin = originOf(link.url, "")
            val resp = http.fetch(
                HttpRequest(
                    url = link.url,
                    headers = mapOf(
                        "Accept" to "text/html,*/*",
                        "Referer" to "$origin/",
                        "User-Agent" to Ua.BROWSER,
                    ),
                ),
            )?.takeIf { it.isSuccessful } ?: return@runCatching null
            val html = resp.body ?: return@runCatching null

            // Seule la configuration du lecteur fait foi : un .m3u8 qui traîne
            // ailleurs dans la page (régie, leurre) n'est jamais une source.
            val src = SOURCE_CONFIG.find(html)?.groupValues?.get(1)
                ?.takeIf { it.startsWith("http") && !it.substringBefore('?').endsWith(".mpd") }
                ?.takeUnless(PackedJs::isDecoy)
                ?: return@runCatching null

            val served = originOf(resp.url, origin)
            PlayableStream(
                url = src,
                format = if (src.substringBefore('?').endsWith(".mp4")) StreamFormat.MP4 else StreamFormat.HLS,
                headers = mapOf("Referer" to "$served/", "User-Agent" to Ua.BROWSER),
                language = link.language,
            )
        }.getOrNull()
    }

    companion object {
        private val HOST = Regex("""^https?://(?:[^/]*\.)?vidmoly\.""", RegexOption.IGNORE_CASE)
        /**
         * La seule forme admise : `sources: [{ file: '…' }]` du lecteur. Les replis
         * « premier .m3u8 de la page » ont été retirés : ils rendaient un leurre
         * publicitaire comme une vraie source (voir CLAUDE.md, gotcha fsvid/vidzy).
         */
        private val SOURCE_CONFIG =
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    }
}
