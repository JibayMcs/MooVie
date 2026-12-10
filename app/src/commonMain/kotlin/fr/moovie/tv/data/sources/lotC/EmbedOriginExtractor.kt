package fr.moovie.tv.data.sources.lotC

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.data.sources.PackedJs
import fr.moovie.tv.data.sources.Ua
import fr.moovie.tv.data.sources.originOf
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Extracteur embedorigin (`embedorigin.cc/e/<code>`, « Stream Origin ») - lu en réel
 * le 09/12/2026, sans contrôle d'accès.
 *
 * La page ne porte pas le flux dans son HTML visible. Elle embarque un JSON
 * `<script id="so-play" type="application/json">{"data": {…}}</script>` dont les champs
 * qui comptent sont :
 * - `hls` / `mp4` : le flux, quand la page le donne directement ;
 * - `ad` : un jeton de session publicitaire, et `file_code` : le code du fichier.
 *
 * Quand `hls` et `mp4` sont vides mais que `ad` est là, le lecteur attend le clic
 * sur Play, puis demande `/e/<file_code>?ad=<jeton>` et lit de nouveau `so-play`.
 * C'est cette requête, et elle seule, qu'on rejoue : le jeton vient de la page,
 * sans défi, sans cookie ni exécution de script. Aucune annonce n'est ouverte ;
 * les liens `ads` ne sont jamais suivis.
 *
 * Un `.m3u8` qui traîne ailleurs dans la page n'est jamais une source : seul le
 * JSON `so-play` fait foi, et un flux de leurre (`troll`) est écarté. Un champ
 * absent, mal formé ou hors forme attendue rend null.
 */
class EmbedOriginExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "embedorigin"

    override fun canHandle(url: String): Boolean = HOST.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        try {
            val premiere = lirePage(link.url)
            premiere?.let { flux(it.donnees, it.origine, link.language) ?: lireApresJeton(it, link) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** Deuxième temps, comme le clic sur Play : même page, avec le jeton `ad`. */
    private suspend fun lireApresJeton(page: Page, link: EmbedLink): PlayableStream? {
        // Le jeton ne repart que vers l'hôte du lien d'origine : une redirection vers
        // un autre domaine ne reçoit rien.
        val origineLien = originOf(link.url, "")
        if (origineLien.isEmpty() || !origineLien.equals(page.origine, ignoreCase = true)) return null
        val ad = texte(page.donnees, "ad")?.takeIf { JETON.matches(it) } ?: return null
        val code = texte(page.donnees, "file_code")?.takeIf { CODE.matches(it) } ?: return null
        val apres = lirePage("$origineLien/e/$code?ad=$ad") ?: return null
        return flux(apres.donnees, apres.origine, link.language)
    }

    private suspend fun lirePage(url: String): Page? {
        val origine = originOf(url, "")
        if (origine.isEmpty()) return null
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
        val json = SO_PLAY.find(html)?.groupValues?.get(1) ?: return null
        val donnees = runCatching { Json.parseToJsonElement(json) }.getOrNull()
            ?.let { (it as? JsonObject)?.get("data") as? JsonObject }
            ?: return null
        return Page(donnees, originOf(resp.url, origine))
    }

    private fun flux(donnees: JsonObject, origine: String, langue: String?): PlayableStream? {
        val hls = texte(donnees, "hls")?.takeIf { HTTPS.containsMatchIn(it) && !PackedJs.isDecoy(it) }
        val mp4 = texte(donnees, "mp4")?.takeIf { HTTPS.containsMatchIn(it) && !PackedJs.isDecoy(it) }
        val (url, format) = when {
            hls != null -> hls to StreamFormat.HLS
            mp4 != null -> mp4 to StreamFormat.MP4
            else -> return null
        }
        return PlayableStream(
            url = url,
            format = format,
            headers = mapOf("Referer" to "$origine/", "User-Agent" to Ua.BROWSER),
            language = langue,
        )
    }

    private fun texte(objet: JsonObject, cle: String): String? =
        (objet[cle] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private class Page(val donnees: JsonObject, val origine: String)

    companion object {
        private val HOST = Regex("""^https?://(?:[^/?#]*\.)?embedorigin\.[a-z]{2,}(?:[/:?#]|$)""", RegexOption.IGNORE_CASE)

        private val SO_PLAY = Regex("""<script id="so-play" type="application/json">([\s\S]*?)</script>""")

        /** Jeton `ad` : caractères sans besoin d'encodage dans une query. */
        private val JETON = Regex("""^[A-Za-z0-9._~=-]{8,512}$""")

        private val CODE = Regex("""^[A-Za-z0-9]{6,32}$""")

        private val HTTPS = Regex("""^https://""")
    }
}
