package fr.moovie.tv.data.sources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Le libellé de la sonde hébergeurs : « refusé » seulement si l'hébergeur a répondu. */
class HosterVerdictTest {

    @Test
    fun `un lien resolu sans aucune reponse est dit injoignable, pas refuse`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(resolus = 3, jouables = 0, injoignables = 3)

        assertTrue("injoignable" in verdict, verdict)
        assertFalse("refusé" in verdict, verdict)
    }

    @Test
    fun `des reponses negatives restent un refus`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(resolus = 3, jouables = 0, injoignables = 0)

        assertTrue("refusé" in verdict, verdict)
    }

    @Test
    fun `un refus mele aux sans reponse le signale`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(resolus = 3, jouables = 0, injoignables = 1)

        assertTrue("refusé" in verdict && "1 sans réponse" in verdict, verdict)
    }

    @Test
    fun `aucun lien resolu reste le verdict d'extracteur manquant`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(resolus = 0, jouables = 0, injoignables = 0)

        assertTrue("AUCUN RESOLU" in verdict, verdict)
    }

    @Test
    fun `un flux jouable donne le vert`() {
        assertEquals("✅", HosterHealthProbeTest.verdictHebergeur(resolus = 3, jouables = 1, injoignables = 2))
    }
}
