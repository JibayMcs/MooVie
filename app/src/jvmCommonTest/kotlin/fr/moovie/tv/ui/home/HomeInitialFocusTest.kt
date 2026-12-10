package fr.moovie.tv.ui.home

import fr.moovie.tv.data.tmdb.TmdbItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focus initial de l'accueil sur téléviseur : quelle rangée, et une seule fois.
 *
 * Verrouille deux choses : la cible est la première rangée **qui a une carte**
 * (un créneau vide en tête ne doit pas avaler la demande), et le focus n'est
 * jamais repris à quelqu'un qui a déjà bougé.
 */
class HomeInitialFocusTest {

    private fun catalogue(id: String, vide: Boolean = false) = HomeSlot.Catalog(
        HomeRow(
            id = id,
            title = id,
            items = if (vide) emptyList() else listOf(TmdbItem(id = 1, title = "x")),
        ),
    )

    @Test
    fun reprendreEnTeteEstLaCible() {
        val slots = listOf(HomeSlot.Resume, catalogue("tendances"))
        assertEquals(0, indexPremiereRangeeNonVide(slots, resumeVide = false, watchlistVide = true))
    }

    @Test
    fun creneauxVidesEnTeteSontSautes() {
        val slots = listOf(HomeSlot.Resume, HomeSlot.Watchlist, catalogue("vide", vide = true), catalogue("tendances"))
        assertEquals(3, indexPremiereRangeeNonVide(slots, resumeVide = true, watchlistVide = true))
    }

    @Test
    fun aucuneRangeeNonVide() {
        assertNull(indexPremiereRangeeNonVide(emptyList(), resumeVide = true, watchlistVide = true))
        assertNull(indexPremiereRangeeNonVide(listOf(HomeSlot.Resume), resumeVide = true, watchlistVide = false))
    }

    @Test
    fun demandeUneSeuleFois() {
        val focus = FocusInitialAccueil()
        assertTrue(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = false))
        focus.marquerPose()
        assertTrue(focus.termine)
        assertFalse(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = false))
    }

    @Test
    fun neVolePasLeFocusDejaPose() {
        val focus = FocusInitialAccueil()
        assertFalse(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = true, restaurationEnCours = false))
        assertTrue(focus.termine)
        // Même quand le focus repart ensuite de l'accueil : c'est fini.
        assertFalse(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = false))
    }

    @Test
    fun attendLaCibleEtLaFinDUneRestauration() {
        val focus = FocusInitialAccueil()
        assertFalse(focus.doitDemander(estTv = true, cibleDisponible = false, accueilALeFocus = false, restaurationEnCours = false))
        assertFalse(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = true))
        assertFalse(focus.termine)
        assertTrue(focus.doitDemander(estTv = true, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = false))
    }

    @Test
    fun rienHorsTeleviseurNiAuDoigt() {
        val focus = FocusInitialAccueil()
        assertFalse(focus.doitDemander(estTv = false, cibleDisponible = true, accueilALeFocus = false, restaurationEnCours = false))
    }
}
