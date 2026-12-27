package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.getBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * « Clé de passage » (`gk`) de fsvid / vidzy - même calcul que celui du lecteur.
 *
 * **Mesuré le 01/12/2026** sur des liens frais de fstream : sans `gk`, le CDN sert
 * les 19 premiers segments puis répond 403 (fsvid `r1`, vidzy `v6`) ; avec, les
 * 835 segments passent. Le master et la variante, eux, répondent 200 dans les
 * deux cas : un contrôle qui s'arrête au master (ou à la playlist) voit un lien
 * sain, et la lecture s'interrompt au bout d'une minute. La clé est donc
 * indispensable, et c'est le CDN qui la recopie ensuite dans les URLs de variante
 * et de segment - on ne l'ajoute qu'au master.
 *
 * **Règle de l'extracteur** ([playableMaster]) : quand la page **exige** une clé,
 * c'est-à-dire qu'elle désigne elle-même une porte ([requiresKey] : un `fetch` vers
 * `…/gate.php` ou vers le `/gk` de fsvid), et que la clé n'a pas pu être obtenue,
 * l'extracteur rend null. Un master sans `gk` serait un lien plausible qui coupe
 * après 19 segments - exactement ce qu'un extracteur en échec ne doit pas rendre.
 * Une page **sans** porte (ancien format) garde le comportement d'avant : on tente
 * la clé, et le master sort tel quel si aucune porte ne répond.
 *
 * La clé ne dépend ni de l'IP ni de la vidéo, et les deux hébergeurs partagent la
 * même : une seule sert partout, d'où le cache global.
 *
 * Deux pièges voisins, relevés au même moment :
 * - le CDN sert une fausse playlist de 177 octets (`index.m3u8` qui se désigne
 *   elle-même) à toute requête **sans `Accept-Language`** ; les clients de lecture
 *   n'en envoient pas, [STREAM_ACCEPT_LANGUAGE] doit donc figurer dans les en-têtes ;
 * - certains serveurs vidzy (`u14`) rendent cette fausse playlist quoi qu'on envoie
 *   (fichier statique daté du 11/11) : ce n'est pas un défaut de clé.
 */
object FsvidGate {

    /** Valeur envoyée avec chaque requête du lecteur (cf. note ci-dessus). */
    const val STREAM_ACCEPT_LANGUAGE = "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7"

    /**
     * Empreinte attendue par la porte. Elle refuse (`{"ok":0}`) une empreinte sans
     * canvas ; on envoie les largeurs que mesure Chrome sous Windows, valeurs
     * relevées sur un navigateur réel.
     */
    internal const val QUERY =
        "v=p1&cw=159.56&cw2=170.34&wg=1&dpr=1&sw=1920&hw=8&ft=TOP&rf="

    private const val VIDZY_GATE = "https://v6.vidzy.cc/gate.php"
    private const val FSVID_GATE = "https://fsvid.lol/gk"

