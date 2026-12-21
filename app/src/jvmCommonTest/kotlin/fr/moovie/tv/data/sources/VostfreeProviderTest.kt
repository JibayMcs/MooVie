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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * vostfree, format relevé le 21/12/2026 - **sans réseau**.
 *
 * Toutes les fixtures sont de vraies captures du site (21/12/2026, sans cookie,
 * UA navigateur) : pages de recherche, fiches d'épisodes VF et VOSTFR, fiche de
 * film. La passerelle factice sert ces pages par URL et garde la trace des
 * requêtes.
 */
class VostfreeProviderTest {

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
        val f = File("src/jvmCommonTest/resources/vostfree/$name")
        check(f.exists()) { "fixture $name absente (${f.absolutePath})" }
        return f.readText()
    }

    private val base = VostfreeProvider.BASE

    // --- Recherche ------------------------------------------------------------

    @Test
    fun `la recherche lit langue, annee, saison et nature de chaque resultat`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_one_piece.html"))
        assertEquals(5, r.size)
        val vostfr = r.single { it.chemin == "/265-anime-one-piece-1014-vostfr-telecharger-streaming.html" }
        assertEquals("VOSTFR", vostfr.langue)
        assertEquals(2000, vostfr.annee)
        assertEquals(1, vostfr.saison)
        assertEquals(false, vostfr.film)
        val vf = r.single { it.chemin == "/94-one-piece-vf-ddl-streaming-1fichier-uptobox.html" }
        assertEquals("VF", vf.langue)
        val film = r.single { it.chemin.startsWith("/851-") }
        assertTrue(film.film)
        assertNull(film.saison)
        assertEquals("VF", film.langue)
        assertEquals(2019, film.annee)
    }

    @Test
    fun `la langue exige que le bloc quality et le suffixe du titre concordent`() {
        assertEquals("VF", VostfreeProvider.langueDe("VF", "One Piece FRENCH"))
        assertEquals("VF", VostfreeProvider.langueDe("VF", "One Punch Man 2 French"))
        assertEquals("VOSTFR", VostfreeProvider.langueDe("VOSTFR", "One Piece VOSTFR"))
        // Désaccord ou déclaration absente : rien d'étiqueté.
        assertNull(VostfreeProvider.langueDe("VF", "One Piece VOSTFR"))
        assertNull(VostfreeProvider.langueDe("VOSTFR", "One Piece FRENCH"))
        assertNull(VostfreeProvider.langueDe("", "One Piece"))
        assertNull(VostfreeProvider.langueDe("MULTI", "One Piece MULTI"))
    }

    @Test
    fun `sans suffixe dans le titre, le slug sert de seconde declaration`() {
        // Cas réel de `recherche_saison_page1.html` : un titre sans suffixe de langue.
        assertEquals(
            "VOSTFR",
            VostfreeProvider.langueDe("VOSTFR", "Titre Season 2", "/1398-titre-story2-vostfr-ddl-streaming-1fichier-uptobox.html"),
        )
        assertEquals("VF", VostfreeProvider.langueDe("VF", "Titre", "/94-titre-vf-ddl-streaming.html"))
        // Slug muet, contraire ou ambigu : rien.
        assertNull(VostfreeProvider.langueDe("VOSTFR", "Titre", "/1365-titre-ddl-streaming.html"))
        assertNull(VostfreeProvider.langueDe("VF", "Titre", "/1-titre-vostfr-ddl.html"))
        assertNull(VostfreeProvider.langueDe("VF", "Titre", "/1-titre-vf-vostfr-ddl.html"))
        // Un suffixe contraire n'est jamais rattrapé par le slug.
        assertNull(VostfreeProvider.langueDe("VF", "Titre VOSTFR", "/1-titre-vf-ddl.html"))
    }

    @Test
    fun `une fiche VF de serie peut dater du doublage, pas d'un remake`() {
        // Série de 1999, fiche VF datée de 2005 (mesuré).
        assertTrue(VostfreeProvider.anneeCompatible(2005, 1999, saison = 1, vf = true))
        assertTrue(!VostfreeProvider.anneeCompatible(2005, 1999, saison = 1, vf = false))
        // Remake homonyme douze ans plus tard : écarté même en VF.
        assertTrue(!VostfreeProvider.anneeCompatible(2011, 1999, saison = 1, vf = true))
        assertTrue(!VostfreeProvider.anneeCompatible(1999, 2011, saison = 1, vf = true))
        // Remake homonyme en saison haute : la fenêtre ne s'élargit plus sans fin.
        assertTrue(!VostfreeProvider.anneeCompatible(2016, 1999, saison = 5, vf = true))
        assertTrue(!VostfreeProvider.anneeCompatible(2021, 2008, saison = 6))
        // Une saison 4 diffusée huit ans après la première.
        assertTrue(VostfreeProvider.anneeCompatible(2021, 2013, saison = 4))
        // Un film : à un an près, VF ou non.
        assertTrue(!VostfreeProvider.anneeCompatible(2021, 2019, saison = null, vf = true))
    }

    @Test
    fun `toutes les langues des fixtures de recherche sont sures`() {
        val tous = listOf(
            "recherche_one_piece.html", "recherche_jujutsu_kaisen.html", "recherche_kimetsu.html",
            "recherche_shingeki.html", "recherche_one_piece_film.html", "recherche_saison_page1.html",
        ).flatMap { VostfreeProvider.parseSearch(fixture(it)) }
        assertTrue(tous.size > 30, "trop peu de résultats lus : ${tous.size}")
        assertTrue(tous.all { it.langue == "VF" || it.langue == "VOSTFR" }, tous.filter { it.langue == null }.toString())
        assertTrue(tous.all { it.annee != null })
    }

    @Test
    fun `le total annonce commande la lecture d'une deuxieme page`() {
        assertEquals(60, VostfreeProvider.totalAnnonce(fixture("recherche_saison_page1.html")))
        assertEquals(5, VostfreeProvider.totalAnnonce(fixture("recherche_one_piece.html")))
    }

    @Test
    fun `le nom de base retire langue et marque de saison`() {
        assertEquals("Kimetsu no Yaiba", VostfreeProvider.nomDeBase("Kimetsu no Yaiba 3 FRENCH", 3))
        assertEquals("L'attaque des Titans", VostfreeProvider.nomDeBase("L'attaque des Titans Saison 2 FRENCH", 2))
        assertEquals(
            "Kage no Jitsuryokusha ni Naritakute!",
            VostfreeProvider.nomDeBase("Kage no Jitsuryokusha ni Naritakute! 2nd season VOSTFR", 2),
        )
        // Un nombre qui fait partie du titre ne tombe pas.
        assertEquals("Mob Psycho 100", VostfreeProvider.nomDeBase("Mob Psycho 100 VOSTFR", 1))
        assertEquals("Mob Psycho 100", VostfreeProvider.nomDeBase("Mob Psycho 100 VOSTFR", 2))
    }

    // --- Choix de la fiche ----------------------------------------------------

    private fun episode(titre: String, annee: String?, saison: Int, ep: Int) =
        MediaRef.Episode(tmdbId = 1, title = titre, year = annee, season = saison, episode = ep)

    @Test
    fun `une fiche par langue pour la bonne saison`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_kimetsu.html"))
        val s3 = VostfreeProvider.choisirFiches(r, episode("Kimetsu no Yaiba", "2019", 3, 2))
        assertEquals(setOf("VF", "VOSTFR"), s3.keys)
        assertTrue(s3.getValue("VF").chemin.startsWith("/1377-"))
        assertTrue(s3.getValue("VOSTFR").chemin.startsWith("/1365-"))
        val s1 = VostfreeProvider.choisirFiches(r, episode("Kimetsu no Yaiba", "2019", 1, 2))
        assertTrue(s1.getValue("VF").chemin.startsWith("/979-"))
        assertTrue(s1.getValue("VOSTFR").chemin.startsWith("/616-"))
    }

    @Test
    fun `un titre voisin ou un autre nom ne passe pas`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_kimetsu.html"))
        // La saison 2 du site porte un nom d'arc : pas d'égalité, pas de lien.
        assertTrue(VostfreeProvider.choisirFiches(r, episode("Kimetsu no Yaiba", "2019", 2, 1)).isEmpty())
        // Le titre français TMDB ne figure pas sur ces fiches en romaji.
        assertTrue(VostfreeProvider.choisirFiches(r, episode("Demon Slayer", "2019", 1, 1)).isEmpty())
    }

    @Test
    fun `le titre francais trouve les fiches qui le portent, saison comprise`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_shingeki.html"))
        val s2 = VostfreeProvider.choisirFiches(r, episode("L'Attaque des Titans", "2013", 2, 1))
        assertEquals(setOf("VF"), s2.keys)
        assertTrue(s2.getValue("VF").chemin.startsWith("/300-"))
        val s1 = VostfreeProvider.choisirFiches(r, episode("L'Attaque des Titans", "2013", 1, 1))
        assertTrue(s1.getValue("VF").chemin.startsWith("/150-"))
    }

    @Test
    fun `l'annee confirme le titre, et son absence ne confirme rien`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_one_piece.html"))
        val choix = VostfreeProvider.choisirFiches(r, episode("One Piece", "1999", 1, 5))
        assertEquals(setOf("VF", "VOSTFR"), choix.keys)
        // La fiche VF est datée de 2005 (doublage) ; la VOSTFR de 2000.
        assertTrue(choix.getValue("VF").chemin.startsWith("/94-"))
        // Un homonyme de 2015 : les fiches de 2000 ne lui appartiennent pas.
        assertTrue(VostfreeProvider.choisirFiches(r, episode("One Piece", "2015", 1, 5)).isEmpty())
        assertTrue(VostfreeProvider.choisirFiches(r, episode("One Piece", null, 1, 5)).isEmpty())
        // Une saison 2 TMDB : le site n'a qu'une fiche « Saison 01 » en absolu.
        assertTrue(VostfreeProvider.choisirFiches(r, episode("One Piece", "1999", 2, 1)).isEmpty())
    }

    @Test
    fun `un film se choisit par titre et annee, jamais une fiche de serie`() {
        val r = VostfreeProvider.parseSearch(fixture("recherche_one_piece_film.html"))
        val f = VostfreeProvider.choisirFiches(r, MediaRef.Movie(1, "One Piece : Stampede", "2019"))
        assertEquals(setOf("VF", "VOSTFR"), f.keys)
        assertTrue(f.getValue("VF").chemin.startsWith("/851-"))
        assertTrue(f.getValue("VOSTFR").chemin.startsWith("/794-"))
        assertTrue(VostfreeProvider.choisirFiches(r, MediaRef.Movie(1, "One Piece : Stampede", "2012")).isEmpty())
        val series = VostfreeProvider.parseSearch(fixture("recherche_one_piece.html"))
        assertTrue(VostfreeProvider.choisirFiches(series, MediaRef.Movie(1, "One Piece", "1999")).isEmpty())
    }

    @Test
    fun `deux fiches pour la meme langue et la meme saison abandonnent la langue`() {
        val a = VostfreeProvider.Companion.Resultat("/1-a.html", "Titre VOSTFR", "VOSTFR", 2020, 1, false)
        val b = a.copy(chemin = "/2-b.html")
        val vf = a.copy(chemin = "/3-c.html", titre = "Titre FRENCH", langue = "VF")
        val choix = VostfreeProvider.choisirFiches(listOf(a, b, vf), episode("Titre", "2020", 1, 1))
        assertEquals(setOf("VF"), choix.keys)
    }

    // --- Épisode et lecteurs --------------------------------------------------

    @Test
    fun `l'episode demande rend ses lecteurs lisibles, etiquetes dans la langue de la fiche`() {
        val liens = VostfreeProvider.liensDeFiche(fixture("fiche_jujutsu_kaisen_vf.html"), 3, "VF")
        assertEquals(
            listOf(
                "https://video.sibnet.ru/shell.php?videoid=4164293",
                "https://uqload.io/embed-leel6e5bwnwb.html",
            ),
            liens.map { it.url },
        )
        assertEquals(listOf("sibnet", "uqload"), liens.map { it.hoster })
        assertTrue(liens.all { it.language == "VF" })
    }

    @Test
    fun `le numero se lit dans le libelle, pas dans l'identifiant du bloc`() {
        val page = fixture("fiche_one_piece_vostfr.html")
        // `buttons_1` existe mais porte l'épisode 747 : l'épisode 1 n'est pas sur la fiche.
        assertTrue(VostfreeProvider.liensDeFiche(page, 1, "VOSTFR").isEmpty())
        val e1092 = VostfreeProvider.liensDeFiche(page, 1092, "VOSTFR")
        assertEquals(
            listOf(
                "https://video.sibnet.ru/shell.php?videoid=5431266",
                "https://uqload.io/embed-b4hwll06yuq1.html",
                "https://voe.sx/e/wxunaobd2byf",
            ),
            e1092.map { it.url },
        )
        val e747 = VostfreeProvider.liensDeFiche(page, 747, "VOSTFR")
        assertEquals(listOf("https://video.sibnet.ru/shell.php?videoid=3343198"), e747.map { it.url }.take(1))
    }

    @Test
    fun `les hebergeurs morts ou sans extracteur ne sortent jamais`() {
        val page = fixture("fiche_one_piece_vostfr.html")
        val tous = (747..1092).flatMap { VostfreeProvider.liensDeFiche(page, it, "VOSTFR") }
        assertTrue(tous.isNotEmpty())
        val hotes = tous.map { it.hoster }.toSet()
        assertTrue(hotes.all { it in setOf("sibnet", "uqload", "voe") }, hotes.toString())
        assertTrue(tous.none { "dood" in it.url })
        assertTrue(VostfreeProvider.hebergeurLu("https://dood.so/e/abc") == null)
        assertTrue(VostfreeProvider.hebergeurLu("https://dood.li/e/abc") == null)
        assertTrue(tous.none { "vudeo" in it.url || "opvid" in it.url || "getvid" in it.url })
    }

    @Test
    fun `un film prend l'option Film et ses seuls lecteurs lisibles`() {
        val liens = VostfreeProvider.liensDeFiche(fixture("film_one_piece_stampede_vf.html"), null, "VF")
        assertEquals(
            listOf(
                "https://video.sibnet.ru/shell.php?videoid=3992094",
                "https://uqload.io/embed-t1qu80rcrpn5.html",
            ),
            liens.map { it.url },
        )
        // Une fiche de film n'a pas d'épisode numéroté.
        assertTrue(VostfreeProvider.liensDeFiche(fixture("film_one_piece_stampede_vf.html"), 1, "VF").isEmpty())
    }

    @Test
    fun `l'url d'embed reconstruit seulement des identifiants de forme attendue`() {
        assertNull(VostfreeProvider.embedUrl("sibnet", "12ab"))
        assertNull(VostfreeProvider.embedUrl("uqload", "../x"))
        assertNull(VostfreeProvider.embedUrl("vip", "http://voe.sx/e/abc"))
        assertNull(VostfreeProvider.embedUrl("mytv", "https://voe.sx/e/abc"))
        assertEquals("https://voe.sx/e/abc", VostfreeProvider.embedUrl("vip", "https://voe.sx/e/abc"))
    }

    // --- De bout en bout -------------------------------------------------------

    private fun passerelle(pages: Map<String, String>, journal: MutableList<String>) = HttpGateway { req ->
        journal += req.url
        pages[req.url]?.let { HttpResponse(200, req.url, body = it) }
    }

    @Test
    fun `un episode rend les liens VF et VOSTFR de ses deux fiches`() = runTest {
        val journal = Collections.synchronizedList(mutableListOf<String>())
        val pages = mapOf(
            "$base/index.php?do=search&subaction=search&story=Jujutsu+Kaisen" to fixture("recherche_jujutsu_kaisen.html"),
            "$base/916-jujutsu-kaisen-vf-ddl-streaming.html" to fixture("fiche_jujutsu_kaisen_vf.html"),
            "$base/878-jujutsu-kaisen-vostfr-ddl-streaming.html" to fixture("fiche_jujutsu_kaisen_vostfr.html"),
        )
        val liens = VostfreeProvider(passerelle(pages, journal))
            .sourcesFor(episode("Jujutsu Kaisen", "2020", 1, 2))

        val vf = liens.filter { it.language == "VF" }.map { it.url }
        val vostfr = liens.filter { it.language == "VOSTFR" }.map { it.url }
        assertEquals(
            listOf("https://video.sibnet.ru/shell.php?videoid=4157376", "https://uqload.io/embed-rby0vs5hhpuv.html"),
            vf,
        )
        assertEquals(
            listOf("https://uqload.io/embed-r4d0pgrjb7lp.html", "https://video.sibnet.ru/shell.php?videoid=4106549"),
            vostfr,
        )
        // Une seule page de recherche (moins de douze réponses), puis les deux fiches.
        assertTrue(journal.none { "search_start" in it })
    }

    @Test
    fun `un titre absent du catalogue ne rend rien`() = runTest {
        val pages = mapOf(
            "$base/index.php?do=search&subaction=search&story=Jujutsu+Kaisen" to fixture("recherche_jujutsu_kaisen.html"),
        )
        val p = VostfreeProvider(passerelle(pages, mutableListOf()))
        assertTrue(p.sourcesFor(episode("Jujutsu Kaisen", "2020", 3, 1)).isEmpty())
        assertTrue(p.sourcesFor(episode("Jujutsu Kaisen", "2020", 0, 1)).isEmpty())
        assertTrue(p.sourcesFor(episode("Inconnu", "2020", 1, 1)).isEmpty())
    }
}
