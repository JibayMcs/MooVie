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

    @Test
    fun `toutes les pages en 5xx - panne chez l hebergeur, pas un extracteur casse`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, pagesEnPanne = 3, testes = 3,
        )
        assertTrue(verdict.contains("EN PANNE CHEZ L'HEBERGEUR"), verdict)
    }

    @Test
    fun `une seule page en 5xx sur trois - l extracteur reste suspect`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, pagesEnPanne = 1, testes = 3,
        )
        assertTrue(verdict.contains("AUCUN RESOLU"), verdict)
    }

    @Test
    fun `toutes les pages supprimees, defis compris - lien mort chez l hebergeur, pas une panne`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, testes = 3, supprimes = 2, defis = 1,
        )
        assertTrue(verdict.contains("fichier supprimé"), verdict)
        assertTrue(!verdict.contains("AUCUN RESOLU"), verdict)
    }

    @Test
    fun `une page supprimee sur trois, les autres sans reponse - l extracteur reste suspect`() {
        val verdict = HosterHealthProbeTest.verdictHebergeur(
            resolus = 0, jouables = 0, injoignables = 0, testes = 3, supprimes = 1,
        )
        assertTrue(verdict.contains("AUCUN RESOLU"), verdict)
    }

    @Test
    fun `seuls les 5xx sont une panne serveur, 522 de Cloudflare compris`() {
        assertTrue(HosterHealthProbeTest.estPanneServeur(522))
        assertTrue(HosterHealthProbeTest.estPanneServeur(500))
        assertTrue(!HosterHealthProbeTest.estPanneServeur(403))
        assertTrue(!HosterHealthProbeTest.estPanneServeur(404))
        assertTrue(!HosterHealthProbeTest.estPanneServeur(200))
    }
}
