package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lecteur intermédiaire de coflix : `https://<lecteur>/#<id>`.
 *
 * Trois domaines servent la **même** page, à l'octet près (relevé du 09/12/2026) :
 * `coflix.upn.one`, `neocine.embedseek.com` et `mhd.seekplayer.me`. Ce n'est pas
 * un hébergeur. La page ne contient aucun flux : son script lit l'id dans le
 * fragment, appelle l'API publique `/api/public/resolve?file1=<id>` **sur son
 * propre domaine**, puis fait `location.replace(result.url)`. On fait exactement
 * ce qu'elle fait, côté application : on demande à la même API le lien de
 * l'hébergeur réel, et on laisse le registre le résoudre comme n'importe quel
 * autre lien.
 *
 * Format réel de la réponse, lu le 09/12/2026 :
 * `{"ok":true,"url":"https://turboembed.com/aci1","host1":"seek","file1":"…","host2":"turbovio",…}`.
 * Un id périmé répond `{"ok":false,"error":"not found"}` : null, sans seconde requête.
 * Tous les ids vivant relevés sur ces trois domaines renvoient `turboembed.com` :
 * c'est l'hébergeur réel, et sa résolution est traitée à part (voir `ControlesAccesLotC`).
 *
 * Aucun contournement : l'appel ne porte ni jeton ni cookie, et ne fait que ce que
 * la page fait déjà.
 *
 * @param resoudre résolution d'un lien d'hébergeur, en pratique [ExtractorRegistry.resolve].
 *   Injectée, pour que le registre ne dépende pas de l'extracteur qui le compose.
 */
class CoflixPlayerExtractor(
    private val http: HttpGateway,
    private val resoudre: suspend (EmbedLink) -> PlayableStream?,
) : SourceExtractor {

    override val hoster = "coflix"

    override fun canHandle(url: String): Boolean = LECTEUR.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        val hote = HOTE.find(link.url)?.groupValues?.get(1)?.lowercase() ?: return@withContext null
        if (!LECTEUR.containsMatchIn(link.url)) return@withContext null
        val id = link.url.substringAfter('#', missingDelimiterValue = "").trim()
        if (!ID.matches(id)) return@withContext null

        // La requête est celle du script de la page, champ pour champ. Preuve dans la
        // page figée (jvmCommonTest/resources/coflix/lecteur_upn.html, l. 22-30) :
        //   qs.set('host', hostname)                      -> paramètre `host`
        //   headers['X-Forwarded-Host'] = hostname        -> en-tête `X-Forwarded-Host`
        //   fetch('/api/public/resolve?' + qs, { headers })
        // Ce n'est donc pas un en-tête usurpé : le navigateur l'envoie, avec pour
        // valeur `location.hostname`, soit l'hôte même du lecteur. `Referer` est celui
        // qu'un fetch même origine porte (le fragment n'est jamais transmis), `Accept`
        // la valeur par défaut de fetch. `HosterPagesGeleesTest` verrouille ces lignes.
        val resp = http.fetch(
            HttpRequest(
                url = "https://$hote/api/public/resolve?file1=$id&host=$hote",
                headers = mapOf(
                    "Accept" to "*/*",
                    "Referer" to "https://$hote/",
                    "X-Forwarded-Host" to hote,
                    "User-Agent" to Ua.BROWSER,
                ),
            ),
        )?.takeIf { it.isSuccessful } ?: return@withContext null

        val cible = runCatching { Json.parseToJsonElement(resp.body.orEmpty()) }
            .getOrNull()
            ?.let { (it as? JsonObject)?.get("url") as? JsonPrimitive }
            ?.content
            ?.trim()
            ?.takeIf { it.startsWith("https://") && !LECTEUR.containsMatchIn(it) }
            ?: return@withContext null

        resoudre(EmbedLink(url = cible, hoster = "", language = link.language, provider = link.provider))
            ?.let { it.copy(language = link.language ?: it.language) }
    }

    companion object {
        /** Les trois domaines qui servent cette page (même script, même API). */
        private val LECTEUR = Regex(
            """^https?://(?:coflix\.upn\.one|neocine\.embedseek\.com|mhd\.seekplayer\.me)(?:[/:?#]|$)""",
            RegexOption.IGNORE_CASE,
        )

        /** Hôte du lien : c'est lui que la page interroge, pas un domaine figé. */
        private val HOTE = Regex("""^https?://([^/?#:]+)""")

        /** Id de fichier de la page : lettres et chiffres, rien d'autre. */
        private val ID = Regex("""^[A-Za-z0-9]{3,32}$""")
    }
}
