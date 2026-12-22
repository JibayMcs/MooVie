package fr.moovie.tv.ui.details

import androidx.lifecycle.viewModelScope
import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.sources.PasserelleExtracteurs
import fr.moovie.tv.data.sources.StreamMeasureRepository
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** La mesure d'un panneau, du lien demandé au verdict écrit sur le disque. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailsRequestQualityTest {

    private val fauxMain = Executors.newSingleThreadExecutor { Thread(it, "faux-main") }.asCoroutineDispatcher()
    private val passerelleOrigine = PasserelleExtracteurs.suivante
    private val liens = List(8) { EmbedLink(url = "https://uqload.cx/embed-abc$it.html", hoster = "uqload") }

    @BeforeTest
    fun prepare() {
        useInMemoryStores()
        Dispatchers.setMain(fauxMain)
        // Le tampon des mesures est partagé par toute la JVM de test.
        runBlocking { StreamMeasureRepository().clear() }
    }

    @AfterTest
    fun range() {
        PasserelleExtracteurs.suivante = passerelleOrigine
        Dispatchers.resetMain()
        fauxMain.close()
        useFileStores()
    }

    /**
     * Quitter l'application pendant les mesures annule celles qui restent. Prises
     * pour des échecs, elles étaient écrites « ne répond pas », y compris pour les
     * liens qui attendaient encore leur tour, et le panneau revenait grisé au
     * lancement suivant.
     */
    @Test
    fun `une mesure annulee ne condamne aucun lien`() = runBlocking {
        val parti = CompletableDeferred<Unit>()
        PasserelleExtracteurs.suivante = object : HttpGateway {
            override suspend fun fetch(request: HttpRequest): HttpResponse? {
                parti.complete(Unit)
                awaitCancellation()
            }
        }
        val vm = withContext(fauxMain) { DetailsViewModel().also { vm -> liens.forEach(vm::requestQuality) } }
        withTimeout(8_000) { parti.await() }

        vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()

        assertEquals(emptyMap(), StreamMeasureRepository().all())
        assertTrue(vm.linkStatus.value.values.none { it == LinkStatus.DEAD })
    }

    /** L'envers : un hébergeur qui ne répond pas reste un échec, affiché et retenu. */
    @Test
    fun `un hebergeur muet est note mort et retenu a la fermeture du panneau`() = runBlocking {
        PasserelleExtracteurs.suivante = object : HttpGateway {
            override suspend fun fetch(request: HttpRequest): HttpResponse? = null
        }
        val vm = withContext(fauxMain) { DetailsViewModel().also { vm -> liens.forEach(vm::requestQuality) } }

        withTimeout(8_000) {
            vm.linkStatus.first { m -> m.size == liens.size && m.values.all { it == LinkStatus.DEAD } }
        }
        withContext(fauxMain) { vm.closePanel() }

        val retenues = StreamMeasureRepository().all()
        assertEquals(liens.map { it.url }.toSet(), retenues.keys)
        assertTrue(retenues.values.none { it.playable })
        vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
    }
}
