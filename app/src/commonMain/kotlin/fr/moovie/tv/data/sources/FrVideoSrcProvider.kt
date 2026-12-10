package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.core.sources.port.getBody
import fr.moovie.tv.data.settings.SettingsRepository
import fr.moovie.tv.data.tmdb.TmdbRepository
import kotlinx.coroutines.flow.first
import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Provider frvideosrc - lecteurs d'embed **francophones**, indexés par id IMDb.
 *
 * Le site se présente lui-même comme une API d'embed « de films et séries en
 * français » : c'est un catalogue d'origine, qui répond à une connexion
 * ordinaire, sans compte, sans captcha et sans en-tête `Origin`.
 *
 * ### La chaîne
 *
 * ```
 * GET  /movie/<imdb sans tt>    ou  /serial/<imdb sans tt>   -> page du lecteur
 *      la page porte { type, id: "tt…", token } signé par le site lui-même
 * POST /api/embed-links  { type, id, token }                  -> lecteurs classés
 * ```
 *
 * Le jeton n'est ni tiers ni forgé : c'est celui que la page remet à tout
 * visiteur, et on le rend tel quel, comme le ferait son propre script.
 *
 * ### Pièges mesurés le 09/12/2026
 *
 * - **L'identifiant doit garder ses zéros.** `/movie/133093` n'est pas
 *   `tt0133093` : le site le lit comme un autre identifiant et sert un autre
 *   film. D'où le contrôle de l'id rendu par la page ([confirme]) : sans lui,
 *   un titre absent rendrait les lecteurs d'un inconnu.
 * - **Un titre absent répond 200**, avec une page vide sans jeton : liste vide.
 * - La réponse série porte **toutes** les saisons : on y prend l'épisode voulu.
 *
 * ### Langue
 *
 * Même détection pour un film et pour un épisode : le nom du lecteur, puis le
 * titre et la description, disent VOSTFR ou VF ([langueDetectee]), et un champ
 * dédié (`lang`, `language`, `langue`, `audio`) est lu s'il existe. Aucune VO
 * n'est émise.
 *
 * **La réponse réelle ne porte aucun de ces indices** (relevé du 09/12/2026 :
 * ni champ de langue, titres et descriptions d'épisodes vides, lecteurs nommés
 * `dropload.io`, `supervideo.tv`). Ce qui se passe quand rien ne parle a donc
 * été **mesuré à l'écoute** : pistes audio décodées et passées à un détecteur
 * de langue, images prises en pleine scène de dialogue pour chercher des
 * sous-titres incrustés.
 * - **film** : cinq films sur cinq en audio français, sans sous-titres, sur
 *   les deux hébergeurs. VF par défaut ([PAR_DEFAUT_FILM]).
 * - **épisode** : mélangé. Une série d'origine anglaise est doublée en
 *   français, saisons 1 et 9 ; une autre, d'origine anglaise elle aussi, est
 *   servie **en anglais sans sous-titres**, sur ses deux lecteurs. Rien dans la
 *   réponse ne distingue les deux. Un épisode muet sur sa langue n'est donc
 *   **pas émis** : l'appeler VF poserait de la VO dans le canal VF, l'appeler
 *   VO y poserait du doublage.
 *
 * Le site est la version française d'un service jumeau en allemand (même
 * gabarit, mêmes routes, des restes de traduction comme « Kopieren »). Le
 * jumeau sert, pour le même film, d'**autres** fichiers : la langue est bien
 * une propriété de chaque site, pas un stock commun en VO.
 *
 * ### Le catalogue « muet » du tableau de bord (09/12/2026)
 *
 * La sonde de santé le voyait à zéro titre, sur le poste de développement
 * comme sur le Raspberry Pi. **Ce n'était ni un filtrage par IP, ni un captcha,
 * ni l'empreinte TLS** : la page et l'API répondent normalement à curl depuis
 * une connexion ordinaire. Trois causes, toutes de notre côté :
 * 1. les films n'étaient émis que si la réponse déclarait sa langue, ce
 *    qu'elle ne fait jamais : zéro film, partout ;
 * 2. le panier de la sonde ne contient aucune des séries du catalogue (il en
 *    compte environ 140), donc zéro épisode ;
 * 3. l'id IMDb passe par TMDB avec la clé **enregistrée dans les réglages** :
 *    une machine qui n'a jamais lancé l'application (le Pi) n'en a pas, et le
 *    catalogue se tait avant toute requête. La sonde le signale désormais au
 *    lieu de le compter comme une panne.
 *
 * Seul le module de **téléchargement** du site est derrière un captcha
 * (`/embed/download/…`, « confirmer que vous n'êtes pas un robot ») : il n'est
 * pas utilisé, et ne doit pas l'être.
 *
 * ### Pourquoi l'id IMDb passe par TMDB
 *
 * [MediaRef] ne porte que l'id TMDB. La correspondance vient de
 * `TmdbRepository.imdbId` (mémoïsée pour le processus), sur le DNS système
 * comme toute requête TMDB. Sans clé ou sans IMDb, le catalogue se tait.
 */
class FrVideoSrcProvider(
    private val http: HttpGateway,
    private val imdbOf: suspend (MediaRef) -> String? = ::imdbDepuisTmdb,
) : SourceProvider {

    override val name = "frvideosrc"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> {
        val imdb = runCatching { imdbOf(media) }.getOrNull()?.takeIf { IMDB.matches(it) }
            ?: return emptyList()
        val base = DomainBook.base(http, name, BASE)
        val chemin = if (media is MediaRef.Movie) "movie" else "serial"
        val pageUrl = pageDuLecteur(base, chemin, imdb, Random.nextLong().toULong().toString(36))

        val page = http.getBody(pageUrl, mapOf("User-Agent" to Ua.BROWSER, "Referer" to "$base/"))
            ?: return emptyList()
        val demande = demandeDe(page) ?: return emptyList()
        if (!confirme(demande, media, imdb)) return emptyList()

        val corps = http.fetch(
            HttpRequest(
                url = "$base/api/embed-links",
                method = HttpMethod.POST,
                headers = mapOf(
                    "User-Agent" to Ua.BROWSER,
                    "Referer" to pageUrl,
                    "Accept" to "application/json",
                ),
                json = """{"type":"${demande.type}","id":"${demande.id}","token":"${demande.jeton}"}""",
            ),
        )?.takeIf { it.isSuccessful }?.body ?: return emptyList()
        val racine = runCatching { json.parseToJsonElement(corps) as? JsonObject }.getOrNull()
            ?: return emptyList()
        if ((racine["ok"] as? JsonPrimitive)?.content != "true") return emptyList()

        return when (media) {
            is MediaRef.Movie -> {
                val film = racine["movie"] as? JsonObject
                val texte = textes(racine, "title", "description") + " " +
                    textes(film, "title", "description")
                val declaree = langueDeclaree(racine) ?: langueDeclaree(film)
                liensDe(racine["sources"]) { s ->
                    langueDetectee(textes(s, "name", "label", "title")) ?: langueDeclaree(s)
                        ?: langueDetectee(texte) ?: declaree ?: PAR_DEFAUT_FILM
                }
            }
            is MediaRef.Episode -> {
                val episode = episodeDe(racine, media.season, media.episode) ?: return emptyList()
                val annoncee = langueEpisode(episode)
                liensDe(episode["sources"]) { s ->
                    langueDetectee(textes(s, "name", "label", "title")) ?: langueDeclaree(s) ?: annoncee
                }
            }
        }
    }

    internal data class Demande(val type: String, val id: String, val jeton: String)

    companion object {
        const val BASE = "https://frvideosrc.co"

        private val IMDB = Regex("""tt\d{7,10}""")

        private val DEMANDE = Regex(
            """type:\s*['"](movie|tv)['"]\s*,\s*id:\s*['"](tt\d+)['"]\s*,\s*token:\s*['"]([\w.-]+)['"]""",
        )

        /** La demande que le script de la page enverrait, ou null (titre absent). */
        internal fun demandeDe(page: String): Demande? =
            DEMANDE.find(page)?.groupValues?.let { Demande(it[1], it[2], it[3]) }

        /** La page parle bien du titre demandé, et du bon type. */
        /**
         * La page du lecteur, **hors cache**. Cloudflare la garde 4 h
         * (`max-age=14400`) alors que le jeton qu'elle porte expire au bout
         * d'une heure : servie depuis le cache, elle donne un jeton périmé que
         * `/api/embed-links` refuse (`invalid_token`, HTTP 403). Le catalogue
         * paraissait alors mort trois heures sur quatre, en alternance d'un
         * relevé à l'autre (mesuré le 10/12/2026). Un paramètre unique change
         * la clé de cache : la page est régénérée, avec un jeton frais.
         */
        internal fun pageDuLecteur(base: String, chemin: String, imdb: String, unique: String): String =
            "$base/$chemin/${imdb.removePrefix("tt")}?_=$unique"

        internal fun confirme(demande: Demande, media: MediaRef, imdb: String): Boolean {
            val type = if (media is MediaRef.Movie) "movie" else "tv"
            return demande.type == type && demande.id.equals(imdb, ignoreCase = true)
        }

        /** L'épisode voulu dans `tv.seasons[].episodes[]`, ou null. */
        internal fun episodeDe(racine: JsonObject, saison: Int, episode: Int): JsonObject? {
            val saisons = ((racine["tv"] as? JsonObject)?.get("seasons") as? JsonArray) ?: return null
            val s = saisons.filterIsInstance<JsonObject>()
                .firstOrNull { (it["season_number"] as? JsonPrimitive)?.content?.toIntOrNull() == saison }
                ?: return null
            return (s["episodes"] as? JsonArray)?.filterIsInstance<JsonObject>()
                ?.firstOrNull { (it["episode_number"] as? JsonPrimitive)?.content?.toIntOrNull() == episode }
        }

        /**
         * Langue d'un film dont rien ne dit la langue : VF, **mesuré** (cinq
         * films sur cinq en audio français, voir la KDoc de la classe). Ne vaut
         * pas pour les épisodes, mesurés mélangés.
         */
        internal const val PAR_DEFAUT_FILM = "VF"

        /**
         * Langue de l'épisode d'après son titre ou sa description, null s'ils
         * ne disent rien : le catalogue sert des épisodes doublés et d'autres
         * en VO sans sous-titres, sans aucun moyen de les distinguer.
         */
        internal fun langueEpisode(episode: JsonObject): String? =
            langueDetectee(textes(episode, "title", "description")) ?: langueDeclaree(episode)

        private val VOSTFR = Regex("""\bvost(?:fr)?\b""", RegexOption.IGNORE_CASE)
        /**
         * Marqueurs de doublage seulement : « French » ou « français » nus figurent
         * dans des titres de films et ne disent rien de la piste audio.
         */
        private val VF = Regex("""\b(?:vf[fqi]?|truefrench)\b|version\s+fran[cç]aise""", RegexOption.IGNORE_CASE)

        /** VOSTFR ou VF si le texte le dit, null s'il ne dit rien. VOSTFR l'emporte. */
        internal fun langueDetectee(texte: String): String? = when {
            VOSTFR.containsMatchIn(texte) -> "VOSTFR"
            VF.containsMatchIn(texte) -> "VF"
            else -> null
        }

        /** La langue qu'un champ dédié déclare explicitement (`"fr"` vaut VF), ou null. */
        internal fun langueDeclaree(o: JsonObject?): String? {
            val valeur = textes(o, "lang", "language", "langue", "audio").trim()
            if (valeur.isEmpty()) return null
            return langueDetectee(valeur) ?: if (valeur.equals("fr", ignoreCase = true)) "VF" else null
        }

        /** Les champs texte de [o], joints par une espace (vide si absent). */
        private fun textes(o: JsonObject?, vararg cles: String): String =
            cles.joinToString(" ") { (o?.get(it) as? JsonPrimitive)?.content.orEmpty() }

        /**
         * Lecteurs dans l'ordre du site (`rank`), sans doublon, réduits à ceux
         * qu'un extracteur sait lire. Un lien vers le site lui-même n'est pas un
         * lecteur : écarté. Un lecteur dont [langueDe] ne sait pas dire la langue
         * n'est pas émis.
         */
        internal fun liensDe(sources: JsonElement?, langueDe: (JsonObject) -> String?): List<EmbedLink> =
            (sources as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .sortedBy { (it["rank"] as? JsonPrimitive)?.content?.toIntOrNull() ?: Int.MAX_VALUE }
                .mapNotNull { s ->
                    val url = (s["url"] as? JsonPrimitive)?.content?.trim()
                        ?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
                    if ("frvideosrc." in url || !ExtractorRegistry.canResolve(url)) return@mapNotNull null
                    val langue = langueDe(s) ?: return@mapNotNull null
                    EmbedLink(url = url, hoster = hosterDe(s, url), language = langue)
                }
                .distinctBy { it.url }

        /**
         * Le nom que le site déclare (`dropload.io`) plutôt que le domaine servi
         * (`dr0pstream.com`) : c'est l'hébergeur que l'utilisateur reconnaît.
         */
        private fun hosterDe(s: JsonObject, url: String): String =
            (s["name"] as? JsonPrimitive)?.content?.substringBefore('.')?.lowercase()
                ?.takeIf { it.isNotBlank() } ?: hosterOf(url)

        /** Id IMDb du titre, via TMDB et la clé enregistrée dans les réglages. */
        private suspend fun imdbDepuisTmdb(media: MediaRef): String? {
            val cle = SettingsRepository().tmdbApiKey.first()
            return TmdbRepository().imdbId(cle, media is MediaRef.Episode, media.tmdbId)
        }
    }
}
