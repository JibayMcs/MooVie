package fr.moovie.tv.data.profile

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import fr.moovie.tv.data.store.ActiveProfile
import fr.moovie.tv.data.store.DEFAULT_PROFILE_ID
import fr.moovie.tv.data.store.InMemoryPreferences
import fr.moovie.tv.data.store.overrideStores
import fr.moovie.tv.data.store.useFileStores
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [ActiveProfile] ne bouge qu'une fois l'écriture réussie.
 *
 * Le retrait d'un profil se décide dans un bloc `edit`, que DataStore peut
 * rejouer et dont l'écriture peut échouer. Basculer le profil actif depuis là
 * laissait l'app sur le profil d'origine alors que le magasin, lui, n'avait
 * rien retiré.
 */
class ActiveProfileWriteTest {

    /** Un magasin en mémoire dont on peut faire échouer la prochaine écriture. */
    private class FlakyStore : DataStore<Preferences> {
        private val inner = InMemoryPreferences()
        var failNext = false
        override val data: Flow<Preferences> = inner.data
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failNext) {
                failNext = false
                // Le bloc s'exécute, puis l'écriture échoue : c'est le cas qui piégeait.
                transform(inner.data.first())
                throw IllegalStateException("écriture refusée")
            }
            return inner.updateData(transform)
        }
    }

    private val stores = mutableMapOf<String, FlakyStore>()

    @BeforeTest
    fun avant() {
        stores.clear()
        overrideStores { name -> stores.getOrPut(name) { FlakyStore() } }
        ActiveProfile.id = DEFAULT_PROFILE_ID
    }

    @AfterTest
    fun apres() {
        ActiveProfile.id = DEFAULT_PROFILE_ID
        useFileStores()
    }

    private fun profilesStore() = stores.entries.single { it.key.contains("moovie_profiles") }.value

    @Test
    fun `une suppression qui echoue ne change pas le profil actif`() = runTest {
        val repo = ProfileRepository()
        val p = repo.create("Enfants", now = 1_000)
        repo.setActive(p.id)

        profilesStore().failNext = true
        assertFailsWith<IllegalStateException> { repo.delete(p.id, now = 2_000) }

        assertEquals(p.id, ActiveProfile.id)
        assertEquals(p.id, repo.activeId.first())
        assertTrue(repo.profiles.first().any { it.id == p.id })
    }

    @Test
    fun `un retrait distant qui echoue ne change pas le profil actif`() = runTest {
        val repo = ProfileRepository()
        val p = repo.create("Enfants", now = 1_000)
        repo.setActive(p.id)

        profilesStore().failNext = true
        assertFailsWith<IllegalStateException> { repo.mergeDeletions(mapOf(p.id to 2_000L)) }

        assertEquals(p.id, ActiveProfile.id)
        assertTrue(repo.profiles.first().any { it.id == p.id })
    }

    @Test
    fun `un retrait reussi bascule sur le profil d origine`() = runTest {
        val repo = ProfileRepository()
        val p = repo.create("Enfants", now = 1_000)
        repo.setActive(p.id)

        repo.mergeDeletions(mapOf(p.id to 2_000L))

        assertEquals(DEFAULT_PROFILE_ID, ActiveProfile.id)
        assertEquals(DEFAULT_PROFILE_ID, repo.activeId.first())
    }
}
