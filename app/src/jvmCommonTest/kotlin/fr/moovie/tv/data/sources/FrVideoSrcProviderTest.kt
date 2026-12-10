package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * frvideosrc - **sans réseau**, sur des réponses figées le 09/12/2026. Jetons
 * et identifiants d'embed factices.
 *
 * La forme réelle ne déclare jamais de langue ([filmReel], [serie]) : ce qui
 * se passe alors a été mesuré à l'écoute (voir la KDoc du provider). Films :
 * VF. Épisodes : mélangés, donc non émis.
 */
class FrVideoSrcProviderTest {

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

    private fun page(type: String, id: String) = """
        <body class="embed-body">
        <script>
        fetch('/api/embed-links', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ type: '$type', id: "$id", token: "ZmFrZXxmYWtl.0123456789abcdef" })
        });
        </script></body>
    """.trimIndent()

    /** Titre absent : la page répond 200, mais sans jeton. */
    private val pageVide = """<body class="embed-body"><div class="_player"></div></body>"""

    /** Film qui déclare sa langue dans un champ dédié : VF. */
    private val film = """
        {"ok": true, "type": "movie", "language": "VF", "sources": [
          {"id": "mixdrop-co-1", "name": "mixdrop.co", "url": "https://mxdrop.to/e/aaaaaaaaaaaaaa", "rank": 4},
          {"id": "supervideo-tv-5", "name": "supervideo.tv", "url": "https://superplayer.ws/e/bbbbbbbbbbbb", "rank": 2},
          {"id": "dropload-io-15", "name": "dropload.io", "url": "https://dr0pstream.com/e/cccccccccccc", "rank": 1},
          {"id": "interne", "name": "frvideosrc", "url": "https://frvideosrc.co/embed/x", "rank": 3}
        ]}
    """.trimIndent()

    /** Film sous-titré : la langue est dite par le titre de la réponse et par un lecteur. */
    private val filmVostfr = """
        {"ok": true, "type": "movie", "movie": {"title": "Film factice", "description": "Version VOSTFR"}, "sources": [
          {"name": "dropload.io", "url": "https://dr0pstream.com/e/gggggggggggg", "rank": 1},
          {"name": "supervideo.tv VOSTFR", "url": "https://superplayer.ws/e/hhhhhhhhhhhh", "rank": 2}
        ]}
    """.trimIndent()

    /**
     * Forme exacte de la réponse réelle d'un film : aucun champ de langue, des
     * lecteurs nommés d'après leur hébergeur.
     */
    private val filmReel = """
        {"ok": true, "type": "movie", "sources": [
          {"id": "dropload-io-15", "name": "dropload.io", "embed": true, "kind": "embed", "url": "https://dr0pstream.com/e/kkkkkkkkkkkk", "rank": 1},
          {"id": "supervideo-tv-5", "name": "supervideo.tv", "embed": true, "kind": "embed", "url": "https://superplayer.ws/e/llllllllllll", "rank": 2}
        ]}
    """.trimIndent()

    /** Film muet sur sa langue, dont le titre contient « French » : défaut mesuré. */
    private val filmMuet = """
        {"ok": true, "type": "movie", "title": "The French Film", "sources": [
          {"name": "dropload.io", "url": "https://dr0pstream.com/e/iiiiiiiiiiii", "rank": 1},
          {"name": "supervideo.tv", "label": "VF", "url": "https://superplayer.ws/e/jjjjjjjjjjjj", "rank": 2}
        ]}
    """.trimIndent()

    private val serie = """
        {"ok": true, "type": "tv", "tv": {"title": "Série", "seasons": [
          {"season_number": 1, "episodes": [
            {"episode_number": 1, "title": "", "description": "", "sources": [
              {"name": "dropload.io", "url": "https://dr0pstream.com/e/dddddddddddd", "rank": 1}]},
            {"episode_number": 2, "title": "Épisode 2 VOSTFR", "description": "", "sources": [
              {"name": "supervideo.tv", "url": "https://superplayer.ws/e/eeeeeeeeeeee", "rank": 1}]}
          ]},
          {"season_number": 2, "episodes": [
            {"episode_number": 1, "title": "", "description": "", "sources": [
              {"name": "dropload.io", "label": "VF", "url": "https://dr0pstream.com/e/ffffffffffff", "rank": 1}]}
          ]}
        ]}}
    """.trimIndent()

