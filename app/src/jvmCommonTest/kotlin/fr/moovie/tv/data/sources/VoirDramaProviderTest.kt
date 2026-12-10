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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * voirdrama - **sans réseau**, sur des pages figées le 09/12/2026 (réduites à
 * ce que le provider lit ; identifiants d'embed factices).
 */
class VoirDramaProviderTest {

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

    /** Réponse de `ajaxsearchpro_search` : la recherche fouille aussi les synopsis. */
    private val recherche = """
        ___ASPSTART_HTML___<div id="asp-res-71959" class='item asp_r_pagepost'>
            <div class='asp_content'>
                <h3><a class="asp_res_url" href='https://voirdrama.to/drama/the-goblin/'>
                    The Goblin                                <span class='overlap'></span>
                </a></h3>
            </div>
        </div><div id="asp-res-2283" class='item asp_r_pagepost'>
            <div class='asp_content'>
                <h3><a class="asp_res_url" href='https://voirdrama.to/drama/goblin/'>
                    Goblin                                <span class='overlap'></span>
                </a></h3>
            </div>
        </div>___ASPEND_HTML___
    """.trimIndent()

    private val fiche = """
        <div class="post-content_item">
            <div class="summary-heading">
                <h5>
                    Start date				</h5>
            </div>
            <div class="summary-content">
                Dec  2, 2016			</div>
        </div>
        <ul class="main version-chap">
            <li class="wp-manga-chapter    ">
                <a href="https://voirdrama.to/drama/goblin/goblin-02-vostfr/">Goblin - 02 VOSTFR</a>
            </li>
            <li class="wp-manga-chapter    ">
                <a href="https://voirdrama.to/drama/goblin/goblin-01-vostfr/">Goblin - 01 VOSTFR</a>
            </li>
            <li class="wp-manga-chapter    ">
                <a href="https://voirdrama.to/drama/goblin/goblin-01-vf/">Goblin - 01 VF</a>
            </li>
        </ul>
    """.trimIndent()

    private val episodeVostfr = """
        <script>var thisChapterSources = {"☰ LECTEUR 6 VIDM":"<iframe src=\"https:\/\/voembed.net\/embed-aaaaaaaaaaaa.html\" scrolling=\"no\"><\/iframe>","☰ LECTEUR 3 RU":"<iframe src=\"https:\/\/my.mail.ru\/video\/embed\/1234567890\"><\/iframe>","☰ LECTEUR 4 VOE":"<iframe src=\"https:\/\/voe.sx\/e\/bbbbbbbbbbbb\"><\/iframe>"};</script>
    """.trimIndent()

    private val episodeVf = """
        <script>var thisChapterSources = {"☰ LECTEUR 1 VOE":"<iframe src=\"https:\/\/voe.sx\/e\/cccccccccccc\"><\/iframe>"};</script>
    """.trimIndent()

    private class Fake(private val routes: Map<String, String>) : HttpGateway {
        val demandes = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request
            val body = routes.entries.firstOrNull { request.url.endsWith(it.key) }?.value
                ?: return HttpResponse(404, request.url)
            return HttpResponse(200, request.url, body = body)
        }
    }

    private fun site(fiche: String = this.fiche) = Fake(
        mapOf(
            "/wp-admin/admin-ajax.php" to recherche,
            "/drama/goblin/" to fiche,
            "/drama/the-goblin/" to fiche.replace("2016", "2025"),
            "/goblin-01-vostfr/" to episodeVostfr,
            "/goblin-01-vf/" to episodeVf,
        ),
    )

    private val goblin = MediaRef.Episode(67915, "Goblin", "2016", 1, 1, "ko")

    @Test
    fun `chaque lien porte la langue de la page dont il sort`() = runTest {
        val liens = VoirDramaProvider(site()).sourcesFor(goblin)

        val parLangue = liens.groupBy({ it.language }, { it.url })
        assertEquals(
            listOf("https://voembed.net/embed-aaaaaaaaaaaa.html", "https://voe.sx/e/bbbbbbbbbbbb"),
            parLangue["VOSTFR"],
        )
        assertEquals(listOf("https://voe.sx/e/cccccccccccc"), parLangue["VF"])
        // mail.ru n'a pas d'extracteur : un lien qu'on ne sait pas lire n'est pas proposé.
        assertTrue(liens.none { "mail.ru" in it.url })
        assertEquals("vidmoly", liens.first { "voembed" in it.url }.hoster)
    }

    @Test
    fun `la recherche part en POST avec le formulaire du site`() = runTest {
        val fake = site()
        VoirDramaProvider(fake).sourcesFor(goblin)
        val post = fake.demandes.first { it.url.endsWith("/wp-admin/admin-ajax.php") }
        assertEquals(HttpMethod.POST, post.method)
        assertEquals("ajaxsearchpro_search", post.form?.get("action"))
        assertEquals("Goblin", post.form?.get("aspp"))
    }

    @Test
    fun `une fiche d une autre annee n est pas le titre`() = runTest {
        val liens = VoirDramaProvider(site()).sourcesFor(goblin.copy(year = "2019"))
        assertTrue(liens.isEmpty(), "$liens")
    }

    @Test
    fun `un episode absent de la liste n existe pas`() = runTest {
        val liens = VoirDramaProvider(site()).sourcesFor(goblin.copy(episode = 9))
        assertTrue(liens.isEmpty(), "$liens")
    }

    @Test
    fun `liste absente de la fiche - l adresse VOSTFR est formee comme le site la forme`() = runTest {
        val sansListe = fiche.substringBefore("<ul")
        val liens = VoirDramaProvider(site(sansListe)).sourcesFor(goblin)
        assertTrue(liens.isNotEmpty() && liens.all { it.language == "VOSTFR" }, "$liens")
        assertEquals(
            "https://voirdrama.to/drama/goblin/goblin-01-vostfr/",
            VoirDramaProvider.adresseEpisode("https://voirdrama.to/drama/goblin/", 1),
        )
    }

    @Test
    fun `un titre non asiatique ne coute aucune requete`() = runTest {
        val fake = site()
        val liens = VoirDramaProvider(fake).sourcesFor(goblin.copy(originalLanguage = "en"))
        assertTrue(liens.isEmpty())
        assertTrue(fake.demandes.isEmpty(), "${fake.demandes.map { it.url }}")
        assertTrue(VoirDramaProvider.couvre(null))
        assertFalse(VoirDramaProvider.couvre("fr"))
    }

    @Test
    fun `un film n est pas cherche`() = runTest {
        val fake = site()
        assertTrue(VoirDramaProvider(fake).sourcesFor(MediaRef.Movie(1, "Goblin", "2016", "ko")).isEmpty())
        assertTrue(fake.demandes.isEmpty())
    }

    @Test
    fun `saison suivante - la fiche doit porter le numero de saison`() {
        val s2 = goblin.copy(season = 2)
        assertTrue(VoirDramaProvider.titreConfirme("Goblin 2", s2))
        assertTrue(VoirDramaProvider.titreConfirme("Goblin Saison 2", s2))
        assertFalse(VoirDramaProvider.titreConfirme("Goblin", s2))
        assertFalse(VoirDramaProvider.titreConfirme("The Goblin", goblin))
        assertTrue(VoirDramaProvider.titreConfirme("Gôblin", goblin))
    }

    @Test
    fun `resultats de recherche dans l ordre et limites aux fiches`() {
        val r = VoirDramaProvider.resultatsDe(recherche)
        assertEquals(listOf("The Goblin", "Goblin"), r.map { it.titre })
        assertEquals("https://voirdrama.to/drama/goblin/", r[1].url)
    }
}
