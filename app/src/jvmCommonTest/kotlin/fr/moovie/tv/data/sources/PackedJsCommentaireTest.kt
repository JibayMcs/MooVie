package fr.moovie.tv.data.sources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Un m3u8 qui ne vit que dans un bloc commenté n'est pas une source.
 *
 * younetu laisse son ancien lecteur dans un bloc commenté (jeton 2020, hôte
 * disparu) : sans retrait des commentaires, [PackedJs.findM3u8] le rendait et
 * l'extracteur sortait une URL morte pour chaque lien.
 */
class PackedJsCommentaireTest {

    private val embed = "https://younetu.org/player/embed_player.php?vid=x"

    @Test
    fun `un lecteur seulement commente ne fournit aucune source`() {
        val page = """
            <script>
            /*
            olplayer.src({
                src: 'https://4fw4gd.cfglobalcdn.com/secip/1/x/1606597200/film.mp4.m3u8',
                type: 'application/x-mpegURL'
            });
            */
            </script>
        """.trimIndent()
        assertNull(PackedJs.findM3u8(page, embed))
    }

    @Test
    fun `une source hors commentaire reste trouvee meme si un bloc commente la precede`() {
        val page = """
            /* ancien lecteur : src: 'https://vieux.example/a.m3u8' */
            <script>var p = { src: 'https://cdn.example/live/master.m3u8?t=1' };</script>
        """.trimIndent()
        assertEquals("https://cdn.example/live/master.m3u8?t=1", PackedJs.findM3u8(page, embed))
    }

    @Test
    fun `le retrait des commentaires garde les URL https`() {
        val texte = "src: 'https://cdn.example/a.m3u8' // commentaire de ligne"
        assertEquals(texte, PackedJs.sansCommentairesBloc(texte))
    }

    @Test
    fun `un bloc ouvert dans du CSS n'efface pas le script reel qui suit`() {
        val page = """
            <style>/* titre { color: red }</style>
            <script>var p = { src: 'https://cdn.example/live/master.m3u8?t=1' }; /* fin */</script>
        """.trimIndent()
        assertEquals("https://cdn.example/live/master.m3u8?t=1", PackedJs.findM3u8(page, embed))
    }
}
