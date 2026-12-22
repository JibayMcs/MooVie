package fr.moovie.tv.ui.details

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/**
 * Une mesure ne recompose que sa ligne.
 *
 * Sur le runtime de Compose seul, sans interface : ce qui est vérifié est
 * l'abonnement de [rememberMesure], celui que chaque ligne du panneau utilise.
 */
class DetailsRecompositionTest {

    private object SansNoeud : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private val urls = List(28) { "u$it" }
    private var panneau = 0
    private val lignes = IntArray(28)

    @Composable
    private fun Ligne(i: Int, statuts: State<Map<String, LinkStatus>>, derive: Boolean) {
        val lu = if (derive) {
            val propre by rememberMesure(statuts, urls[i])
            propre
        } else {
            statuts.value[urls[i]]
        }
        // La valeur sert dans l'effet pour que la lecture ne soit pas éliminée.
        SideEffect { if (lu != LinkStatus.UNKNOWN) lignes[i]++ }
    }

    @Composable
    private fun Panneau(statuts: State<Map<String, LinkStatus>>, derive: Boolean) {
        SideEffect { panneau++ }
        urls.indices.forEach { Ligne(it, statuts, derive) }
    }

    /** Compose le panneau, mesure les liens un par un, rend les recompositions de lignes. */
    private fun recompositions(derive: Boolean): Int {
        runTest {
            val horloge = BroadcastFrameClock()
            val recomposer = Recomposer(coroutineContext + horloge)
            val boucle = launch(horloge) { recomposer.runRecomposeAndApplyChanges() }
            val statuts = mutableStateOf<Map<String, LinkStatus>>(emptyMap())
            val composition = Composition(SansNoeud, recomposer)
            composition.setContent { Panneau(statuts, derive) }
            // Une image à vide, puis on compte : la publication de l'état initial
            // recompose une fois tout le monde, sans rapport avec les mesures.
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            horloge.sendFrame(-1L)
            testScheduler.runCurrent()
            panneau = 0
            lignes.fill(0)

            urls.forEachIndexed { image, url ->
                statuts.value = statuts.value + (url to LinkStatus.OK)
                Snapshot.sendApplyNotifications()
                testScheduler.runCurrent()
                horloge.sendFrame(image.toLong())
                testScheduler.runCurrent()
            }
            composition.dispose()
            recomposer.cancel()
            boucle.join()
        }
        assertEquals(0, panneau, "le panneau lui-même ne doit jamais se recomposer")
        return lignes.sum()
    }

    @Test
    fun `vingt-huit mesures recomposent vingt-huit lignes`() {
        assertEquals(28, recompositions(derive = true))
        assertEquals(List(28) { 1 }, lignes.toList(), "chaque ligne : sa mesure, et rien d'autre")
    }

    /** Le défaut d'origine, pour que le test ci-dessus prouve quelque chose. */
    @Test
    fun `lire la carte directement recompose toutes les lignes a chaque mesure`() {
        assertEquals(28 * 28, recompositions(derive = false))
    }
}
