package fr.moovie.tv.data.tmdb

import fr.moovie.tv.data.search.SearchFilters
import fr.moovie.tv.data.search.applyFilters
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Accès TMDB. La clé API et la langue viennent des réglages (fournies par
 * l'appelant), pour rester configurables et hors du binaire.
 *
 * [api] est injectable pour les tests ; en fonctionnement normal il vaut
 * l'accès réel, et rien d'autre n'a besoin de le savoir.
 */
class TmdbRepository(
    private val language: String = "fr-FR",
    private val api: TmdbApi = TmdbApi(clientTmdb),
) {

    suspend fun trendingMovies(apiKey: String): List<TmdbItem> =
        api.trending("movie", apiKey, language).results

    suspend fun trendingTv(apiKey: String): List<TmdbItem> =
        api.trending("tv", apiKey, language).results

    suspend fun topRatedMovies(apiKey: String): List<TmdbItem> =
        api.topRated("movie", apiKey, language).results

    /**
     * Recherche texte, filtrée et triée localement.
     *
     * [pages] existe parce que trier la seule première page ne trie pas grand
     * chose : « les mieux notés » deviendrait « les mieux notés parmi les vingt
     * premiers résultats de pertinence », ce qui n'est pas ce qu'on demande.
     * On rapporte donc plusieurs pages avant de classer, en s'arrêtant dès que
     * TMDB n'en a plus. Une page de moins qu'annoncé n'est pas une erreur : le
     * service coupe au-delà de 500, et une requête large les atteint.
     */
    suspend fun search(
        apiKey: String,
        query: String,
        filters: SearchFilters = SearchFilters.DEFAULT,
        pages: Int = 1,
    ): List<TmdbItem> {
        val collected = mutableListOf<TmdbItem>()
        var totalPages = 1
        for (page in 1..pages.coerceAtLeast(1)) {
            if (page > totalPages) break
            val result = runCatching {
                api.searchMulti(query, apiKey, language, page, filters.includeAdult)
            }.getOrNull() ?: break
            totalPages = result.totalPages
            collected += result.results
        }
        return collected
            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
            // TMDB rend parfois le même titre sur deux pages quand le
            // classement bouge entre deux requêtes. Sans ça, la grille affiche
            // deux fois la même affiche.
            .distinctBy { "${it.mediaType}:${it.id}" }
            .applyFilters(filters)
    }

    /**
     * Titres recommandés à partir d'un titre déjà vu.
     *
     * TMDB range parfois des entrées sans affiche : elles feraient un trou gris
     * dans la rangée, on les écarte ici plutôt que dans l'UI.
     */
    suspend fun recommendations(apiKey: String, isTv: Boolean, id: Int): List<TmdbItem> =
        api.recommendations(if (isTv) "tv" else "movie", id, apiKey, language)
            .results
            .filter { it.posterUrl() != null }

    /**
     * Vérifie qu'une clé est acceptée par TMDB.
     *
     * On interroge la liste des genres : c'est la plus petite réponse du service,
     * et une clé refusée y répond 401 comme partout ailleurs.
     *
     * **Refusée et injoignable sont deux verdicts distincts**, et les confondre
     * ferait accuser la clé à chaque coupure réseau — sur un téléviseur qui vient
     * d'être installé, c'est le scénario le plus probable des deux. Seul un 401
     * met en cause la clé.
     */
    suspend fun validateKey(apiKey: String): KeyCheck = runCatching {
        api.genres("movie", apiKey, language)
    }.fold(
        onSuccess = { KeyCheck.VALID },
        onFailure = { error ->
            // `ResponseException` est ce que lève Ktor sous `expectSuccess`,
            // et son sous-type `ClientRequestException` couvre les 4xx. On lit
            // le statut plutôt que le type : seul 401 met en cause la clé, un
            // 404 ou un 429 sont des pannes comme les autres.
            if (error is ResponseException && error.response.status.value == 401) {
                KeyCheck.REJECTED
            } else {
                KeyCheck.UNREACHABLE
            }
        },
    )

    /** Genres du catalogue, dans la langue de l'app (listes distinctes film / série). */
    suspend fun genres(apiKey: String, isTv: Boolean): List<Genre> =
        api.genres(if (isTv) "tv" else "movie", apiKey, language).genres

    /** Titres d'un genre, les plus populaires d'abord. */
    /**
     * Parcours d'un genre, tri et filtres compris.
     *
     * Tout part **au service**, et c'est la différence de fond avec la recherche
     * par texte : là-bas TMDB n'accepte aucun critère, il faut donc rapporter
     * plusieurs pages et trier soi-même — d'où l'avertissement « le tri porte
     * sur les N premiers résultats ». Ici le tri et les filtres portent sur le
     * catalogue entier, et la pagination reste juste.
     */
    suspend fun discover(
        apiKey: String,
        isTv: Boolean,
        genreId: Int,
        page: Int = 1,
        filters: SearchFilters = SearchFilters.DEFAULT,
    ): List<TmdbItem> {
        // Bornes en dates complètes : TMDB compare des dates, pas des années.
        val from = filters.minYear?.let { "$it-01-01" }
        val to = filters.maxYear?.let { "$it-12-31" }
        return api.discover(
            media = if (isTv) "tv" else "movie",
            apiKey = apiKey,
            language = language,
            genreId = genreId,
            // La pertinence n'existe pas sans texte à comparer : `discover`
            // retombe alors sur son propre défaut, la popularité décroissante.
            sortBy = filters.discoverSort() ?: "popularity.desc",
            page = page,
            minRating = filters.minRating.takeIf { it > 0.0 },
            movieFrom = from.takeUnless { isTv },
            movieTo = to.takeUnless { isTv },
            tvFrom = from.takeIf { isTv },
            tvTo = to.takeIf { isTv },
        ).results
    }

    /**
     * Ce qu'une personne a joué, du plus récent au plus ancien.
     *
     * Trois nettoyages, tous nécessaires sur des réponses réelles :
     *
     * - **dédoublonnage** sur (id, type) : un acteur crédité dans plusieurs
     *   épisodes d'une série y apparaît une fois par épisode ;
     * - **sans affiche, écarté** : la grille est faite d'affiches, une entrée
     *   vide n'y est qu'un trou qu'on ne sait pas nommer ;
     * - **tri par date décroissante**, les sans-date en fin. TMDB rend l'ordre
     *   de sa base, qui n'a aucun sens à l'écran ; ce qu'on cherche en ouvrant
     *   une filmographie, c'est « qu'a-t-il fait récemment ».
     */
    suspend fun personCredits(apiKey: String, personId: Int): List<TmdbItem> =
        api.personCredits(personId, apiKey, language).cast
            .filter { it.posterPath != null }
            .distinctBy { it.id to it.isTv }
            .sortedByDescending { it.year ?: "" }

    /**
     * Découverte à plusieurs genres et bande de votes — voir [TmdbApi.discoverMood].
     *
     * Les titres sans affiche sont écartés ici plutôt qu'à l'affichage : une
     * main de cartes faite d'affiches ne peut rien faire d'un trou, et la carte
     * suivante prendra sa place sans que personne ne remarque le manque.
     */
    suspend fun discoverMood(
        apiKey: String,
        isTv: Boolean,
        genres: List<Int> = emptyList(),
        sansGenres: List<Int> = emptyList(),
        sortBy: String = "vote_average.desc",
        page: Int = 1,
        minRating: Double? = null,
        minVotes: Int? = null,
        maxVotes: Int? = null,
        maxRuntime: Int? = null,
        minRuntime: Int? = null,
        before: String? = null,
    ): List<TmdbItem> = api.discoverMood(
        media = if (isTv) "tv" else "movie",
        apiKey = apiKey,
        language = language,
        // Le tube, jamais la virgule : voir TmdbApi.discoverMood.
        genres = genres.takeIf { it.isNotEmpty() }?.joinToString("|"),
        // La virgule ici : on écarte tout ce qui porte l'un **ou** l'autre.
        sansGenres = sansGenres.takeIf { it.isNotEmpty() }?.joinToString(","),
        sortBy = sortBy,
        page = page,
        minRating = minRating,
        minVotes = minVotes,
        maxVotes = maxVotes,
        maxRuntime = maxRuntime.takeUnless { isTv },
        minRuntime = minRuntime.takeUnless { isTv },
        movieBefore = before.takeUnless { isTv },
        tvBefore = before.takeIf { isTv },
    ).results.filter { it.posterPath != null }

    suspend fun collection(apiKey: String, id: Int): CollectionDetails =
        api.collection(id, apiKey, language)

    suspend fun movieDetails(apiKey: String, id: Int): MovieDetails =
        api.movieDetails(id, apiKey, language)

    suspend fun tvDetails(apiKey: String, id: Int): TvDetails =
        api.tvDetails(id, apiKey, language)

    suspend fun season(apiKey: String, id: Int, season: Int): SeasonDetails =
        relativeEpisodeNumbers(api.season(id, season, apiKey, language))

    /**
     * Meilleure bande-annonce d'un titre, langue de l'utilisateur d'abord.
     *
     * [appended] est la liste déjà arrivée avec la fiche (`append_to_response`),
     * donc gratuite. TMDB l'a filtrée sur `language` : sur un titre qui n'a pas
     * de bande-annonce française elle est **vide**, ce qui n'est pas la même
     * chose que « ce titre n'a pas de bande-annonce ». D'où la seconde requête,
     * en anglais, déclenchée seulement dans ce cas — la plupart des titres
     * doublés n'en auront jamais besoin.
     *
     * Rend null quand il n'y a rien de jouable : l'appelant n'affiche alors pas
     * le bouton, plutôt que d'en afficher un qui échoue.
     */
    suspend fun bestTrailer(
        apiKey: String,
        id: Int,
        isTv: Boolean,
        appended: List<TmdbVideo>,
    ): TmdbVideo? {
        appended.bestTrailer(language)?.let { return it }
        return runCatching {
            api.videos(if (isTv) "tv" else "movie", id, apiKey, FALLBACK_LANGUAGE).results
        }.getOrNull()?.bestTrailer(language)
    }

    /**
     * Identifiant IMDB (`tt…`) du titre, ou null si TMDB n'en connaît pas.
     *
     * Mémoïsé pour la durée du processus, et **les absences avec** : un titre
     * sans IMDB n'en gagnera pas un pendant la session, et sans cette entrée
     * négative chaque ouverture de fiche repayerait l'aller-retour pour
     * réapprendre la même chose. La correspondance est immuable, aucun TTL ne
     * se justifie.
     */
    suspend fun imdbId(apiKey: String, isTv: Boolean, id: Int): String? {
        if (apiKey.isBlank()) return null
        val key = (if (isTv) "tv" else "movie") to id
        // Lecture et écriture sous le verrou, mais jamais l'appel réseau dedans :
        // tenir un Mutex pendant une requête bloquerait toutes les fiches.
        imdbIdsVerrou.withLock {
            if (imdbIds.containsKey(key)) return imdbIds[key]
        }
        // Le `Result` compte : `getOrNull()` confondrait « TMDB répond que ce
        // titre n'a pas d'IMDB » et « la requête a échoué ». Seul le premier cas
        // se mémorise — mettre null en cache sur un timeout condamnerait le
        // titre pour toute la session alors que rien ne le disqualifie.
        val answer = try {
            Result.success(api.externalIds(if (isTv) "tv" else "movie", id, apiKey).imdbId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        if (answer.isFailure) return null
        val found = answer.getOrNull()?.takeIf { it.startsWith("tt") }
        imdbIdsVerrou.withLock { imdbIds[key] = found }
        return found
    }

    private companion object {
        /**
         * Partagé par toutes les instances, et il le faut : `TmdbRepository` est
         * construit à la demande dans chaque ViewModel, un cache d'instance ne
         * survivrait donc à aucune navigation.
         *
         * La valeur est nullable et l'entrée, elle, existe ou non : `containsKey`
         * distingue « on sait qu'il n'y en a pas » de « on n'a pas encore
         * cherché », ce qu'une simple lecture à null ne saurait pas faire.
         */
        val imdbIds = mutableMapOf<Pair<String, Int>, String?>()

        /**
         * Protège [imdbIds] : plusieurs ViewModels peuvent ouvrir une fiche en
         * même temps, sur des coroutines différentes. Un `HashMap` modifié en
         * parallèle peut lever ou se corrompre, et `containsKey` puis `get` ne
         * forment pas une lecture atomique sans ce verrou.
         */
        val imdbIdsVerrou = Mutex()

        /**
         * Anglais : c'est la langue dans laquelle TMDB a une bande-annonce quand
         * il n'en a qu'une, parce que c'est celle que les studios déposent.
         */
        const val FALLBACK_LANGUAGE = "en-US"
    }
}

/**
 * Verdict d'une vérification de clé TMDB.
 *
 * Trois états et non deux : « pas valide » recouvrirait à la fois une clé fausse
 * et un réseau absent, deux situations qui n'appellent pas la même action de la
 * part de qui vient d'installer l'application.
 */
enum class KeyCheck {
    /** Le service a répondu : la clé fonctionne. */
    VALID,

    /** 401 : le service refuse cette clé. */
    REJECTED,

    /** Aucune réponse exploitable — réseau, DNS, panne. La clé n'est pas en cause. */
    UNREACHABLE,
}

/**
 * Certaines séries (One Piece, la plupart des animés) sont numérotées en
 * absolu chez TMDB : la saison 2 commence à l'épisode 62. Le reste de l'app
 * (épisode suivant, reprise, sources) raisonne en numéro relatif à la saison,
 * donc on ramène la saison à 1..n dès le chargement. Les spéciaux (saison 0)
 * et les saisons déjà numérotées à partir de 1 sont laissés tels quels.
 */
internal fun relativeEpisodeNumbers(details: SeasonDetails): SeasonDetails {
    if (details.seasonNumber <= 0) return details
    val first = details.episodes.filter { it.episodeNumber > 0 }.minOfOrNull { it.episodeNumber }
        ?: return details
    if (first <= 1) return details
    val offset = first - 1
    return details.copy(
        episodes = details.episodes.map {
            if (it.episodeNumber > 0) it.copy(episodeNumber = it.episodeNumber - offset) else it
        },
    )
}
