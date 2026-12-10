package fr.moovie.tv.ui.player

import kotlin.test.Test
import kotlin.test.assertEquals

/** Aiguillage des flèches du lecteur : saut, réveil, focus ou navigation. */
class PlayerArrowRoutingTest {

    @Test
    fun `barre masquee pendant la lecture, droite et gauche sautent`() {
        assertEquals(
            PlayerArrowAction.QUICK_SEEK,
            playerArrowAction(horizontal = true, controlsVisible = false, anyFocused = true, touchUi = false),
        )
        assertEquals(
            PlayerArrowAction.QUICK_SEEK,
            playerArrowAction(horizontal = true, controlsVisible = false, anyFocused = false, touchUi = false),
        )
    }

    @Test
    fun `barre masquee, haut et bas ne font que reveiller`() {
        assertEquals(
            PlayerArrowAction.WAKE,
            playerArrowAction(horizontal = false, controlsVisible = false, anyFocused = true, touchUi = false),
        )
    }

    @Test
    fun `en pause barre affichee et focalisee, droite navigue sans sauter`() {
        assertEquals(
            PlayerArrowAction.NAVIGATE,
            playerArrowAction(horizontal = true, controlsVisible = true, anyFocused = true, touchUi = false),
        )
        assertEquals(
            PlayerArrowAction.NAVIGATE,
            playerArrowAction(horizontal = false, controlsVisible = true, anyFocused = true, touchUi = false),
        )
    }

    @Test
    fun `barre affichee sans focus, la fleche ramene le focus sur Lecture au lieu de viser la barre de progression`() {
        assertEquals(
            PlayerArrowAction.FOCUS_PLAY,
            playerArrowAction(horizontal = true, controlsVisible = true, anyFocused = false, touchUi = false),
        )
        assertEquals(
            PlayerArrowAction.FOCUS_PLAY,
            playerArrowAction(horizontal = false, controlsVisible = true, anyFocused = false, touchUi = false),
        )
    }

    @Test
    fun `au doigt le comportement ne change pas`() {
        assertEquals(
            PlayerArrowAction.WAKE,
            playerArrowAction(horizontal = true, controlsVisible = false, anyFocused = false, touchUi = true),
        )
        assertEquals(
            PlayerArrowAction.NAVIGATE,
            playerArrowAction(horizontal = true, controlsVisible = true, anyFocused = false, touchUi = true),
        )
    }
}
