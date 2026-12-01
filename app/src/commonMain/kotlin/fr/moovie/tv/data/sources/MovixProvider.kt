package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Catalogue Movix (api.movix.men) : l'API publique, sans compte, indexée par
 * **id TMDB**, saison et épisode. Trois routes, interrogées en parallèle :
 *
 * - `api/cpasmal/...` : « Viper », `links.vf` / `links.vostfr` ;
 * - `api/links/...` : liens communautaires (URL nues, parfois un mp4 direct),
 *   sans langue déclarée ;
 * - `api/tmdb/...` : « Multi », `player_links[].language`.
 *
 * Placé **après** les catalogues natifs (purstream, fstream, wiflix, swiftflow) :
 * il ne les double pas, il complète ce qu'ils ne servent pas.
 *
 * Ne touche ni à `api/vodix` ni à la clé VIP : seules les routes publiques sont
 * appelées, et les liens sont rendus tels quels (l'extraction est faite par
 * l'application, pas par le relais de Movix).
 *
 * La langue suit les règles de l'app TV de Movix (`SourceParsers.language`), à
 * une différence près, voulue : une langue inconnue reste **non étiquetée** au
 * lieu d'être supposée VF, pour ne pas empoisonner le filtre de langue.
 */
class MovixProvider(private val http: HttpGateway) : SourceProvider {

    override val name = "movix"

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> {
        val base = DomainBook.base(http, name, API_BASE)
        val routes = routesFor(base, media)
        val parts = coroutineScope {
            routes.map { (origin, url, parse) ->
                async {
                    val root = fetchJson(url) ?: return@async emptyList()
                    parse(root).map { it.copy(variant = "movix · $origin") }
                }
            }.awaitAll()
        }
        // Un même lien vu par deux routes n'est gardé qu'une fois (la première gagne).
        val out = LinkedHashMap<String, EmbedLink>()
        parts.flatten().forEach { out.getOrPut(it.url) { it } }
        return out.values.toList()
    }

    private data class Route(val origin: String, val url: String, val parse: (JsonElement) -> List<EmbedLink>)

    private fun routesFor(base: String, media: MediaRef): List<Route> = when (media) {
        is MediaRef.Movie -> listOf(
            Route("cpasmal", "$base/api/cpasmal/movie/${media.tmdbId}", ::cpasmal),
            Route("liens", "$base/api/links/movie/${media.tmdbId}", ::links),
            Route("multi", "$base/api/tmdb/movie/${media.tmdbId}", ::multi),
        )
        is MediaRef.Episode -> {
            val id = media.tmdbId
            val s = media.season
            val e = media.episode
            listOf(
                Route("cpasmal", "$base/api/cpasmal/tv/$id/$s/$e?episode=$e", ::cpasmal),
                Route("liens", "$base/api/links/tv/$id?season=$s&episode=$e", ::links),
                Route("multi", "$base/api/tmdb/tv/$id?season=$s&episode=$e", ::multi),
            )
        }
    }

    /** null si pas de réponse 200 exploitable : un 202 « en préparation » est ignoré. */
    private suspend fun fetchJson(url: String): JsonElement? = withTimeoutOrNull(TIMEOUT_MS) {
        val resp = http.fetch(
            HttpRequest(url = url, headers = mapOf("User-Agent" to Ua.BROWSER, "Accept" to "application/json")),
        ) ?: return@withTimeoutOrNull null
        if (resp.status != 200) return@withTimeoutOrNull null
        val root = runCatching { json.parseToJsonElement(resp.body ?: return@withTimeoutOrNull null) }.getOrNull()
        if (((root as? JsonObject)?.get("pending") as? JsonPrimitive)?.booleanOrNull == true) null else root
    }

    companion object {
        const val API_BASE = "https://api.movix.men"
        private const val TIMEOUT_MS = 8_000L
        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonElement?.obj(key: String): JsonElement? = (this as? JsonObject)?.get(key)
        private fun JsonElement?.str(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        private fun JsonElement?.list(): List<JsonElement> = (this as? JsonArray).orEmpty()

        /** VF / VOSTFR / VO, ou null (langue inconnue = non étiquetée). Mêmes règles que Movix. */
        internal fun languageOf(raw: String?): String? {
            val s = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return when {
                s.contains("vostfr") || s == "vost" -> "VOSTFR"
                s.startsWith("vf") || s.contains("french") || s.contains("français") ||
                    s.contains("francais") || s == "fr" || s.contains("truefrench") -> "VF"
                s.startsWith("vo") || s.contains("english") || s == "en" -> "VO"
                else -> null
            }
        }

        /** https seul (règle de DomainBook) : un `http://` annoncé est promu, pas servi en clair. */
        private fun clean(raw: String?): String? {
            val u = raw?.trim() ?: return null
            val https = if (u.startsWith("http://")) "https://" + u.removePrefix("http://") else u
            return https.takeIf { it.startsWith("https://") && hosterOf(it) != "?" }
        }

        private fun link(url: String?, language: String?): EmbedLink? =
            clean(url)?.let { EmbedLink(url = it, hoster = hosterOf(it), language = language) }

        /** `api/cpasmal` : `links.{vf,vostfr}[].url`. */
        internal fun cpasmal(root: JsonElement): List<EmbedLink> =
            listOf("vf" to "VF", "vostfr" to "VOSTFR").flatMap { (key, lang) ->
                root.obj("links").obj(key).list().mapNotNull { link(it.obj("url").str(), lang) }
            }

        /** `api/links` : `data.links` (film) ou `data[0].links` (épisode) ; URL nue ou `{url}`. */
        internal fun links(root: JsonElement): List<EmbedLink> {
            val data = root.obj("data")
            val entries = if (data is JsonArray) data.flatMap { it.obj("links").list() } else data.obj("links").list()
            return entries.mapNotNull { e ->
                link(e.str() ?: e.obj("url").str(), languageOf(e.obj("language").str()))
            }
        }

        /** `api/tmdb` : `current_episode.player_links` (série) ou `player_links` (film). */
        internal fun multi(root: JsonElement): List<EmbedLink> {
            val players = root.obj("current_episode").obj("player_links").list()
                .ifEmpty { root.obj("player_links").list() }
            return players.mapNotNull { p ->
                link(p.obj("decoded_url").str() ?: p.obj("clone_url").str() ?: p.obj("url").str(), languageOf(p.obj("language").str()))
            }
        }
    }
}
