package fr.moovie.tv.data.sources

import fr.moovie.tv.data.download.HlsPlaylist
import kotlin.test.Test
import kotlin.test.assertEquals

class JetonPlaylistTest {

    private val dossier = "https://u14.vidzy.org/hls/abc123"
    private val master = "$dossier/master.m3u8?s=JeToN-_x&e=1798401927"

    @Test
    fun `la variante herite du jeton, puis le segment de la variante`() {
        val variante = avecJetonDuParent(master, "$dossier/v_hd/index.m3u8")
        assertEquals("$dossier/v_hd/index.m3u8?s=JeToN-_x&e=1798401927", variante)
        assertEquals(
            "$dossier/v_hd/seg00000.ts?s=JeToN-_x&e=1798401927",
            avecJetonDuParent(variante, "$dossier/v_hd/seg00000.ts"),
        )
        // Le lecteur Android ne connaît que le master : même résultat.
        assertEquals(
            "$dossier/v_hd/seg00000.ts?s=JeToN-_x&e=1798401927",
            avecJetonDuParent(master, "$dossier/v_hd/seg00000.ts"),
        )
    }

    @Test
    fun `une adresse deja signee n'est pas touchee`() {
        val signee = "$dossier/v_hd/index.m3u8?s=autre&e=2&gk=cle"
        assertEquals(signee, avecJetonDuParent(master, signee))
        assertEquals(master, avecJetonDuParent(master, master))
    }

    @Test
    fun `le jeton ne sort ni du dossier, ni de l'hote`() {
        listOf(
            "https://u14.vidzy.org/hls/autre/v_hd/index.m3u8",
            "https://u15.vidzy.org/hls/abc123/v_hd/index.m3u8",
            "https://exemple.com/hls/abc123/seg.ts",
            "http://u14.vidzy.org/hls/abc123/seg.ts",
            "$dossier/../autre/seg.ts",
        ).forEach { assertEquals(it, avecJetonDuParent(master, it)) }
    }

    @Test
    fun `un autre hebergeur garde le comportement standard`() {
        listOf(
            "https://cdn.exemple.com/hls/a/master.m3u8?s=1&e=2",
            "https://vidzy.org.exemple.com/hls/a/master.m3u8?s=1&e=2",
            "https://u14.vidzy.org/hls/a/master.m3u8?t=1",
            "https://u14.vidzy.org/hls/a/master.m3u8",
        ).forEach { parent ->
            val enfant = parent.substringBefore("master") + "seg.ts"
            assertEquals(enfant, avecJetonDuParent(parent, enfant))
        }
    }

    @Test
    fun `le telechargement signe la variante, les segments et la cle`() {
        val variante = HlsPlaylist.pickVariant(
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4640000\nv_hd/index.m3u8\n",
            master,
        )!!
        val locale = HlsPlaylist.localize(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n#EXTINF:5.0,\nseg0.ts\n",
            variante,
        )
        assertEquals(
            listOf("k.bin", "seg0.ts").map { "$dossier/v_hd/$it?s=JeToN-_x&e=1798401927" },
            locale.resources.map { it.url },
        )
    }
}
