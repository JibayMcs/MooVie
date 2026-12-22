package fr.moovie.tv.ui.details

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class DetailsMesuresLiensTest {

    /**
     * `flow.value = flow.value + x` lit puis écrit : deux sondes qui aboutissent
     * ensemble en perdaient une. Assez de liens et de fils pour que l'ancienne
     * forme échoue à coup sûr.
     */
    @Test
    fun `des mesures concurrentes ne se perdent pas`() = runBlocking {
        val mesures = MesuresLiens()
        val liens = 2_000

        (0 until liens).map { i ->
            launch(Dispatchers.Default) {
                mesures.enCours("u$i")
                mesures.publie("u$i", if (i % 4 == 0) emptyList() else listOf(1080, 720), jouable = i % 4 != 0)
            }
        }.forEach { it.join() }

        assertEquals(liens, mesures.statuts.value.size)
        assertEquals(liens / 4, mesures.statuts.value.values.count { it == LinkStatus.DEAD })
        assertEquals(liens * 3 / 4, mesures.statuts.value.values.count { it == LinkStatus.OK })
        assertEquals(liens * 3 / 4, mesures.hauteurs.value.size)
        assertEquals(liens * 3 / 4, mesures.libelles.value.size)
        assertEquals(liens * 3 / 4, mesures.variantes.value.size)
    }

    @Test
    fun `une mesure publie le verdict, la hauteur et le libelle`() {
        val mesures = MesuresLiens()

        mesures.enCours("a")
        assertEquals(LinkStatus.CHECKING, mesures.statuts.value["a"])

        mesures.publie("a", listOf(1080, 720), jouable = true)
        assertEquals(LinkStatus.OK, mesures.statuts.value["a"])
        assertEquals(1080, mesures.hauteurs.value["a"])
        assertEquals("1080p", mesures.libelles.value["a"])
        assertEquals(listOf(1080, 720), mesures.variantes.value["a"])
    }

    @Test
    fun `un lien mort ou sans definition n invente pas de hauteur`() {
        val mesures = MesuresLiens()

        mesures.publie("mort", emptyList(), jouable = false)
        mesures.publie("muet", emptyList(), jouable = true)

        assertEquals(LinkStatus.DEAD, mesures.statuts.value["mort"])
        assertEquals(LinkStatus.OK, mesures.statuts.value["muet"])
        assertNull(mesures.hauteurs.value["mort"])
        assertNull(mesures.hauteurs.value["muet"])
    }
}
