package fr.moovie.tv.data.backup

import fr.moovie.tv.data.home.HomeLayoutEntry
import fr.moovie.tv.data.home.HomeLayoutState
import fr.moovie.tv.data.home.HomeRowKind
import fr.moovie.tv.data.home.PinnedGenre
import fr.moovie.tv.data.home.mergeHomeLayouts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Une restauration en [ImportMode.REPLACE] est une décision locale : la
 * synchro qui suit ne doit pas la défaire avec une disposition distante plus
 * récente que le fichier restauré, mais antérieure à la restauration.
 */
class RestoredLayoutTest {

    private val action = PinnedGenre(isTv = false, genreId = 28, name = "Action")

    /** Le fichier restauré : TRENDING_TV en tête, Action épinglé, daté de 1 000. */
    private val fromBackup = HomeLayoutState(
        entries = listOf(
            HomeLayoutEntry(HomeRowKind.TRENDING_TV),
            HomeLayoutEntry(HomeRowKind.RESUME),
            HomeLayoutEntry.of(action, pinnedAt = 900),
        ),
        updatedAt = 1_000,
    )

    /** Un autre appareil, réorganisé à 2 000 et qui a désépinglé Action à 1 500. */
    private val remote = HomeLayoutState(
        entries = listOf(HomeLayoutEntry(HomeRowKind.RESUME), HomeLayoutEntry(HomeRowKind.TRENDING_TV)),
        updatedAt = 2_000,
        genresRemovedAt = mapOf(action.key to 1_500L),
    )

    @Test
    fun `la restauration est datee de maintenant`() {
        val restored = restoredLayout(fromBackup, now = 3_000)

        assertEquals(3_000L, restored.updatedAt)
        assertEquals(3_000L, restored.entries.single { it.genre != null }.pinnedAt)
        assertEquals(fromBackup.entries.map { it.id }, restored.entries.map { it.id })
    }

    @Test
    fun `la synchro suivante ne defait pas la disposition restauree`() {
        val restored = restoredLayout(fromBackup, now = 3_000)

        val afterSync = mergeHomeLayouts(restored, remote)

        assertEquals(HomeRowKind.TRENDING_TV, afterSync.entries.first().kind)
        assertTrue(afterSync.entries.any { it.genre == action }, "le genre restauré a été décroché")
    }

    /** Le défaut d'avant : restaurée à sa date d'origine, elle perdait. */
    @Test
    fun `sans date, la disposition distante l emportait`() {
        val afterSync = mergeHomeLayouts(fromBackup, remote)

        assertEquals(HomeRowKind.RESUME, afterSync.entries.first().kind)
        assertTrue(afterSync.entries.none { it.genre == action })
    }
}
