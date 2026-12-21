package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import java.io.File
import java.util.Collections
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * adkami, format relevé le 21/12/2026 - **sans réseau**.
 *
 * Toutes les fixtures sont de vraies captures du site (21/12/2026, sans cookie,
 * UA navigateur) : pages de recherche, fiches d'œuvre, pages d'épisode avec
 * lecteurs, pages qui ne portent que des redirections vers une plateforme
 * légale. La passerelle factice sert ces pages par URL et garde la trace des
 * requêtes.
 */
class AdkamiProviderTest {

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
        val f = File("src/jvmCommonTest/resources/adkami/$name")
        check(f.exists()) { "fixture $name absente (${f.absolutePath})" }
        return f.readText()
    }

    private val base = AdkamiProvider.BASE

    private fun episode(titre: String, annee: String?, saison: Int, ep: Int) =
        MediaRef.Episode(tmdbId = 1, title = titre, year = annee, season = saison, episode = ep)

    private fun passerelle(pages: Map<String, String>, journal: MutableList<String>) = HttpGateway { req ->
        journal += req.url
        pages[req.url]?.let { HttpResponse(200, req.url, body = it) }
    }

    // --- Recherche ------------------------------------------------------------

    @Test
    fun `la recherche lit identifiant, nom et annee des fiches anime`() {
        val r = AdkamiProvider.parseSearch(fixture("recherche_servant_x_service.html"))
        assertEquals(listOf(AdkamiProvider.Companion.Resultat("1934", "Servant x Service", 2013)), r)
    }

    @Test
    fun `la recherche approchee rend aussi les voisins, chacun avec son annee`() {
        val r = AdkamiProvider.parseSearch(fixture("recherche_lattaque_des_titans.html"))
        assertEquals(listOf("631" to 2013, "1592" to 2015), r.map { it.id to it.annee })
    }

    @Test
    fun `l'annee se confirme a un an pres, et jamais sans annee`() {
        assertTrue(AdkamiProvider.anneeCompatible(2013, 2013))
        assertTrue(AdkamiProvider.anneeCompatible(2012, 2013))
        assertFalse(AdkamiProvider.anneeCompatible(2015, 2013))
        assertFalse(AdkamiProvider.anneeCompatible(null, 2013))
    }

    // --- Confirmation du titre -------------------------------------------------

    @Test
    fun `le titre francais se confirme par les titres alternatifs de la fiche`() {
        val vise = AnimeSamaProvider.normalise("L'Attaque des Titans")
        assertTrue(AdkamiProvider.titreConfirme(vise, "Shingeki no Kyojin", fixture("fiche_shingeki_no_kyojin.html")))
        // La série dérivée porte « L'Attaque des Titans Junior High-school » : préfixe, pas égalité.
        assertFalse(
            AdkamiProvider.titreConfirme(vise, "Shingeki! Kyojin Chuugakkou", fixture("fiche_shingeki_kyojin_chuugakkou.html")),
        )
    }

    // --- Décodage des lecteurs ---------------------------------------------------

    @Test
    fun `les lecteurs masques se decodent avec la cle du script du site`() {
        assertEquals(
            "https://vidmoly.net/embed-x43oc3742tmj.html",
            AdkamiProvider.decodeLecteur(
                "https://www.youtube.com/embed/AmcWeXsbOzpfYWpofzID1HMQFjsFbghkaghyNQJ7ayI3yspudGvcYhZuHg==",
            ),
        )
        assertEquals(
            "https://voe.sx/e/x9zyzb9aoyap",
            AdkamiProvider.decodeLecteur("https://www.youtube.com/embed/AmcWeXsbOzpfe2knewbNHTJ90XARYQgwbUZxaEU="),
        )
    }

    @Test
    fun `un lecteur sans prefixe masque ou au contenu illisible ne rend rien`() {
        assertNull(AdkamiProvider.decodeLecteur("https://vidmoly.net/embed-x43oc3742tmj.html"))
        assertNull(AdkamiProvider.decodeLecteur("https://www.youtube.com/embed/QH2-TGUlwu4"))
        assertNull(AdkamiProvider.decodeLecteur("https://www.youtube.com/embed/"))
    }

    // --- Liste des épisodes et numérotation ------------------------------------

    @Test
    fun `la liste des episodes concorde URL et libelle, langue comprise`() {
        val e = AdkamiProvider.parseEpisodes(fixture("fiche_deadman_wonderland.html"), "27")
        val sept = e.filter { it.nature == 1 && it.numero == 7 }
        assertEquals(setOf("VF", "VOSTFR"), sept.map { it.langue }.toSet())
        assertEquals("/anime/27/7/1/1/1/", sept.single { it.langue == "VF" }.chemin("27"))
        assertEquals("/anime/27/7/1/2/1/", sept.single { it.langue == "VOSTFR" }.chemin("27"))
    }

    @Test
    fun `une saison qui repart de 1 est lue en relatif`() {
        val e = AdkamiProvider.parseEpisodes(fixture("fiche_kimetsu_no_yaiba.html"), "3347")
        assertEquals(6, AdkamiProvider.numeroCible(e, saison = 2, episode = 6))
        assertEquals(3, AdkamiProvider.numeroCible(e, saison = 4, episode = 3))
    }

    @Test
    fun `une saison qui prolonge la precedente est lue en absolu`() {
        val e = AdkamiProvider.parseEpisodes(fixture("fiche_jujutsu_kaisen.html"), "3922")
        // Saison 1 : 1 à 24 ; saison 2 : 25 à 47 ; saison 3 : 48 et suivants.
        assertEquals(30, AdkamiProvider.numeroCible(e, saison = 2, episode = 6))
        assertEquals(48, AdkamiProvider.numeroCible(e, saison = 3, episode = 1))
        assertNull(AdkamiProvider.numeroCible(e, saison = 5, episode = 1))
    }

    @Test
    fun `un numero au dela de la fin de la saison du site est refuse`() {
        fun entree(n: Int, s: Int) = AdkamiProvider.Companion.Entree(n, 1, 2, s, "VOSTFR")
        // Site : deux cours de 12 ; TMDB : une saison de 24, épisode 15 demandé en S1.
        val coupee = (1..12).map { entree(it, 1) } + (1..12).map { entree(it, 2) }
        assertEquals(12, AdkamiProvider.numeroCible(coupee, saison = 1, episode = 12))
        assertNull(AdkamiProvider.numeroCible(coupee, saison = 1, episode = 15))
        assertNull(AdkamiProvider.numeroCible(coupee, saison = 2, episode = 13))
        // Numérotation absolue : au-delà du dernier numéro de la saison.
        val absolue = (1..24).map { entree(it, 1) } + (25..47).map { entree(it, 2) }
        assertEquals(47, AdkamiProvider.numeroCible(absolue, saison = 2, episode = 23))
        assertNull(AdkamiProvider.numeroCible(absolue, saison = 2, episode = 24))
    }

    @Test
    fun `une saison qui ne commence ni a 1 ni a la suite de la precedente ne rend rien`() {
        fun entree(n: Int, s: Int) = AdkamiProvider.Companion.Entree(n, 1, 2, s, "VOSTFR")
        val trou = (1..12).map { entree(it, 1) } + (20..30).map { entree(it, 2) }
        assertNull(AdkamiProvider.numeroCible(trou, saison = 2, episode = 1))
        val sansPrecedente = (13..24).map { entree(it, 2) }
        assertNull(AdkamiProvider.numeroCible(sansPrecedente, saison = 2, episode = 1))
    }

    @Test
    fun `un episode choisit une entree par langue`() {
        val e = AdkamiProvider.parseEpisodes(fixture("fiche_jujutsu_kaisen.html"), "3922")
        val c = AdkamiProvider.choisirEntrees(e, episode("Jujutsu Kaisen", "2020", 2, 6))
        assertEquals(
            setOf("/anime/3922/30/1/1/2/", "/anime/3922/30/1/2/2/"),
            c.map { it.chemin("3922") }.toSet(),
        )
    }

    @Test
    fun `un film ne se lit que sur une fiche de film`() {
        val film = MediaRef.Movie(tmdbId = 1, title = "Le Tombeau des lucioles", year = "1988")
        val hotaru = AdkamiProvider.parseEpisodes(fixture("fiche_hotaru_no_haka.html"), "191")
        assertEquals(
            setOf("/anime/191/1/3/1/1/", "/anime/191/1/3/2/1/"),
            AdkamiProvider.choisirEntrees(hotaru, film).map { it.chemin("191") }.toSet(),
        )
        // Une fiche de série qui range un film à côté de ses épisodes ne dit pas lequel.
        val jjk = AdkamiProvider.parseEpisodes(fixture("fiche_jujutsu_kaisen.html"), "3922")
        assertTrue(AdkamiProvider.choisirEntrees(jjk, film).isEmpty())
    }

    // --- Page d'épisode ---------------------------------------------------------

    @Test
    fun `une page d'episode rend les hebergeurs lus, etiquetes de la langue`() {
        val vf = AdkamiProvider.Companion.Entree(7, 1, 1, 1, "VF")
        val liens = AdkamiProvider.liensDEpisode(fixture("episode_deadman_wonderland_7_vf.html"), vf)
        assertEquals(
            listOf(
                "vidmoly" to "https://vidmoly.net/embed-x43oc3742tmj.html",
                "voe" to "https://voe.sx/e/x9zyzb9aoyap",
                "lulustream" to "https://lulustream.com/e/lomh6h6qru78",
                "sibnet" to "https://video.sibnet.ru/shell.php?videoid=6160699",
            ),
            liens.map { it.hoster to it.url },
        )
        assertTrue(liens.all { it.language == "VF" })
    }

    @Test
    fun `dood, streamtape, sendvid et byse ne sont pas proposes`() {
        val vostfr = AdkamiProvider.Companion.Entree(7, 1, 2, 1, "VOSTFR")
        val liens = AdkamiProvider.liensDEpisode(fixture("episode_servant_x_service_7_vostfr.html"), vostfr)
        assertEquals(setOf("lulustream", "voe", "vidmoly"), liens.map { it.hoster }.toSet())
        assertTrue(liens.none { "dood" in it.url || "streamtape" in it.url || "sendvid" in it.url || "bysewihe" in it.url })
    }

    @Test
    fun `une page dont le titre contredit la langue demandee ne rend rien`() {
        val vostfr = AdkamiProvider.Companion.Entree(7, 1, 2, 1, "VOSTFR")
        assertTrue(AdkamiProvider.liensDEpisode(fixture("episode_deadman_wonderland_7_vf.html"), vostfr).isEmpty())
        val autreNumero = AdkamiProvider.Companion.Entree(8, 1, 1, 1, "VF")
        assertTrue(AdkamiProvider.liensDEpisode(fixture("episode_deadman_wonderland_7_vf.html"), autreNumero).isEmpty())
    }

    @Test
    fun `le titre de la page redit la saison quand il la porte`() {
        val page = fixture("episode_deadman_wonderland_7_vf.html")
            .replace("Episode 7 vf</h1>", "Episode 7 vf saison 2</h1>")
        val s2 = AdkamiProvider.Companion.Entree(7, 1, 1, 2, "VF")
        val s1 = AdkamiProvider.Companion.Entree(7, 1, 1, 1, "VF")
        assertTrue(AdkamiProvider.liensDEpisode(page, s2).isNotEmpty())
        assertTrue(AdkamiProvider.liensDEpisode(page, s1).isEmpty())
    }

    @Test
    fun `une oeuvre licenciee ne porte que des redirections, donc aucun lien`() {
        val jjk = AdkamiProvider.Companion.Entree(30, 1, 2, 2, "VOSTFR")
        assertTrue(AdkamiProvider.liensDEpisode(fixture("episode_jujutsu_kaisen_30_vostfr.html"), jjk).isEmpty())
        val film = AdkamiProvider.Companion.Entree(1, 3, 1, 1, "VF")
        assertTrue(AdkamiProvider.liensDEpisode(fixture("film_hotaru_no_haka_vf.html"), film).isEmpty())
    }

    // --- Bout en bout -----------------------------------------------------------

    @Test
    fun `un episode rend les liens VF et VOSTFR de la fiche confirmee`() = runTest {
        val journal = Collections.synchronizedList(mutableListOf<String>())
        val pages = mapOf(
            "$base/video?search=Deadman+Wonderland" to fixture("recherche_deadman_wonderland.html"),
            "$base/anime/27" to fixture("fiche_deadman_wonderland.html"),
            "$base/anime/27/7/1/1/1/" to fixture("episode_deadman_wonderland_7_vf.html"),
            "$base/anime/27/7/1/2/1/" to fixture("episode_deadman_wonderland_7_vostfr.html"),
        )
        val liens = AdkamiProvider(passerelle(pages, journal))
            .sourcesFor(episode("Deadman Wonderland", "2011-04-17", 1, 7))
        assertEquals(4, liens.count { it.language == "VF" })
        assertEquals(4, liens.count { it.language == "VOSTFR" })
        assertTrue("https://vidmoly.net/embed-le1jtdsqbgg0.html" in liens.filter { it.language == "VOSTFR" }.map { it.url })
        assertTrue(journal.all { it.startsWith(base) || "github" in it }, journal.toString())
    }

    @Test
    fun `le titre francais mene a la fiche romaji, pas a la serie derivee`() = runTest {
        val journal = Collections.synchronizedList(mutableListOf<String>())
        val pages = mapOf(
            "$base/video?search=L%27Attaque+des+Titans" to fixture("recherche_lattaque_des_titans.html"),
            "$base/anime/631" to fixture("fiche_shingeki_no_kyojin.html"),
            "$base/anime/1592" to fixture("fiche_shingeki_kyojin_chuugakkou.html"),
        )
        AdkamiProvider(passerelle(pages, journal)).sourcesFor(episode("L'Attaque des Titans", "2013", 1, 1))
        // La série dérivée (2015) est écartée par l'année avant toute requête.
        assertFalse("$base/anime/1592" in journal)
        assertTrue("$base/anime/631/1/1/1/1/" in journal)
        assertTrue("$base/anime/631/1/1/2/1/" in journal)
    }

    @Test
    fun `sans annee, ou pour une saison 0, aucune requete de fiche`() = runTest {
        val journal = Collections.synchronizedList(mutableListOf<String>())
        val pages = mapOf("$base/video?search=Deadman+Wonderland" to fixture("recherche_deadman_wonderland.html"))
        val provider = AdkamiProvider(passerelle(pages, journal))
        assertTrue(provider.sourcesFor(episode("Deadman Wonderland", null, 1, 7)).isEmpty())
        assertTrue(provider.sourcesFor(episode("Deadman Wonderland", "2011", 0, 1)).isEmpty())
        assertTrue(provider.sourcesFor(episode("Deadman Wonderland", "2020", 1, 7)).isEmpty())
        assertTrue(journal.none { "/anime/" in it }, journal.toString())
    }
}
