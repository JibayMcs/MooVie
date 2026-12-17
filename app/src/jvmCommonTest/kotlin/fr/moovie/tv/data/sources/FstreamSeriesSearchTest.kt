package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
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
 * fstream - lecture des résultats de série groupée (`data-seasons`), sans réseau.
 *
 * Une série apparaît sous une seule entrée, sans lien ; ses saisons sont en JSON
 * dans `data-seasons`. Chaque saison doit devenir un résultat distinct, et la
 * recherche doit retenir la page de la bonne saison. Titres et domaines fictifs.
 */
class FstreamSeriesSearchTest {

    @BeforeTest
    fun avant() {
        // Même discipline que FstreamRetryTest : objet de processus remis à zéro,
        // magasins en mémoire pour ne pas toucher à la vraie copie.
        useInMemoryStores()
        DomainBook.oublie()
    }

    @AfterTest
    fun apres() {
        DomainBook.oublie()
        useFileStores()
    }

    private val principal = "https://principal.example"
    private val secours = "https://secours.example"

    private val annuaire = """
        {"version":1,"providers":{"fstream":["$principal","$secours"]}}
    """.trimIndent()

    /** Entrée groupée, telle que servie : entités HTML pour les guillemets, `\/` dans le JSON. */
    private val serieGroupee = """
        <div class='search-item search-series' onclick='showSeasons(this)' data-seasons='[{&quot;n&quot;:1,&quot;l&quot;:&quot;\/168249-serie-exemple-2019-saison-1.html&quot;,&quot;p&quot;:&quot;https:\/\/image.example\/x.jpg&quot;},{&quot;n&quot;:2,&quot;l&quot;:&quot;\/170721-serie-exemple-2019-saison-2.html&quot;,&quot;p&quot;:&quot;https:\/\/image.example\/y.jpg&quot;}]'><div class='search-poster'><img src='https://image.example/x.jpg' alt='Serie Exemple (2019)' loading='lazy'></div><div class='search-info'><div class='search-title'>Serie Exemple (2019) - série</div></div></div>
    """.trimIndent()

    private val film = """
        <div class='search-item' onclick="location.href='/15126456-film-exemple.html'"><div class='search-poster'><img src='https://image.example/z.jpg' alt='Film Exemple' loading='lazy'></div><div class='search-info'><div class='search-title'>Film Exemple (1983)</div></div></div>
    """.trimIndent()

    /** Ancien format, « Titre - Saison N » avec lien `location.href`. */
    private val anciennesSaisons = """
        <div class='search-item' onclick="location.href='/168249-serie-exemple-2019-saison-1.html'"><div class='search-info'><div class='search-title'>Serie Exemple - Saison 1</div></div></div>
        <div class='search-item' onclick="location.href='/170721-serie-exemple-2019-saison-2.html'"><div class='search-info'><div class='search-title'>Serie Exemple - Saison 2</div></div></div>
    """.trimIndent()

    private val serie1 = MediaRef.Episode(1, "Serie Exemple", "2019", 1, 1)
    private val serie2 = MediaRef.Episode(1, "Serie Exemple", "2019", 2, 1)
    private val serie3 = MediaRef.Episode(1, "Serie Exemple", "2019", 3, 1)
    private val filmRef = MediaRef.Movie(2, "Film Exemple", "1983")

    /**
     * Passerelle factice : répond à l'annuaire, à la recherche (corps fourni par
     * l'appelant) et aux lecteurs, et note chaque requête de lecteur.
     */
    private class Passerelle(
        private val annuaire: String,
        private val recherche: String,
    ) : HttpGateway {
        val requetes = mutableListOf<String>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            if (request.url.endsWith("domains.json")) {
                return HttpResponse(status = 200, url = request.url, headers = emptyMap(), body = annuaire)
            }
            requetes += request.url
            val corps = when {
                "search.php" in request.url -> recherche
                "episodes_p.php" in request.url -> LECTEURS_EPISODE
                "film_api.php" in request.url -> LECTEURS_FILM
                else -> return null
            }
            return HttpResponse(status = 200, url = request.url, headers = emptyMap(), body = corps)
        }

        fun episodes() = requetes.filter { "episodes_p.php" in it }
        fun films() = requetes.filter { "film_api.php" in it }

