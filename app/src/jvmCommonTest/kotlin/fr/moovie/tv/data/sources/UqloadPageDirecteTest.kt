package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Un embed réservé à certains sites répond 200 sans vidéo : la page directe doit
 * alors être lue. Un fichier supprimé, lui, arrête tout de suite la recherche.
 */
class UqloadPageDirecteTest {

    private val demandees = mutableListOf<String>()

    private fun extracteur(embed: String, directe: String) = UqloadExtractor(
        HttpGateway { r ->
            demandees += r.url
            HttpResponse(status = 200, url = r.url, body = if ("/embed-" in r.url) embed else directe)
        },
    )

    private val lien = EmbedLink(url = "https://uqload.cx/embed-abc123.html", hoster = "uqload", language = "VF")
    private val lecteur = """sources: ["https://strm8.uqload.vc/hls/abc/master.m3u8"]"""

    @Test
    fun `un embed restreint fait lire la page directe`() = runTest {
        val flux = extracteur("Video embed restricted for this domain", lecteur).extract(lien)

        assertEquals("https://strm8.uqload.vc/hls/abc/master.m3u8", flux?.url)
        assertEquals("https://uqload.cx/abc123.html", demandees.last())
    }

    @Test
    fun `un embed qui porte la video ne coute qu une requete`() = runTest {
        extracteur(lecteur, "").extract(lien)

        assertEquals(1, demandees.size)
    }

    @Test
    fun `un fichier supprime ne fait pas lire la page directe`() = runTest {
        assertNull(extracteur("File was deleted", lecteur).extract(lien))
        assertEquals(1, demandees.size)
    }
}
