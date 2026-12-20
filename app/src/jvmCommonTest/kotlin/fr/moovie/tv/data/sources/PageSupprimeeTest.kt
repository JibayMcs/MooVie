package fr.moovie.tv.data.sources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fixtures HTML minimales, écrites à la main, plus une page réelle relevée le
 * 20/12/2026 (fichier supprimé, page sans `<title>`). Aucun titre de film ou de série.
 */
class PageSupprimeeTest {

    private fun page(titre: String, corps: String = "") =
        "<!DOCTYPE html><html><head><title>$titre</title></head><body>$corps</body></html>"

    @Test
    fun `une page video introuvable en 200 est supprimee`() {
        val corps = page("Video not found | DoodStream", "<h1>Video not found</h1>")
        assertTrue(PageSupprimee.estPageSupprimee(200, corps))
    }

    @Test
    fun `les formules usuelles d'hebergeur sont reconnues, en 200 comme en 404`() {
        val formules = listOf(
            "File not found",
            "File was deleted",
            "file is no longer available",
            "Fichier introuvable",
            "Vidéo supprimée",
        )
        for (titre in formules) {
            assertTrue(PageSupprimee.estPageSupprimee(200, page(titre)), "200 : $titre")
            assertTrue(PageSupprimee.estPageSupprimee(404, page(titre)), "404 : $titre")
        }
    }

    @Test
    fun `un h1 ou h2 court, hors titre, ne suffit pas`() {
        val corps = page("Hébergeur", "<h1>File was deleted</h1><h2>Vidéo supprimée</h2>")
        assertFalse(PageSupprimee.estPageSupprimee(200, corps))
    }

    @Test
    fun `un statut 403 ou 500 avec la meme page n'est pas une page de suppression`() {
        val corps = page("Video not found | DoodStream")
        assertFalse(PageSupprimee.estPageSupprimee(403, corps))
        assertFalse(PageSupprimee.estPageSupprimee(500, corps))
        assertFalse(PageSupprimee.estPageSupprimee(503, corps))
    }

    @Test
    fun `un article qui parle d'un fichier supprime ne compte pas`() {
        assertFalse(PageSupprimee.estPageSupprimee(200, page("Comment récupérer un fichier supprimé")))
        assertFalse(PageSupprimee.estPageSupprimee(200, page("Hébergeur : la vidéo n'a pas été trouvée")))
    }

    @Test
    fun `le motif dans le corps seul, hors titre, ne suffit pas`() {
        val corps = page("Accueil", "<p>File not found</p><p>Video was deleted</p>")
        assertFalse(PageSupprimee.estPageSupprimee(200, corps))
    }

    @Test
    fun `une page normale, un corps vide ou absent ne sont pas supprimes`() {
        assertFalse(PageSupprimee.estPageSupprimee(200, page("Lecteur vidéo")))
        assertFalse(PageSupprimee.estPageSupprimee(200, ""))
        assertFalse(PageSupprimee.estPageSupprimee(200, null))
    }

    @Test
    fun `un titre generique 404 sans nom de fichier n'est pas une suppression`() {
        // « Not Found » seul peut être une mauvaise URL : on ne conclut pas à une suppression.
        assertFalse(PageSupprimee.estPageSupprimee(404, page("Not Found")))
    }

    // --- Pages sans <title> (cas relevé le 20/12/2026) ---

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private val messageSuppression = "File is no longer available as it expired or has been deleted."

    @Test
    fun `la page reelle sans titre d'un fichier supprime est classee supprimee`() {
        val corps = fixture("lulustream/supprime_sans_titre.html")
        assertTrue(PageSupprimee.estPageSupprimee(200, corps))
        assertTrue(PageSupprimee.estPageSupprimee(404, corps))
        assertFalse(PageSupprimee.estPageSupprimee(403, corps))
    }

    @Test
    fun `une page minuscule au titre vide et au message de suppression est supprimee`() {
        assertTrue(PageSupprimee.estPageSupprimee(200, page("  ", "<div>$messageSuppression</div>")))
        assertTrue(PageSupprimee.estPageSupprimee(200, "<html><body><p>Video not found</p></body></html>"))
        // Une phrase entière suffit, même accompagnée d'une autre phrase courte.
        assertTrue(PageSupprimee.estPageSupprimee(200, "<html><body><p>Oops. File was deleted.</p></body></html>"))
    }

    @Test
    fun `une page de lecteur sans titre avec not found dans un script n'est pas supprimee`() {
        val corps = "<html><body><div id=\"player\"></div>" +
            "<script>if (!src) { show('File not found'); }</script></body></html>"
        assertFalse(PageSupprimee.estPageSupprimee(200, corps))
        val scriptSeul = "<html><body><script>var e = \"File not found\";</script></body></html>"
        assertFalse(PageSupprimee.estPageSupprimee(200, scriptSeul))
    }

    @Test
    fun `une page riche sans titre qui contient le motif n'est pas supprimee`() {
        val longTexte = "<p>" + "Ce lecteur charge la vidéo demandée depuis le serveur le plus proche. ".repeat(4) +
            "File not found</p>"
        assertFalse(PageSupprimee.estPageSupprimee(200, "<html><body>$longTexte</body></html>"))
        // Une page lourde, même au texte visible court, n'est pas une page d'erreur.
        val lourde = "<html><body><div>$messageSuppression</div>" +
            "<script>" + "var x = 1;".repeat(300) + "</script></body></html>"
        assertFalse(PageSupprimee.estPageSupprimee(200, lourde))
    }

    @Test
    fun `sans titre, le motif au milieu d'une phrase ne compte pas`() {
        assertFalse(PageSupprimee.estPageSupprimee(200, "<html><body><p>Comment récupérer un fichier supprimé</p></body></html>"))
        assertFalse(PageSupprimee.estPageSupprimee(200, "<html><body><p>Error: file not found on mirror 2</p></body></html>"))
        assertFalse(PageSupprimee.estPageSupprimee(200, "<html><body><p>File not found? Try again later</p></body></html>"))
    }

    @Test
    fun `avec un titre non vide, le message de suppression dans le corps ne compte pas`() {
        // Comportement verrouillé : un <title> non vide est seul juge, le corps n'est pas lu.
        val corps = page("Lecteur", "<div>$messageSuppression</div>")
        assertFalse(PageSupprimee.estPageSupprimee(200, corps))
        assertFalse(PageSupprimee.estPageSupprimee(404, corps))
    }

    @Test
    fun `les entites HTML du texte visible sont decodees`() {
        val sansTitre = listOf(
            "<p>Vid&eacute;o supprim&eacute;e</p>",
            "<p>Fichier&nbsp;introuvable</p>",
            "<p>Vid&#233;o supprim&#xE9;e</p>",
            "<p>File&#39;s deleted? File was deleted</p>",
        )
        for (corps in sansTitre) {
            assertTrue(PageSupprimee.estPageSupprimee(200, "<html><body>$corps</body></html>"), corps)
        }
        assertTrue(PageSupprimee.estPageSupprimee(200, page("Vid&eacute;o supprim&eacute;e")))
    }

    @Test
    fun `une entite inconnue reste telle quelle`() {
        assertFalse(PageSupprimee.estPageSupprimee(200, "<html><body><p>Bienvenue &zzzz; ici</p></body></html>"))
    }
}