        private companion object {
            const val LECTEURS_EPISODE = """{"vf":{"1":{"premium":"https://cdn.example/ep.m3u8"}}}"""
            const val LECTEURS_FILM = """{"players":{"vidzy":{"default":"https://cdn.example/fc.m3u8"}}}"""
        }
    }

    private fun passerelle(recherche: String) = Passerelle(annuaire, recherche)

    private fun fournisseur(gw: Passerelle) = FstreamProvider(gw, attente = {})

    @Test
    fun `saison 2 d'une serie groupee retient la page saison 2 et jamais la saison 1`() = runTest {
        val gw = passerelle(serieGroupee)

        val sources = fournisseur(gw).sourcesFor(serie2)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=170721"), gw.episodes())
    }

    @Test
    fun `saison 1 d'une serie groupee retient la page saison 1`() = runTest {
        val gw = passerelle(serieGroupee)

        val sources = fournisseur(gw).sourcesFor(serie1)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=168249"), gw.episodes())
    }

    @Test
    fun `saison absente de la serie groupee ne renvoie rien`() = runTest {
        val gw = passerelle(serieGroupee)

        val sources = fournisseur(gw).sourcesFor(serie3)

        assertTrue(sources.isEmpty())
        assertTrue(gw.episodes().isEmpty())
    }

    @Test
    fun `un film dans le meme resultat est toujours retrouve`() = runTest {
        val gw = passerelle(serieGroupee + "\n" + film)

        val sources = fournisseur(gw).sourcesFor(filmRef)

        assertEquals("https://cdn.example/fc.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/film_api.php?id=15126456"), gw.films())
    }

    @Test
    fun `l'ancien format Titre - Saison N reste lu comme avant`() = runTest {
        val gw = passerelle(anciennesSaisons)

        val sources = fournisseur(gw).sourcesFor(serie2)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=170721"), gw.episodes())
    }

    @Test
    fun `data-seasons malforme est ignore sans exception`() = runTest {
        val tronque = """
            <div class='search-item search-series' data-seasons='[{&quot;n&quot;:1,'><div class='search-info'><div class='search-title'>Serie Exemple (2019) - série</div></div></div>
        """.trimIndent()
        val mauvaiseForme = """
            <div class='search-item search-series' data-seasons='{&quot;n&quot;:1}'><div class='search-info'><div class='search-title'>Serie Exemple (2019) - série</div></div></div>
        """.trimIndent()

        for (html in listOf(tronque, mauvaiseForme)) {
            val gw = passerelle(html)
            val sources = fournisseur(gw).sourcesFor(serie1)
            assertTrue(sources.isEmpty())
            assertTrue(gw.episodes().isEmpty())
        }
    }

    @Test
    fun `un data-seasons malforme n'empeche pas de lire un resultat classique voisin`() = runTest {
        val malforme = """
            <div class='search-item search-series' data-seasons='[{&quot;n&quot;:'><div class='search-info'><div class='search-title'>Serie Exemple (2019) - série</div></div></div>
        """.trimIndent()
        val gw = passerelle(malforme + "\n" + anciennesSaisons)

        val sources = fournisseur(gw).sourcesFor(serie2)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=170721"), gw.episodes())
    }

    @Test
    fun `une serie homonyme d'une autre annee n'est jamais servie`() = runTest {
        // L'animé (1999) absent du catalogue : la série de 2019 au même titre
        // ne doit pas le remplacer.
        val gw = passerelle(serieGroupee)

        val sources = fournisseur(gw).sourcesFor(MediaRef.Episode(1, "Serie Exemple", "1999", 1, 1))

        assertTrue(sources.isEmpty())
        assertTrue(gw.episodes().isEmpty())
    }

    /** Relevé réel du 17/12/2026 : « One Piece » sert la série Netflix, sans année au titre. */
    private val onePieceNetflix = """
        <div class='search-item search-series' data-seasons='[{&quot;n&quot;:1,&quot;l&quot;:&quot;\/15114819-one-piece-saison-1.html&quot;,&quot;p&quot;:&quot;x&quot;},{&quot;n&quot;:2,&quot;l&quot;:&quot;\/15125399-one-piece-saison-2-2023.html&quot;,&quot;p&quot;:&quot;y&quot;}]'><div class='search-info'><div class='search-title'>One Piece - série</div></div></div>
    """.trimIndent()

    @Test
    fun `l'anime One Piece ne recoit pas la serie Netflix homonyme`() = runTest {
        for (saison in 1..2) {
            val gw = passerelle(onePieceNetflix)
            val sources = fournisseur(gw).sourcesFor(MediaRef.Episode(37854, "One Piece", "1999", saison, 1))
            assertTrue(sources.isEmpty(), "saison $saison")
            assertTrue(gw.episodes().isEmpty(), "saison $saison")
        }
    }

    @Test
    fun `la serie Netflix One Piece est toujours servie`() = runTest {
        val gw = passerelle(onePieceNetflix)

        val sources = fournisseur(gw).sourcesFor(MediaRef.Episode(111110, "One Piece", "2023", 1, 1))

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=15114819"), gw.episodes())
    }

    @Test
    fun `une annee fausse dans le titre groupe ne fait pas perdre la serie`() = runTest {
        // « The Witcher - série (2022) » pour une série de 2019 : le lien fait foi.
        val witcher = """
            <div class='search-item search-series' data-seasons='[{&quot;n&quot;:2,&quot;l&quot;:&quot;\/1-the-witcher-saison-2.html&quot;},{&quot;n&quot;:4,&quot;l&quot;:&quot;\/4-the-witcher-saison-4-2019.html&quot;}]'><div class='search-info'><div class='search-title'>The Witcher - série (2022)</div></div></div>
        """.trimIndent()
        val gw = passerelle(witcher)

        val sources = fournisseur(gw).sourcesFor(MediaRef.Episode(71912, "The Witcher", "2019", 2, 1))

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(listOf("$principal/engine/ajax/episodes_p.php?id=1"), gw.episodes())
    }
}
