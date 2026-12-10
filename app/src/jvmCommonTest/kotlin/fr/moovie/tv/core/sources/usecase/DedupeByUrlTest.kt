package fr.moovie.tv.core.sources.usecase

import fr.moovie.tv.core.sources.model.EmbedLink
import kotlin.test.Test
import kotlin.test.assertEquals

class DedupeByUrlTest {
    @Test
    fun `le premier catalogue garde le lien, meme URL a la casse de l hote et a la barre pres`() {
        val liste = listOf(
            EmbedLink("https://Voe.sx/e/abc", "voe", "VF", provider = "purstream"),
            EmbedLink("https://voe.sx/e/abc/", "voe", "VF", provider = "frembed"),
            EmbedLink("https://voe.sx/e/abc#x", "voe", "VF", provider = "fstream"),
            EmbedLink("https://voe.sx/e/ABC", "voe", "VF", provider = "autre"),
        )
        val out = liste.dedupeByUrl()
        assertEquals(listOf("purstream", "autre"), out.map { it.provider })
    }
}
