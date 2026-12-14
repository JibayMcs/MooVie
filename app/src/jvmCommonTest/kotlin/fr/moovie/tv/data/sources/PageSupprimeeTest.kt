package fr.moovie.tv.data.sources

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fixtures HTML minimales, écrites à la main. Aucun titre de film ou de série. */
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
}