    private class Fake(private val routes: Map<String, String>) : HttpGateway {
        val demandes = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request
            val body = routes.entries.firstOrNull { request.url.substringBefore('?').endsWith(it.key) }?.value
                ?: return HttpResponse(404, request.url)
            return HttpResponse(200, request.url, body = body)
        }
    }

    private val matrix = MediaRef.Movie(603, "Matrix", "1999", "en")

    @Test
    fun `film - lecteurs dans l ordre du site, en VF, sans lien interne`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt0133093"), "/api/embed-links" to film))
        val liens = FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix)

        assertTrue(liens.all { it.language == "VF" }, "$liens")
        assertTrue(liens.none { "frvideosrc." in it.url })
        val ordre = liens.map { it.url }
        assertEquals("https://dr0pstream.com/e/cccccccccccc", ordre.first())
        assertTrue(ordre.indexOf("https://superplayer.ws/e/bbbbbbbbbbbb") == 1, "$ordre")
        assertEquals("dropload", liens.first().hoster)

        // Le jeton de la page est rendu tel quel, en JSON, sans en-tête Origin.
        val post = fake.demandes.first { it.url.endsWith("/api/embed-links") }
        assertEquals(HttpMethod.POST, post.method)
        assertEquals(
            """{"type":"movie","id":"tt0133093","token":"ZmFrZXxmYWtl.0123456789abcdef"}""",
            post.json,
        )
        assertTrue(post.headers.keys.none { it.equals("Origin", ignoreCase = true) })
    }

    @Test
    fun `film VOSTFR - etiquete VOSTFR, jamais VF`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt0133093"), "/api/embed-links" to filmVostfr))
        val liens = FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix)

        assertEquals(
            listOf("https://dr0pstream.com/e/gggggggggggg", "https://superplayer.ws/e/hhhhhhhhhhhh"),
            liens.map { it.url },
        )
        assertTrue(liens.all { it.language == "VOSTFR" }, "$liens")
    }

    @Test
    fun `film sans langue declaree - VF, le defaut mesure`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt0133093"), "/api/embed-links" to filmMuet))
        val liens = FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix)

        // « French » dans un titre ne dit rien de la piste : c'est le défaut des
        // films qui s'applique, pas une détection.
        assertEquals(
            listOf("https://dr0pstream.com/e/iiiiiiiiiiii", "https://superplayer.ws/e/jjjjjjjjjjjj"),
            liens.map { it.url },
        )
        assertTrue(liens.all { it.language == "VF" }, "$liens")
    }

    @Test
    fun `film - forme reelle de la reponse, sans aucune langue - VF`() = runTest {
        val fake = Fake(mapOf("/movie/0137523" to page("movie", "tt0137523"), "/api/embed-links" to filmReel))
        val liens = FrVideoSrcProvider(fake) { "tt0137523" }
            .sourcesFor(MediaRef.Movie(550, "Fight Club", "1999", "en"))

        assertEquals(2, liens.size, "$liens")
        assertTrue(liens.all { it.language == "VF" }, "$liens")
        assertEquals(listOf("dropload", "supervideo"), liens.map { it.hoster })
    }

    @Test
    fun `detection de langue - marqueurs de doublage seulement`() {
        assertEquals("VOSTFR", FrVideoSrcProvider.langueDetectee("Episode 3 VOSTFR"))
        assertEquals("VOSTFR", FrVideoSrcProvider.langueDetectee("vost"))
        assertEquals("VF", FrVideoSrcProvider.langueDetectee("TrueFrench 1080p"))
        assertEquals("VF", FrVideoSrcProvider.langueDetectee("en version française"))
        assertEquals(null, FrVideoSrcProvider.langueDetectee("The French Film"))
        assertEquals(null, FrVideoSrcProvider.langueDetectee("dropload.io"))
    }

    @Test
    fun `l identifiant garde ses zeros`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt0133093"), "/api/embed-links" to film))
        FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix)
        assertTrue(fake.demandes.any { it.url.substringBefore('?').endsWith("/movie/0133093") })
    }

    @Test
    fun `une page qui parle d un autre titre n est pas suivie`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt2232656"), "/api/embed-links" to film))
        val liens = FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix)
        assertTrue(liens.isEmpty())
        assertTrue(fake.demandes.none { it.url.endsWith("/api/embed-links") })
    }

    @Test
    fun `titre absent - page sans jeton, liste vide`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to pageVide))
        assertTrue(FrVideoSrcProvider(fake) { "tt0133093" }.sourcesFor(matrix).isEmpty())
    }

    @Test
    fun `sans id IMDb le catalogue se tait sans requete`() = runTest {
        val fake = Fake(emptyMap())
        assertTrue(FrVideoSrcProvider(fake) { null }.sourcesFor(matrix).isEmpty())
        assertTrue(fake.demandes.isEmpty())
    }

    @Test
    fun `episode - le bon episode de la bonne saison, langue annoncee`() = runTest {
        val fake = Fake(mapOf("/serial/0364845" to page("tv", "tt0364845"), "/api/embed-links" to serie))
        val p = FrVideoSrcProvider(fake) { "tt0364845" }

        val s1e2 = p.sourcesFor(MediaRef.Episode(4614, "Série", null, 1, 2))
        assertEquals(listOf("https://superplayer.ws/e/eeeeeeeeeeee"), s1e2.map { it.url })
        assertEquals("VOSTFR", s1e2.single().language)

        val s2e1 = p.sourcesFor(MediaRef.Episode(4614, "Série", null, 2, 1, "en"))
        assertEquals(listOf("https://dr0pstream.com/e/ffffffffffff"), s2e1.map { it.url })
        assertEquals("VF", s2e1.single().language)

        assertTrue(p.sourcesFor(MediaRef.Episode(4614, "Série", null, 3, 1)).isEmpty())
    }

    @Test
    fun `episode muet sur sa langue - non emis, ni VF ni VO`() = runTest {
        // Mesuré : ce catalogue sert des épisodes doublés et d'autres en anglais
        // sans sous-titres, sous la même forme de réponse. Aucun défaut n'est sûr.
        val fake = Fake(mapOf("/serial/0364845" to page("tv", "tt0364845"), "/api/embed-links" to serie))
        val p = FrVideoSrcProvider(fake) { "tt0364845" }
        assertTrue(p.sourcesFor(MediaRef.Episode(4614, "Série", null, 1, 1, "en")).isEmpty())
    }

    @Test
    fun `une page film ne vaut pas pour une serie`() = runTest {
        val fake = Fake(mapOf("/serial/0364845" to page("movie", "tt0364845"), "/api/embed-links" to serie))
        val liens = FrVideoSrcProvider(fake) { "tt0364845" }.sourcesFor(MediaRef.Episode(4614, "Série", null, 2, 1))
        assertTrue(liens.isEmpty())
    }

    @Test
    fun `la page du lecteur est demandee hors cache, une cle differente a chaque fois`() = runTest {
        val fake = Fake(mapOf("/movie/0133093" to page("movie", "tt0133093"), "/api/embed-links" to film))
        val provider = FrVideoSrcProvider(fake) { "tt0133093" }
        provider.sourcesFor(matrix)
        provider.sourcesFor(matrix)
        val pages = fake.demandes.map { it.url }.filter { "/movie/" in it }
        assertEquals(2, pages.size)
        assertTrue(pages.all { "?_=" in it }, "paramètre anti-cache absent : $pages")
        assertTrue(pages[0] != pages[1], "la même clé de cache resservirait un jeton périmé : $pages")
        // Le Referer de l'appel à l'API est la page réellement chargée.
        val referers = fake.demandes.filter { it.url.endsWith("/api/embed-links") }.map { it.headers["Referer"] }
        assertEquals(pages, referers)
    }
}
