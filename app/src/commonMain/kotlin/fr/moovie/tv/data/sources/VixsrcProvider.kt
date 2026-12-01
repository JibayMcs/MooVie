package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.SourceProvider
import fr.moovie.tv.core.sources.port.getBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * vixsrc.to : catalogue **en version originale**, ajouté le 01/12/2026 après la
 * mort de vidapi (voir [ProviderRegistry]).
 *
 * Testé au curl depuis une connexion ordinaire avant d'écrire une ligne :
 * aucun jeton, aucun Turnstile, aucune empreinte TLS exigée, et les segments
 * (AES-128, clé relative à l'hôte) se lisent avec un simple User-Agent.
 *
 * Chaîne, indexée par **id TMDB** (donc aucun rapprochement par titre) :
 *
 *   `GET /api/movie/{tmdb}` ou `/api/tv/{tmdb}/{saison}/{épisode}`
 *       → `{ "src": "/embed/{id}?token=…&expires=…" }`
 *   `GET {src}` → page dont `window.masterPlaylist` porte `token`, `expires`
 *       et l'URL du master HLS (`/playlist/{id}`)
 *   `GET master` → pistes audio `EXT-X-MEDIA` (en général `ita` + `eng`).
 *
 * ### Pourquoi la langue n'est pas « fausse » ici
 *
 * Contrairement à wavewatch `mouve.php` (tout étiqueté VO), la langue vient des
 * pistes réellement déclarées par le master. Comme pour PurStream, une piste
 * n'est la **VO** que si elle est dans la langue originale TMDB du titre
 * ([MediaRef.originalLanguage]) : l'italien d'un film américain est un
 * doublage, l'anglais d'un film coréen aussi. Origine inconnue ou piste
 * absente : rien n'est émis plutôt qu'une langue devinée. Aucun VF n'est émis
 * (le catalogue est italien), aucun VOSTFR déduit des sous-titres.
 */
class VixsrcProvider(private val http: HttpGateway) : SourceProvider {

    override val name = "vixsrc"

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun sourcesFor(media: MediaRef): List<EmbedLink> {
        val original = media.originalLanguage?.trim()?.lowercase()?.take(2)
            ?.takeIf { it.isNotEmpty() } ?: return emptyList()

        val route = when (media) {
            is MediaRef.Movie -> "$BASE/api/movie/${media.tmdbId}"
            is MediaRef.Episode -> "$BASE/api/tv/${media.tmdbId}/${media.season}/${media.episode}"
        }
        val src = http.getBody(route, headers())?.let(::embedPathOf) ?: return emptyList()
        val page = http.getBody(if (src.startsWith("http")) src else BASE + src, headers())
            ?: return emptyList()
        val master = masterUrlOf(page) ?: return emptyList()

        val manifest = http.getBody(master, headers()) ?: return emptyList()
        val pistes = audioLanguagesOf(manifest)
        val voulue = pistes.firstOrNull { it == original } ?: return emptyList()
        return listOf(
            EmbedLink(url = "$master#audio=$voulue", hoster = HOSTER, language = "VO"),
        )
    }

    private fun headers() = mapOf(
        "User-Agent" to Ua.BROWSER,
        "Accept" to "application/json,text/html,*/*",
        "Referer" to "$BASE/",
    )

    private fun embedPathOf(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["src"]?.jsonPrimitive?.content
    }.getOrNull()?.takeIf { it.isNotBlank() }

    companion object {
        const val BASE = "https://vixsrc.to"
        const val HOSTER = "vixsrc"

        // Jeton et expiration entrent tels quels dans la query : jeu de caractères
        // restreint à l'unreserved d'une URL, un autre caractère rend null.
        private val TOKEN = Regex("""'token'\s*:\s*'([\w.~-]+)'""")
        private val EXPIRES = Regex("""'expires'\s*:\s*'([\w.~-]+)'""")
        private val MASTER_URL = Regex("""masterPlaylist\s*=\s*\{[\s\S]*?url\s*:\s*'([^']+)'""")
        private val LANGUAGE = Regex("LANGUAGE=\"([^\"]+)\"")

        /** URL du master avec son jeton, lue dans `window.masterPlaylist`. */
        internal fun masterUrlOf(page: String): String? {
            val url = MASTER_URL.find(page)?.groupValues?.get(1) ?: return null
            val token = TOKEN.find(page)?.groupValues?.get(1) ?: return null
            val expires = EXPIRES.find(page)?.groupValues?.get(1) ?: return null
            return "$url?token=$token&expires=$expires"
        }

        /**
         * Codes ISO 639-1 des pistes audio du master (`ita` → `it`, `eng` → `en`).
         * Une piste dont la langue n'est pas reconnue est écartée, pas devinée.
         */
        internal fun audioLanguagesOf(master: String): List<String> =
            master.lineSequence()
                .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
                .mapNotNull { LANGUAGE.find(it)?.groupValues?.get(1) }
                .mapNotNull(::iso1)
                .distinct()
                .toList()

        /**
         * Le master déclare de l'ISO 639-2 (`eng`) ; TMDB, de l'ISO 639-1 (`en`).
         *
         * Table explicite, variantes B (bibliographiques) et T (terminologiques)
         * comprises. Un code absent de la table rend null : tronquer `pol` en
         * `po` produirait une étiquette fausse, ce qui est pire qu'aucune.
         * Un code déjà sur deux lettres est une ISO 639-1 et passe tel quel.
         */
        internal fun iso1(code: String): String? {
            val c = code.lowercase()
            if (c.length == 2) return c
            return ISO_639_2_TO_1[c]
        }

        private val ISO_639_2_TO_1 = mapOf(
            "eng" to "en",
            "ita" to "it",
            "fre" to "fr", "fra" to "fr",
            "ger" to "de", "deu" to "de",
            "spa" to "es",
            "por" to "pt",
            "jpn" to "ja",
            "kor" to "ko",
            "chi" to "zh", "zho" to "zh",
            "rus" to "ru",
            "hin" to "hi",
            "dut" to "nl", "nld" to "nl",
            "cze" to "cs", "ces" to "cs",
            "gre" to "el", "ell" to "el",
            "per" to "fa", "fas" to "fa",
            "rum" to "ro", "ron" to "ro",
            "slo" to "sk", "slk" to "sk",
            "alb" to "sq", "sqi" to "sq",
            "arm" to "hy", "hye" to "hy",
            "baq" to "eu", "eus" to "eu",
            "bur" to "my", "mya" to "my",
            "geo" to "ka", "kat" to "ka",
            "ice" to "is", "isl" to "is",
            "mac" to "mk", "mkd" to "mk",
            "mao" to "mi", "mri" to "mi",
            "may" to "ms", "msa" to "ms",
            "wel" to "cy", "cym" to "cy",
            "tib" to "bo", "bod" to "bo",
            "pol" to "pl",
            "tur" to "tr",
            "ara" to "ar",
            "swe" to "sv",
            "nor" to "no",
            "dan" to "da",
            "fin" to "fi",
            "hun" to "hu",
            "ukr" to "uk",
            "vie" to "vi",
            "tha" to "th",
            "ind" to "id",
            "heb" to "he",
        )
    }
}
