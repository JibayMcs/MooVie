package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor

/**
 * Extracteur LuluStream (luluvdo.com, luluvid.com…).
 *
 * L'hébergeur le plus présent après Voe sur les sites FR : 12 embeds sur les 109
 * relevés en échantillonnant 10 films chez cinestream. La page d'embed contient
 * un `jwplayer(...).setup({sources:[{file:"…master.m3u8?t=…"}]})` empaqueté au
 * packer « Dean Edwards » — le même que fsvid/vidzy, donc [PackedJs] le traite
 * déjà sans rien ajouter.
 *
 * La m3u8 porte un jeton horodaté (`t`, `s`, `e`) : elle expire, d'où la
 * résolution au moment de lire et non au moment de lister.
 */
class LuluExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "lulustream"

    // Familles de domaines observées. Volontairement large : LuluStream tourne
    // ses TLD (luluvdo.com, luluvid.com, lulustream.com…) sans changer de format.
    private val hostPattern = Regex("""luluvdo|luluvid|lulustream|lulu\.st|lplaygo""", RegexOption.IGNORE_CASE)

    override fun canHandle(url: String): Boolean = hostPattern.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? {
        for (url in candidates(link.url)) {
            val origin = originOf(url, "https://lulustream.com")
            val page = runCatching {
                http.fetch(
                    HttpRequest(
                        url = url,
                        headers = mapOf(
                            "User-Agent" to Ua.BROWSER,
                            "Referer" to "$origin/",
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        ),
                    ),
                )
            }.getOrNull()?.takeIf { it.isSuccessful }
            val html = page?.body ?: continue
            val m3u8 = PackedJs.findM3u8(html, page.url) ?: continue
            // Referer sur le domaine réellement servi (après redirection).
            val served = originOf(page.url, origin)
            return PlayableStream(
                url = m3u8,
                format = StreamFormat.HLS,
                headers = mapOf("Referer" to "$served/", "User-Agent" to Ua.BROWSER),
                language = link.language,
            )
        }
        return null
    }

    companion object {
        /**
         * Miroirs vivants, relevés le 19/11/2026. `luluvdo.com` et `luluvid.com`
         * n'existent plus en DNS (NXDOMAIN) alors que les catalogues les servent
         * encore : le chemin `/e/<id>` est resté valable sur `lulustream.com`, qui
         * redirige vers `lplaygo.com`. Le CDN, lui, n'exige aucun Referer.
         */
        internal val MIRRORS = listOf("https://lulustream.com", "https://lplaygo.com")

        /** Domaine du lien d'abord s'il est un miroir connu, sinon les miroirs, puis le lien tel quel. */
        internal fun candidates(url: String): List<String> {
            val origin = originOf(url, "")
            if (origin.isEmpty()) return listOf(url)
            val rest = url.removePrefix(origin)
            val alive = MIRRORS.map { it + rest }
            return if (origin in MIRRORS) alive else alive + url
        }
    }
}