    private val KEY_SHAPE = Regex("""^[A-Za-z0-9_.-]{16,512}$""")
    private val GK_FIELD = Regex(""""gk"\s*:\s*"([^"]+)"""")
    private val INLINE_GATE = Regex("""fetch\(\s*['"](https://[a-z0-9.-]+/gate\.php)\?""", RegexOption.IGNORE_CASE)
    /** Mention d'une porte dans la page : `gate.php` (vidzy) ou le chemin `/gk` de fsvid. */
    private val GATE_MENTION = Regex(
        """gate\.php|['"`](?:https?://[a-z0-9.-]*fsvid\.[a-z]+)?/gk(?:['"`?/]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val GATE_HOST = Regex("""(^|\.)(vidzy\.cc|vidzy\.org|fsvid\.lol)$""", RegexOption.IGNORE_CASE)

    private val MAX_AGE = 6.hours
    private val RETRY_AFTER = 1.minutes
    /** Délai d'un appel à une porte : une porte muette ne doit pas bloquer l'extraction. */
    private val GATE_CALL_TIMEOUT = 4.seconds
    /** Plafond de l'ensemble des portes d'une même clé (au plus trois appels). */
    private val GATE_TOTAL_TIMEOUT = 8.seconds
    /**
     * Le même plafond quand la page ne désigne **aucune** porte : la clé n'est alors
     * qu'une précaution. Le 27/12/2026, les deux portes étaient mortes, et les huit
     * secondes d'attente mangeaient le délai accordé au lien (neuf) : une vidéo
     * vivante, lisible sans clé, s'affichait « ne répond pas ».
     */
    internal val OPTIONAL_GATE_TIMEOUT = 2.seconds

    /** [bref] : échec constaté sous [OPTIONAL_GATE_TIMEOUT], qui ne vaut pas pour une page à porte. */
    private class Cached(
        val value: String?,
        val at: TimeSource.Monotonic.ValueTimeMark,
        val ttl: Duration,
        val bref: Boolean,
    )

    private var cached: Cached? = null
    private val lock = Mutex()

    /** `true` si l'URL porte déjà un paramètre `gk`. */
    fun hasKey(url: String): Boolean = Regex("""[?&]gk=""").containsMatchIn(url)

    /** Ajoute `gk` au master ; sans clé (porte injoignable), rend l'URL telle quelle. */
    fun withKey(m3u8Url: String, key: String?): String =
        if (key == null || hasKey(m3u8Url)) m3u8Url
        else m3u8Url + (if ('?' in m3u8Url) "&" else "?") + "gk=" + key // alphabet de [KEY_SHAPE] : rien à encoder

    /** `true` si la page désigne une porte : la lecture exige alors une clé (cf. règle ci-dessus). */
    fun requiresKey(html: String): Boolean = GATE_MENTION.containsMatchIn(html)

    /**
     * Master à rendre au lecteur : avec `gk` si la clé est obtenue ; tel quel si la
     * page n'a pas de porte ; **null** si la page exige une clé et qu'aucune porte
     * ne l'a donnée (jamais de master sans clé qui coupe après 19 segments).
     */
    suspend fun playableMaster(http: HttpGateway, html: String, m3u8Url: String, preferVidzy: Boolean): String? {
        if (hasKey(m3u8Url)) return m3u8Url
        val key = key(http, html, preferVidzy)
        if (key == null && requiresKey(html)) return null
        return withKey(m3u8Url, key)
    }

    /** Extrait la clé de la réponse JSON de la porte, ou null (`{"ok":0}`, forme inattendue). */
    fun parseKey(json: String?): String? =
        GK_FIELD.find(json.orEmpty())?.groupValues?.get(1)?.takeIf { KEY_SHAPE.matches(it) }

    /**
     * Durée de vie d'une clé : elle se termine par `.<émission>.<durée en s>`, on la
     * garde la moitié de sa durée sans dépasser six heures.
     */
    internal fun lifetime(key: String): Duration {
        val ttl = key.split('.').getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 }
            ?: return MAX_AGE
        return minOf(MAX_AGE, (ttl / 2).seconds)
    }

    /** Portes à interroger : celle que la page annonce (si elle est d'un hôte connu), puis les deux connues. */
    internal fun gateUrls(html: String, preferVidzy: Boolean): List<String> {
        val inline = INLINE_GATE.find(html)?.groupValues?.get(1)
            ?.takeIf { url -> GATE_HOST.containsMatchIn(url.substringAfter("://").substringBefore('/')) }
        val known = if (preferVidzy) listOf(VIDZY_GATE, FSVID_GATE) else listOf(FSVID_GATE, VIDZY_GATE)
        return listOfNotNull(inline) .plus(known).distinct()
    }

    /**
     * La clé du moment, depuis le cache ou la porte. Après un échec on ne
     * ré-interroge pas avant [RETRY_AFTER], pour ne pas marteler les portes à
     * chaque extraction.
     *
     * Le verrou ne couvre que la lecture et l'écriture du cache, **jamais** l'appel
     * réseau : une porte lente ne bloque plus les autres extractions fsvid et vidzy.
     * Deux extractions simultanées peuvent alors interroger la porte à la fois ; le
     * résultat est le même, et la dernière écriture gagne.
     */
    suspend fun key(http: HttpGateway, html: String, preferVidzy: Boolean): String? {
        val exigee = requiresKey(html)
        lock.withLock {
            cached?.takeIf { it.at.elapsedNow() < it.ttl && !(exigee && it.bref) }?.let { return it.value }
        }
        val found = withTimeoutOrNull(if (exigee) GATE_TOTAL_TIMEOUT else OPTIONAL_GATE_TIMEOUT) {
            var trouvee: String? = null
            for (gate in gateUrls(html, preferVidzy)) {
                trouvee = parseKey(
                    withTimeoutOrNull(GATE_CALL_TIMEOUT) {
                        runCatching {
                            http.getBody(
                                "$gate?$QUERY",
                                mapOf(
                                    "User-Agent" to Ua.BROWSER,
                                    "Accept" to "application/json,*/*",
                                    "Accept-Language" to STREAM_ACCEPT_LANGUAGE,
                                ),
                            )
                        }.getOrNull()
                    },
                )
                if (trouvee != null) break
            }
            trouvee
        }
        lock.withLock {
            cached = Cached(
                value = found,
                at = TimeSource.Monotonic.markNow(),
                ttl = found?.let(::lifetime) ?: RETRY_AFTER,
                bref = found == null && !exigee,
            )
        }
        return found
    }

    /** Pour les tests : repart d'un cache vide. */
    internal fun reset() {
        cached = null
    }
}
