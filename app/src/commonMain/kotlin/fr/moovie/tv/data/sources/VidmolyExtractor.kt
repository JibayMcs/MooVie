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
 * Extracteur vidmoly (.net/.org/.me/.to/.biz…)
 *
 * Le lecteur est un jwplayer dont la source est en clair :
 * `sources: [{ file: 'https://…/master.m3u8?t=…' }]`. Le jeton du master est
 * lié à l'embed, et le CDN veut le Referer du domaine **servi** (vidmoly change
 * de TLD en cours de route), d'où l'URL finale de la réponse.
 *
 * Une source `.mpd` (DASH) est écartée : mieux vaut un échec net qu'une URL
 * que les lecteurs ne savent pas lire (même choix que pour les autres extracteurs).
 *
 * ## Chemins et alias (relevé du 09/12/2026)
 *
 * - `vidmoly.biz/embed-<id>.html` sert le lecteur pour les anciens identifiants.
 *   C'est le chemin **canonique** : il est tenté en premier, quel que soit l'alias
 *   d'origine. Lu en réel, son master, sa variante et un segment répondent 200.
 * - `vidmoly.me/embed-<id>.html` rebondit (302) sur `vidmoly.biz/embed-embed-<id>.html`,
 *   qui rebondit (301) sur `embed-embed.html` sans identifiant : 404. Suivre la
 *   chaîne ne mène donc nulle part, d'où le chemin canonique. Cause de la panne
 *   du 01/12 pour les liens `.me`.
 * - `vidmoly.net/embed-<id>.html` rebondit (301) sur `.biz/embed-<id>.html` : déjà couvert.
 * - Identifiants récents, absents de `.biz` (404) : `vidmoly.to/embed-<id>.html`
 *   rend une page d'attente `window.location.replace('…/e/<id>?ch=1&js=<jeton>&sid=…')`.
 *   C'est un contrôle qui exige l'exécution de JavaScript (jeton `js`, cookie de
 *   session). On ne l'exécute pas et on ne rejoue pas l'étape suivante : null.
 *   Contrôle d'accès, non contourné.
 */
class VidmolyExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "vidmoly"

    override fun canHandle(url: String): Boolean = HOST.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        runCatching {
            val canonique = identifiant(link.url)?.let { "https://$HOTE_CANONIQUE/embed-$it.html" }
            // Le chemin canonique d'abord ; l'URL d'origine ensuite, pour un hôte qui
            // ne l'a pas (cas improbable, mais sans coût : une requête de plus).
            listOfNotNull(canonique, link.url).distinct().firstNotNullOfOrNull { lire(it, link) }
        }.getOrNull()
    }

    private suspend fun lire(url: String, link: EmbedLink): PlayableStream? {
        val origine = originOf(url, "")
        val resp = http.fetch(
            HttpRequest(
                url = url,
                headers = mapOf(
                    "Accept" to "text/html,*/*",
                    "Referer" to "$origine/",
                    "User-Agent" to Ua.BROWSER,
                ),
            ),
        )?.takeIf { it.isSuccessful } ?: return null
        val html = resp.body ?: return null

        // Page d'attente : le flux n'est pas dans la page, et on ne la suit pas.
        if (PAGE_ATTENTE.containsMatchIn(html)) return null

        // Seule la configuration du lecteur fait foi : un .m3u8 qui traîne
        // ailleurs dans la page (régie, leurre) n'est jamais une source.
        val src = SOURCE_CONFIG.find(html)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") && !it.substringBefore('?').endsWith(".mpd") }
            ?.takeUnless(PackedJs::isDecoy)
            ?: return null

        val served = originOf(resp.url, origine)
        return PlayableStream(
            url = src,
            format = if (src.substringBefore('?').endsWith(".mp4")) StreamFormat.MP4 else StreamFormat.HLS,
            headers = mapOf("Referer" to "$served/", "User-Agent" to Ua.BROWSER),
            language = link.language,
        )
    }

    /** Identifiant de fichier vidmoly, dans `embed-<id>.html` ou `/e/<id>`. */
    private fun identifiant(url: String): String? =
        (ID_EMBED.find(url) ?: ID_E.find(url))?.groupValues?.get(1)

    companion object {
        private const val HOTE_CANONIQUE = "vidmoly.biz"

        /**
         * `voembed.net` est un miroir (relevé du 09/12/2026) : même identifiant,
         * même fichier servi par `vidmoly.biz`, même lecteur en clair.
         */
        private val HOST = Regex("""^https?://(?:[^/]*\.)?(?:vidmoly|voembed)\.""", RegexOption.IGNORE_CASE)

        /**
         * La seule forme admise : `sources: [{ file: '…' }]` du lecteur. Les replis
         * « premier .m3u8 de la page » ont été retirés : ils rendaient un leurre
         * publicitaire comme une vraie source (voir CLAUDE.md, gotcha fsvid/vidzy).
         */
        private val SOURCE_CONFIG =
            Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        /** Page d'attente qui redirige après un contrôle JavaScript (`ch=1&js=`). */
        private val PAGE_ATTENTE =
            Regex("""window\.location\.replace\(\s*['"][^'"]*\?ch=1&js=""", RegexOption.IGNORE_CASE)

        private val ID_EMBED = Regex("""/embed-([A-Za-z0-9]{6,20})\.html""", RegexOption.IGNORE_CASE)
        private val ID_E = Regex("""/e/([A-Za-z0-9]{6,20})(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
    }
}
