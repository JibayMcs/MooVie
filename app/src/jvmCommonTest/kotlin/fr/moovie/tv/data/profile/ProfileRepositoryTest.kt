package fr.moovie.tv.data.profile

import fr.moovie.tv.data.store.ActiveProfile
import fr.moovie.tv.data.store.DEFAULT_PROFILE_ID
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import fr.moovie.tv.data.sync.MoovieClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Le dépôt des profils, de bout en bout sur un magasin en mémoire.
 *
 * Deux choses y sont verrouillées : les dates passent par [MoovieClock] (elles
 * sont comparées entre appareils), et chaque modification lit et écrit dans la
 * même transaction (un import concurrent ne doit rien perdre).
 */
class ProfileRepositoryTest {

    @BeforeTest
    fun avant() {
        useInMemoryStores()
        ActiveProfile.id = DEFAULT_PROFILE_ID
    }

    @AfterTest
    fun apres() {
        ActiveProfile.id = DEFAULT_PROFILE_ID
        useFileStores()
    }

    @Test
    fun `la creation est datee par l horloge commune`() = runTest {
        val repo = ProfileRepository()
        val avant = MoovieClock.now()

        val cree = repo.create("Enfants")

        // MoovieClock ne rend jamais deux fois la même valeur : strictement après.
        assertTrue(cree.createdAt > avant, "createdAt ${cree.createdAt} <= $avant")
    }

    @Test
    fun `la suppression est datee par l horloge commune`() = runTest {
        val repo = ProfileRepository()
        val cree = repo.create("Enfants")

        repo.delete(cree.id)

        val pierre = repo.deletedAt.first().getValue(cree.id)
        assertTrue(pierre > cree.createdAt)
        assertTrue(repo.isDeleted(cree, repo.deletedAt.first()))
    }

    /** Le cas de M3 : des écritures concurrentes ne s'écrasent plus. */
    @Test
    fun `des creations concurrentes sont toutes gardees`() = runTest {
        val repo = ProfileRepository()

        (1..10).map { i -> async { repo.create("P$i", now = 1_000L + i) } }.awaitAll()

        assertEquals(11, repo.profiles.first().size)
    }

    @Test
    fun `renommage et creation concurrents ne se perdent pas`() = runTest {
        val repo = ProfileRepository()
        val a = repo.create("A", now = 1_000)

        listOf(
            async { repo.rename(a.id, "A2") },
            async { repo.create("B", now = 2_000) },
            async { repo.setColor(a.id, 3) },
        ).awaitAll()

        val tous = repo.profiles.first()
        assertEquals("A2", tous.first { it.id == a.id }.name)
        assertEquals(3, tous.first { it.id == a.id }.colorIndex)
        assertTrue(tous.any { it.name == "B" })
    }

    @Test
    fun `supprimer l actif revient au profil d origine`() = runTest {
        val repo = ProfileRepository()
        val p = repo.create("Enfants", now = 1_000)
        repo.setActive(p.id)

        repo.delete(p.id, now = 2_000)

        assertEquals(DEFAULT_PROFILE_ID, ActiveProfile.id)
        assertEquals(DEFAULT_PROFILE_ID, repo.activeId.first())
        assertFalse(repo.profiles.first().any { it.id == p.id })
        assertEquals(2_000L, repo.deletedAt.first()[p.id])
    }

    @Test
    fun `une pierre tombale plus ancienne n ecrase pas la plus recente`() = runTest {
        val repo = ProfileRepository()
        repo.rememberDeletion("p1", 500)
        repo.rememberDeletion("p1", 200)

        assertEquals(500L, repo.deletedAt.first()["p1"])
    }

    @Test
    fun `un retrait distant posterieur supprime le profil, un anterieur non`() = runTest {
        val repo = ProfileRepository()
        val vieux = repo.create("Vieux", now = 1_000)
        val recree = repo.create("Recree", now = 5_000)
        repo.setActive(vieux.id)

        repo.mergeDeletions(mapOf(vieux.id to 2_000L, recree.id to 3_000L, DEFAULT_PROFILE_ID to 9_999L))

        val ids = repo.profiles.first().map { it.id }
        assertFalse(vieux.id in ids)
        assertTrue(recree.id in ids)
        assertTrue(DEFAULT_PROFILE_ID in ids)
        assertEquals(DEFAULT_PROFILE_ID, ActiveProfile.id)
        assertFalse(DEFAULT_PROFILE_ID in repo.deletedAt.first())
    }
}
