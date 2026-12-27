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
 * Extracteur uqload (même format que celui relevé pour fsvid et vidzy).
 *
 * Ce que gère cette version : alias multi-TLD bornés (uqload.vc/.cx/.is), extraction
 * **HLS** (master.m3u8) en plus du MP4, dé-package Dean Edwards, et en-têtes
 * Referer/Origin alignés sur le domaine réel du lien.
 */
class UqloadExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "uqload"

    override fun canHandle(url: String): Boolean = url.contains("uqload", ignoreCase = true)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        val validated = normalizeEmbedUrl(link.url) ?: return@withContext null
        val origin = siteOrigin(validated) ?: return@withContext null
        // On tente l'URL embed puis sa variante sans `/embed-` (page directe). C'est
        // la vidéo trouvée qui arrête la recherche, pas la page reçue : un embed que
        // son auteur réserve à certains sites répond 200 avec « Video embed
        // restricted for this domain » (27/12/2026), et la page directe, publique,
        // n'était alors jamais lue.
        val candidates = listOf(validated, validated.replace("/embed-", "/"))

        val media = candidates.firstNotNullOfOrNull { url ->
            val html = http.getBody(
                url,
                mapOf(
                    "User-Agent" to Ua.BROWSER,
                    "Accept" to "text/html,*/*",
                    "Referer" to "$origin/",
                    "Origin" to origin,
                ),
            ) ?: return@firstNotNullOfOrNull null
            // Deux formulations de fichier supprimé : l'ancienne, et celle que sert
            // l'alias .cx depuis le 08/12/2026 (« …as it expired or has been deleted »).
            if (SUPPRIME.any { it in html }) return@withContext null
            extractMediaUrl(html)
        } ?: return@withContext null
        val isHls = media.contains(".m3u8", ignoreCase = true)

        PlayableStream(
            url = media,
            format = if (isHls) StreamFormat.HLS else StreamFormat.MP4,
            headers = mapOf(
                "Referer" to "$origin/",
                "Origin" to origin,
                "User-Agent" to Ua.BROWSER,
            ),
            language = link.language,
        )
    }

    /** Normalise en `https://<host>/embed-<id>.html`, ou null si domaine non autorisé. */
    private fun normalizeEmbedUrl(raw: String): String? {
        val url = raw.trim()
        val host = hostOf(url) ?: return null
        if (rootOf(host) == null) return null
        val last = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        val id = last.replace(EMBED_PREFIX, "").replace(HTML_SUFFIX, "")
        if (!VIDEO_ID.matches(id)) return null
        return "https://$host/embed-$id.html"
    }

    private fun siteOrigin(url: String): String? = rootOf(hostOf(url))?.let { "https://$it" }

    /** Collecte les URLs uqload (HTML brut + script dé-packé) et privilégie le HLS. */
    private fun extractMediaUrl(html: String): String? {
        val candidates = mutableListOf<String>()
        collectUrls(html, candidates)
        PackedJs.unpackHtml(html)?.let { collectUrls(it, candidates) }
        for (pat in MEDIA_PRIORITY) {
            candidates.firstOrNull { pat.containsMatchIn(it) }?.let { return it }
        }
        return null
    }

    private fun collectUrls(text: String, out: MutableList<String>) {
        val norm = text.replace("""\/""", "/")
        for (m in HTTPS_URL.findAll(norm)) {
            val c = m.value.trimEnd(')', ',', ';')
            if (rootOf(hostOf(c)) != null) out.add(c)
        }
    }

    private fun hostOf(url: String): String? =
        HOST.find(url)?.groupValues?.get(1)?.lowercase()?.trimEnd('.')

    /**
     * Domaine enregistrable `uqload.<tld>` d'un hôte, ou null. Le TLD est une liste
     * fermée (voir [ROOT]) : un alias inconnu n'est ni lu ni suivi, même s'il porte
     * le nom. `strm8.uqload.vc` relève de `uqload.vc`.
     */
    private fun rootOf(host: String?): String? =
        host?.let { ROOT.find(it)?.groupValues?.get(1)?.lowercase() }

    companion object {
        /**
         * Alias uqload connus : `vc` (principal, relevé le 08/12/2026) plus tous les anciens
         * (`is`, `bz`, `cx`, `com`, `net`, `org`, `to`, `io`, `co`). Les liens d'embed d'un
         * alias ancien restent valables des jours et sont re-résolus à la reprise d'un
         * téléchargement : un alias ne se retire que prouvé mort au réseau. Liste fermée :
         * `uqload.evil` ou `evil-uqload.vc` sont refusés.
         */
        private val ROOT = Regex(
            """(?:^|\.)(uqload\.(?:vc|is|bz|cx|com|net|org|to|io|co))$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Marqueurs d'un fichier supprimé ou expiré. Constaté le 08/12/2026 : l'alias
         * `uqload.cx` répond 301 vers `uqload.vc`, dont la page dit « File is no
         * longer available as it expired or has been deleted » : un lien mort, pas
         * un format nouveau. Le lien est alors rendu null sans chercher de média.
         */
        private val SUPPRIME = listOf("File was deleted", "File is no longer available")
        private val HOST = Regex("""^https://([^/:]+)""", RegexOption.IGNORE_CASE)
        private val EMBED_PREFIX = Regex("""^embed-""", RegexOption.IGNORE_CASE)
        private val HTML_SUFFIX = Regex("""\.html$""", RegexOption.IGNORE_CASE)
        private val VIDEO_ID = Regex("""^[a-z0-9_-]+$""", RegexOption.IGNORE_CASE)
        private val HTTPS_URL = Regex("""https://[^\s"'\\<>]+""", RegexOption.IGNORE_CASE)
        private val MEDIA_PRIORITY = listOf(
            Regex("""/master\.m3u8([?#]|$)""", RegexOption.IGNORE_CASE),
            Regex("""\.m3u8([?#]|$)""", RegexOption.IGNORE_CASE),
            Regex("""/v\.mp4([?#]|$)""", RegexOption.IGNORE_CASE),
        )
    }
}
