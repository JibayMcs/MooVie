package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import fr.moovie.tv.shared.maintenantMs
import kotlinx.coroutines.withContext

/**
 * Extracteur DoodStream (dood.* / d000d.com…) — port de doodstream_extract_handler
 * (API/proxiesembed/server.py). Récupère la page d'embed, extrait le lien
 * `/pass_md5/…/token`, appelle ce endpoint pour obtenir l'URL de base, puis
 * construit l'URL finale du mp4 (base + 10 chars aléatoires + token + expiry).
 */
class DoodStreamExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "dood"

    override fun canHandle(url: String): Boolean {
        val host = HOST.find(url)?.groupValues?.get(1) ?: return false
        // Veev partage doods.to avec la nébuleuse mais parle un autre protocole.
        if (NOT_DOOD.containsMatchIn(host)) return false
        return DOOD_HOST.matches(host)
    }

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        runCatching {
            val ua = Ua.BROWSER
            val origin = ORIGIN.find(link.url)?.groupValues?.get(1) ?: return@runCatching null

            // Le Referer suit le domaine servi : DoodStream le compare à son miroir.
            val resp = http.fetch(HttpRequest(link.url, headers = mapOf("User-Agent" to ua, "Referer" to "$origin/")))
                ?.takeIf { it.isSuccessful } ?: return@runCatching null
            var html = resp.body.orEmpty()
            var playerUrl = resp.url.ifBlank { link.url }

            // Un lien `/d/<id>` rend une coquille dont l'iframe porte le vrai lecteur.
            if (!MAKEPLAY.containsMatchIn(html) && !PASS_MD5.containsMatchIn(html)) {
                val iframe = IFRAME.find(html)?.groupValues?.get(1)
                val next = iframe?.let { resolve(playerUrl, it) }
                    ?: if ("/d/" in playerUrl) playerUrl.replace("/d/", "/e/") else null
                if (next != null && next != playerUrl) {
                    http.fetch(HttpRequest(next, headers = mapOf("User-Agent" to ua, "Referer" to playerUrl)))
                        ?.takeIf { it.isSuccessful }
                        ?.let { html = it.body.orEmpty(); playerUrl = it.url.ifBlank { next } }
                }
            }

            // Page « not found » ou fichier supprimé : aucun chemin pass_md5.
            val passPath = PASS_MD5.find(html)?.value
                ?: MAKEPLAY.find(html)?.groupValues?.get(1)
                ?: return@runCatching null
            val domain = ORIGIN.find(playerUrl)?.groupValues?.get(1) ?: origin
            val token = TOKEN.find(html)?.groupValues?.get(1)
                ?: passPath.trimEnd('/').substringAfterLast('/')

            val passUrl = if (passPath.startsWith("http")) passPath else "$domain$passPath"
            val base = http.fetch(HttpRequest(passUrl, headers = mapOf("User-Agent" to ua, "Referer" to playerUrl)))
                ?.takeIf { it.isSuccessful }?.body?.trim().orEmpty()
            if (!base.startsWith("http")) return@runCatching null

            // Les fichiers R2 reviennent déjà signés : y ajouter suffixe et jeton les casse.
            val videoUrl = if ("cloudflarestorage." in base) base else {
                val rnd = (1..10).map { ALPHANUM.random() }.joinToString("")
                "$base$rnd?token=$token&expiry=${maintenantMs()}"
            }

            PlayableStream(
                url = videoUrl,
                format = StreamFormat.MP4,
                headers = mapOf("Referer" to "$domain/", "User-Agent" to ua),
                language = link.language,
            )
        }.getOrNull()
    }

    private fun resolve(base: String, ref: String): String? = when {
        ref.startsWith("http") -> ref
        ref.startsWith("//") -> "https:$ref"
        ref.startsWith("/") -> ORIGIN.find(base)?.groupValues?.get(1)?.let { it + ref }
        else -> null
    }

    companion object {
        /**
         * DoodStream sert aussi ses embeds depuis des domaines qui ne portent pas
         * son nom. `playmogo.com` et `dsvplay.com` (qui y redirige) rendent une
         * page titrée « … - DoodStream » : sans eux dans ce motif, 11 des 109
         * embeds relevés restaient sans extracteur alors que le code existait.
         *
         * Ces deux-là répondent 403 à curl mais 200 à notre client : leur absence
         * n'était pas un blocage anti-bot, seulement un domaine non reconnu.
         *
         * Leur CDN a longtemps été un `cloudatacdn.com` **parqué** qui servait
         * une page d'annonces : l'extraction aboutissait et rien ne se lisait,
         * sans que ce soit un bug d'ici. **Ce n'est plus le cas** — mesuré le
         * 11/09/2026, `playmogo` rend 3 liens sur 3 résolus et jouables. Les
         * motifs sont donc restés en place et ça a bien reparti tout seul.
         *
         * Ce qui échoue encore sous l'étiquette `dood` n'est pas la plateforme
         * mais le **fichier** : la page répond 200 avec un titre
         * « Video not found | DoodStream ». C'est de la pourriture de catalogue
         * — cinestream et wiflix gardent des identifiants morts — et la sonde de
         * jouabilité l'écarte proprement. Rien à corriger ici ; ne pas relire
         * cette absence comme une panne d'extracteur.
         */
        // Liste de Movix (DOODSTREAM_DOMAIN_PATTERN / embedExtraction.js), testée sur l'hôte seul.
        // Ancré sur l'hôte entier (sous-domaines permis) : sans cela « doooood » se
        // retrouvait au milieu de n'importe quel nom étranger. Le cœur « d, au moins deux
        // o ou 0, d » couvre dood, d0o0d, do0od, dooood sans revendiquer dd.com ni dds.net.
        private val DOOD_HOST = Regex(
            """(?:[^.]+\.)*(?:d[o0]{2,}ds?(?:tream|ter|cdn)?\.(?:com|to|so|sh|cx|la|ws|pm|wf|re|yt|li|work|stream|io|net|pro)""" +
                """|(?:d0{3,4}d|dooo+d|ds[2v](?:play|video))\.[a-z0-9]+|(?:my)?vid(?:pla?y|e0)\.(?:com|net)|vvide0\.com""" +
                """|all3do\.com|do7go\.com|doply\.net|d-s\.io|playmogo\.com|dood2)""",
            RegexOption.IGNORE_CASE,
        )
        private val NOT_DOOD = Regex("""veev|poophq|doods\.to""", RegexOption.IGNORE_CASE)
        private val HOST = Regex("""^https?://([^/:?#]+)""", RegexOption.IGNORE_CASE)
        private val ORIGIN = Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE)
        private val PASS_MD5 = Regex("""/pass_md5/[\w-]+/([\w-]+)""")
        private val MAKEPLAY = Regex("""dsplayer\.hotkeys[^']+'(/[^']+)'""")
        private val TOKEN = Regex("""[?&]token=([\w-]+)""")
        private val IFRAME = Regex("""<iframe[^>]*\ssrc="([^"]+)"""", RegexOption.IGNORE_CASE)
        private val ALPHANUM = ('a'..'z') + ('A'..'Z') + ('0'..'9')
    }
}
