package fr.moovie.tv.data.settings

import fr.moovie.tv.core.subtitles.model.SubtitleSize
import fr.moovie.tv.data.net.DohProvider
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Un réglage n'émet que lorsque sa propre valeur change.
 *
 * Le magasin réémet tout son contenu à chaque écriture. Sans filtre, le
 * `combine(dohEnabled, dohProvider)` des points d'entrée rappelait
 * `AppDns.configure` à chaque réglage touché : régler la taille des
 * sous-titres reconstruisait le client DoH et vidait le cache DNS.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsDistinctTest {

    @BeforeTest
    fun avant() = useInMemoryStores()

    @AfterTest
    fun apres() = useFileStores()

    @Test
    fun `un reglage sans rapport ne reconfigure pas le DNS`() = runTest {
        val reglages = SettingsRepository()
        val emissions = mutableListOf<Pair<Boolean, DohProvider>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            combine(reglages.dohEnabled, reglages.dohProvider) { on, p -> on to p }
                .collect { emissions += it }
        }

        reglages.setSubtitleSize(SubtitleSize.entries.last())
        reglages.setAutoPlayNext(false)
        reglages.setTrailerSound(true)

        assertEquals(1, emissions.size, "emissions : $emissions")
    }

    @Test
    fun `changer le resolveur DoH reconfigure bien le DNS`() = runTest {
        val reglages = SettingsRepository()
        val emissions = mutableListOf<Pair<Boolean, DohProvider>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            combine(reglages.dohEnabled, reglages.dohProvider) { on, p -> on to p }
                .collect { emissions += it }
        }

        reglages.setDohEnabled(false)

        assertEquals(listOf(true, false), emissions.map { it.first })
    }
}
