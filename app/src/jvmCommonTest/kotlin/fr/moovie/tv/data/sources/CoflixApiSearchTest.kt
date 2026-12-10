package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Recherche Coflix par l'API REST de WordPress, page HTML en repli - **sans
 * réseau**, sur les réponses réelles capturées le 10/12/2026 (`wpjson_*.json`,
 * `search_429.html`) et les pages du 23/10/2026 déjà dans `resources/coflix/`.
 */
class CoflixApiSearchTest {

    @BeforeTest
    fun magasinsEnMemoire() {
        useInMemoryStores()
        DomainBook.oublie()
    }

    @AfterTest
    fun magasinsSurFichier() {
        DomainBook.oublie()
        useFileStores()
    }

    private fun fixture(name: String): String {
        val f = File("src/jvmCommonTest/resources/coflix/$name")
        check(f.exists()) { "fixture $name absente (${f.absolutePath})" }
        return f.readText()
    }

    /** Passerelle à statut choisi par route : la première clé contenue dans l'URL l'emporte. */
    private class Fake(private val routes: Map<String, Pair<Int, String>>) : HttpGateway {
        val requested = mutableListOf<String>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requested += request.url
            val (status, body) = routes.entries.firstOrNull { request.url.contains(it.key) }?.value
                ?: return HttpResponse(404, request.url)
            return HttpResponse(status, request.url, body = body)
        }
    }

    private val api = "/wp-json/wp/v2/search?search="
    private val err502 = 502 to "<html><head><title>502 Bad Gateway</title></head></html>"
    private val err429 get() = 429 to fixture("search_429.html")

    // --- Lecture de la réponse de l'API ---

    @Test
    fun `serie trouvee par l'API, homonymes ecartes`() {
        val json = fixture("wpjson_breaking.json")
        assertEquals(listOf("breaking-bad"), CoflixProvider.slugsFromApi(json, "Breaking Bad", movie = false))
        // « El Camino : Un film « Breaking Bad » » contient le titre mais n'est pas le titre.
        assertEquals(emptyList(), CoflixProvider.slugsFromApi(json, "Breaking Bad", movie = true))
    }

    @Test
    fun `film trouve par l'API, titre exact seulement`() {
        assertEquals(
            listOf("oppenheimer"),
            CoflixProvider.slugsFromApi(fixture("wpjson_oppenheimer.json"), "Oppenheimer", movie = true),
        )
        val intouchables = fixture("wpjson_intouchables.json")
        assertEquals(listOf("intouchables"), CoflixProvider.slugsFromApi(intouchables, "Intouchables", movie = true))
        // Le remake n'est pas l'original.
        assertEquals(emptyList(), CoflixProvider.slugsFromApi(intouchables, "Intouchable", movie = true))
    }

    @Test
    fun `entites HTML decodees et type respecte`() {
        val dune = fixture("wpjson_dune.json")
        assertEquals(listOf("dune"), CoflixProvider.slugsFromApi(dune, "Dune", movie = true))
        // Le titre de l'API porte « Dune &#8211; Deuxième partie ».
        assertEquals(
            listOf("dune-deuxieme-partie"),
            CoflixProvider.slugsFromApi(dune, "Dune : Deuxième partie", movie = true),
        )
        assertEquals(listOf("dune-prophecy"), CoflixProvider.slugsFromApi(dune, "Dune : Prophecy", movie = false))
        // Une série n'est pas un film, et l'inverse.
        assertEquals(emptyList(), CoflixProvider.slugsFromApi(dune, "Dune : Prophecy", movie = true))
        assertEquals(emptyList(), CoflixProvider.slugsFromApi(dune, "Dune", movie = false))
    }

    @Test
    fun `JSON illisible ou page d'erreur rendent une liste vide`() {
        assertEquals(emptyList(), CoflixProvider.slugsFromApi(fixture("search_429.html"), "Dune", movie = true))
        assertEquals(emptyList(), CoflixProvider.slugsFromApi("{\"code\":\"rest_no_route\"}", "Dune", movie = true))
        assertEquals(emptyList(), CoflixProvider.slugsFromApi("[]", "Dune", movie = true))
    }

    // --- Chaîne complète ---

    @Test
    fun `un 429 sur la page de recherche n'empeche plus de trouver la serie`() = runTest {
        val gw = Fake(
            linkedMapOf(
                api to (200 to fixture("wpjson_breaking.json")),
                "/?s=" to err429,
                "/episode/breaking-bad-1x1/" to (200 to fixture("episode_bb_1x1_full.html")),
                "id=10501" to (200 to fixture("embed_bb_1x1.html")),
            ),
        )
        val links = CoflixProvider(gw)
            .sourcesFor(MediaRef.Episode(1396, "Breaking Bad", "2008", season = 1, episode = 1))
        assertTrue(links.isNotEmpty())
        assertTrue(gw.requested.any { it.endsWith(api + "Breaking+Bad&per_page=20") }, "${gw.requested}")
        // L'API a suffi : la page HTML n'est pas demandée.
        assertTrue(gw.requested.none { "/?s=" in it }, "${gw.requested}")
    }

    // Réponse de l'API au format réel, pour le titre dont on a la fiche capturée.
    private val apiMatrix =
        """[{"id":1,"title":"Matrix","url":"https:\/\/coflix.esq\/film\/matrix\/","type":"post","subtype":"movies"}]"""

    @Test
    fun `film trouve par l'API, la fiche confirme par l'id TMDB`() = runTest {
        fun gw() = Fake(
            linkedMapOf(
                api to (200 to apiMatrix),
                "/?s=" to err429,
                "/film/matrix/" to (200 to fixture("film_matrix_full.html")),
                "id=48579" to (200 to fixture("embed_matrix.html")),
            ),
        )
        assertTrue(CoflixProvider(gw()).sourcesFor(MediaRef.Movie(603, "Matrix", "1999")).isNotEmpty())
        // Même titre exact, autre id TMDB : l'API ne donnant pas l'année, la fiche tranche.
        assertTrue(CoflixProvider(gw()).sourcesFor(MediaRef.Movie(999, "Matrix", "1999")).isEmpty())
    }

    @Test
    fun `sans data-cfp, la fiche trouvee par l'API se confirme par l'annee d'en-tete`() = runTest {
        val sansCfp = fixture("film_matrix_full.html").replace(Regex("data-cfp=\"[^\"]*\""), "")
        fun gw() = Fake(
            linkedMapOf(
                api to (200 to apiMatrix),
                "/film/matrix/" to (200 to sansCfp),
                "id=48579" to (200 to fixture("embed_matrix.html")),
            ),
        )
        assertTrue(CoflixProvider(gw()).sourcesFor(MediaRef.Movie(603, "Matrix", "1999")).isNotEmpty())
        assertTrue(CoflixProvider(gw()).sourcesFor(MediaRef.Movie(603, "Matrix", "2021")).isEmpty())
    }

    @Test
    fun `repli sur la page HTML quand l'API repond 502`() = runTest {
        val gw = Fake(
            linkedMapOf(
                api to err502,
                "/?s=Breaking+Bad" to (200 to fixture("search_bb.html")),
                "/episode/breaking-bad-1x1/" to (200 to fixture("episode_bb_1x1_full.html")),
                "id=10501" to (200 to fixture("embed_bb_1x1.html")),
            ),
        )
        val links = CoflixProvider(gw)
            .sourcesFor(MediaRef.Episode(1396, "Breaking Bad", "2008", season = 1, episode = 1))
        assertTrue(links.isNotEmpty())
        assertTrue(gw.requested.any { "/?s=Breaking+Bad" in it }, "${gw.requested}")
    }

    @Test
    fun `repli sur la page HTML quand l'API ne trouve rien`() = runTest {
        val gw = Fake(
            linkedMapOf(
                api to (200 to "[]"),
                "/?s=Matrix" to (200 to fixture("search_matrix.html")),
                "/film/matrix/" to (200 to fixture("film_matrix.html")),
                "id=48579" to (200 to fixture("embed_matrix.html")),
            ),
        )
        assertTrue(CoflixProvider(gw).sourcesFor(MediaRef.Movie(603, "Matrix", "1999")).isNotEmpty())
    }

    @Test
    fun `API en 502 et page en 429 - liste vide, sans nouvelle tentative`() = runTest {
        val gw = Fake(linkedMapOf(api to err502, "/?s=" to err429))
        val links = CoflixProvider(gw)
            .sourcesFor(MediaRef.Episode(1396, "Breaking Bad", "2008", season = 1, episode = 1))
        assertTrue(links.isEmpty())
        assertEquals(1, gw.requested.count { api in it }, "${gw.requested}")
        assertEquals(1, gw.requested.count { "/?s=" in it }, "${gw.requested}")
    }
}
