package fr.moovie.tv.data.settings

import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Le réglage « Vidéo compatible ambiance lumineuse » est coupé par défaut.
 *
 * Il change le type de surface du lecteur (TextureView au lieu de SurfaceView) :
 * une installation qui ne l'a jamais touché doit garder le chemin vidéo d'origine.
 * Une valeur par défaut à `true` ferait basculer tout le monde sur la TextureView.
 */
class AmbientCompatibleVideoTest {

    @BeforeTest
    fun avant() = useInMemoryStores()

    @AfterTest
    fun apres() = useFileStores()

    @Test
    fun `le réglage est coupé par défaut`() = runTest {
        assertFalse(SettingsRepository().ambientCompatibleVideo.first())
    }

    @Test
    fun `le réglage relit la valeur écrite`() = runTest {
        val reglages = SettingsRepository()
        reglages.setAmbientCompatibleVideo(true)
        assertEquals(true, reglages.ambientCompatibleVideo.first())

        reglages.setAmbientCompatibleVideo(false)
        assertEquals(false, reglages.ambientCompatibleVideo.first())
    }
}
