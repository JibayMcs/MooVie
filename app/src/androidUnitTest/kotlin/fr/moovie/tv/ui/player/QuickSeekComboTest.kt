package fr.moovie.tv.ui.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Le combo « 3× Droite puis OK » : ce qui l'arme, ce qui le désarme.
 *
 * Un faux positif coûte cher - OK qu'on croyait une pause fait quitter
 * l'épisode - donc chaque manière de rompre la série a son test.
 */
class QuickSeekComboTest {

    private var t = 0L
    private val combo = QuickSeekCombo(now = { t })

    private fun right(repeat: Boolean = false) = combo.onSeek(forward = true, repeat = repeat)
    private fun left() = combo.onSeek(forward = false)

    @Test
    fun `trois Droite puis OK dans la fenêtre passent à l'épisode suivant`() {
        right(); t += 300
        right(); t += 300
        right(); t += 1_500
        assertTrue(combo.onConfirm())
    }

    @Test
    fun `plus de trois Droite arment aussi`() {
        repeat(5) { right(); t += 200 }
        assertTrue(combo.onConfirm())
    }

    @Test
    fun `deux Droite seulement ne font qu'une pause`() {
        right(); t += 300
        right(); t += 300
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `OK trop tard après le dernier Droite est une pause`() {
        right(); right(); right()
        t += QUICK_SEEK_WINDOW_MS + 1
        assertFalse(combo.isActive)
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `OK pile en bord de fenêtre arme encore`() {
        right(); right(); right()
        t += QUICK_SEEK_WINDOW_MS
        assertTrue(combo.onConfirm())
    }

    @Test
    fun `un Gauche au milieu rompt la série`() {
        right(); right(); left(); right()
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `la série repart après un Gauche`() {
        right(); left(); right(); right(); right()
        assertTrue(combo.onConfirm())
    }

    @Test
    fun `une autre touche rompt la série`() {
        right(); right(); combo.reset(); right()
        assertFalse(combo.onConfirm())
        assertFalse(combo.isActive)
    }

    @Test
    fun `une pause trop longue entre deux Droite remet le compte à zéro`() {
        right(); right()
        t += QUICK_SEEK_WINDOW_MS + 1
        right()
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `les répétitions d'un appui maintenu ne comptent pas`() {
        right()
        repeat(20) { t += 50; right(repeat = true) }
        assertTrue(combo.isActive)
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `les répétitions prolongent la fenêtre`() {
        right(); right(); right()
        repeat(10) { t += 500; right(repeat = true) }
        // 5 s depuis le dernier appui franc, mais 0 depuis la dernière
        // répétition : le mode est toujours vivant.
        assertTrue(combo.onConfirm())
    }

    @Test
    fun `OK clôt le mode, le suivant est une pause`() {
        right(); right(); right()
        assertTrue(combo.onConfirm())
        assertFalse(combo.isActive)
        assertFalse(combo.onConfirm())
    }

    @Test
    fun `sans appui, ni mode ni combo`() {
        assertFalse(combo.isActive)
        assertFalse(combo.isArmed)
        assertFalse(combo.onConfirm())
    }
}
