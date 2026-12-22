package fr.moovie.tv.data.sources

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Les deux analyses réécrites sans `Regex.findAll` rendent ce que rendait le motif.
 *
 * Le motif créait un `Matcher` par occurrence, donc sur Android une copie native du
 * texte à chaque segment ou jeton : jusqu'à 764 Mo pour une seule playlist. Ce coût
 * ne se voit pas sur la JVM du poste ; l'**équivalence**, si, et c'est elle qu'une
 * réécriture à la main risque de casser.
 */
class RegexNativesTest {

    private val extinf = Regex("""#EXTINF:\s*([\d.]+)""")

    /** L'implémentation d'origine, gardée comme référence. */
    private fun reference(playlist: String): Double? {
        val total = extinf.findAll(playlist).mapNotNull { it.groupValues[1].toDoubleOrNull() }.sum()
        return if (extinf.containsMatchIn(playlist)) total else null
    }

    @Test
    fun `la duree d une playlist est celle du motif d origine`() {
        val cas = listOf(
            "",
            "#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1920x1080\nv.m3u8",
            "#EXTM3U\n#EXTINF:4.17,\na.ts\n#EXTINF:3,titre\nb.ts",
            "#EXTINF: \t 9.5,",
            "#EXTINF:\n7\n",
            "#EXTINF:,\n#EXTINF:2,",
            "#EXTINF:1.2.3,\n#EXTINF:2,",
            "#EXTINF:1.2.3,",
            "#EXTINF:.",
            "#EXTINF:-1,",
            // Tronquée par le plafond de lecture, à chaque endroit possible.
            "#EXTINF:4,\na.ts\n#EXTINF:",
            "#EXTINF:4,\na.ts\n#EXTINF:12",
            "#EXTINF:4,\na.ts\n#EXTI",
            "#EXTINF:#EXTINF:5",
        )
        cas.forEach { assertEquals(reference(it), sumExtInf(it), "playlist : $it") }
        assertNull(sumExtInf("#EXTM3U"))
    }

    @Test
    fun `la duree reste la meme sur des playlists tirees au hasard`() {
        val morceaux = listOf("#EXTINF:", "#EXT", " ", "\n", "4", ".", "10", ",", "a.ts", "\r\n", "\t")
        val hasard = Random(42)
        repeat(2_000) {
            val playlist = (0 until 30).joinToString("") { morceaux.random(hasard) }
            assertEquals(reference(playlist), sumExtInf(playlist), "playlist : $playlist")
        }
    }

    @Test
    fun `le script empaquete se deplie comme avec le motif d origine`() {
        val dict = List(80) { if (it % 7 == 0) "" else "mot$it" }
        val morceaux = listOf("0", "01", "1", "a", "Z", "1f", "9_", "zz", ".", "(", "\"", " ", ";", "$", "/", "-", "\n")
        val hasard = Random(7)
        repeat(500) {
            val payload = "x" + (0 until 40).joinToString("") { morceaux.random(hasard) }
            val page = "eval(function(p,a,c,k,e,d){}('$payload',36,80,'${dict.joinToString("|")}'.split('|'),0,{}))"
            val attendu = Regex("""\b\w+\b""").replace(payload) { m ->
                val jeton = m.value
                val index = jeton.takeIf { it.length == 1 || it[0] != '0' }
                    ?.takeIf { j -> j.all { it in '0'..'9' || it in 'a'..'z' } }
                    ?.toIntOrNull(36)
                index?.takeIf { it < 80 }?.let { dict.getOrNull(it) }?.ifEmpty { null } ?: jeton
            }
            assertEquals(attendu, PackedJs.unpackHtml(page), "script : $payload")
        }
    }
}
