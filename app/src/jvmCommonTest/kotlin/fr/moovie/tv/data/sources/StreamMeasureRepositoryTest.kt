package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.usecase.MEASURE_DEAD_TTL_MS
import fr.moovie.tv.core.sources.usecase.MEASURE_OK_TTL_MS
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import fr.moovie.tv.data.store.InMemoryPreferences
import fr.moovie.tv.data.store.overrideStores
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import fr.moovie.tv.core.sources.model.EmbedLink
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Le magasin des mesures de qualité, de bout en bout.
 *
 * `SourceCacheFreshnessTest` verrouille la **règle** de péremption ; celui-ci
 * vérifie que le dépôt l'applique vraiment, qu'un aller-retour disque rend ce
 * qu'on y a mis, et que la purge ne mange pas les entrées récentes. Autant de
 * choses que la règle seule ne dit pas.
 *
 * Il ne tient debout que grâce au magasin en mémoire — c'est exactement le
 * déblocage qu'on en attendait au-delà de `syncFingerprint`.
 */
class StreamMeasureRepositoryTest {

    private val now = 1_800_000_000_000L

    @BeforeTest
    fun fresh() = useInMemoryStores()

    @AfterTest
    fun restore() = useFileStores()

    @Test
    fun `une mesure ecrite se relit telle quelle`() = runTest {
        val repo = StreamMeasureRepository()
        repo.put("https://vidzy.org/e/abc", listOf(1080, 720, 480), playable = true, now = now)

        val mesure = repo.all(now)["https://vidzy.org/e/abc"]

        assertEquals(listOf(1080, 720, 480), mesure?.heights)
        assertEquals(true, mesure?.playable)
    }

    /**
     * **Le gain recherché.** Sans ça, rouvrir une fiche de quinze sources après
     * un redémarrage relance quinze extractions pour retrouver des hauteurs déjà
     * connues.
     */
    @Test
    fun `plusieurs liens se relisent en une seule lecture`() = runTest {
        val repo = StreamMeasureRepository()
        repeat(15) { i -> repo.put("https://h.tld/e/$i", listOf(1080), playable = true, now = now) }

        val tout = repo.all(now)

        assertEquals(15, tout.size)
        assertTrue(tout.values.all { it.heights == listOf(1080) })
    }

    @Test
    fun `une mesure jouable survit a la journee mais pas au-dela`() = runTest {
        val repo = StreamMeasureRepository()
        repo.put("https://h.tld/e/1", listOf(1080), playable = true, now = now)

        assertEquals(1, repo.all(now + MEASURE_OK_TTL_MS - 1).size)
        assertEquals(0, repo.all(now + MEASURE_OK_TTL_MS + 1).size)
    }

    /**
     * **Le test qui compte.** Un verdict d'échec gardé comme une mesure
     * laisserait la source grisée au lancement suivant, sans recours visible :
     * il faudrait vider tout le cache des sources en ayant deviné le rapport.
     * La sonde a des faux négatifs connus — un `HEAD` refusé suffit.
     */
    @Test
    fun `un echec s oublie de lui-meme quand une mesure tiendrait encore`() = runTest {
        val repo = StreamMeasureRepository()
        repo.put("https://mort.tld/e/1", emptyList(), playable = false, now = now)
        repo.put("https://vivant.tld/e/1", listOf(720), playable = true, now = now)

        val apres = repo.all(now + MEASURE_DEAD_TTL_MS + 1)

        assertNull(apres["https://mort.tld/e/1"], "l'echec doit etre re-sonde")
        assertEquals(listOf(720), apres["https://vivant.tld/e/1"]?.heights)
    }

    @Test
    fun `un echec recent evite de re-sonder`() = runTest {
        val repo = StreamMeasureRepository()
        repo.put("https://mort.tld/e/1", emptyList(), playable = false, now = now)

        val mesure = repo.all(now + MEASURE_DEAD_TTL_MS - 1)["https://mort.tld/e/1"]

        assertEquals(false, mesure?.playable)
    }

    /**
     * Le vidage des réglages doit emporter les deux magasins : n'en vider qu'un
     * laisserait les sources reclassées sur des hauteurs d'avant.
     */
    @Test
    fun `vider n en laisse aucune`() = runTest {
        val repo = StreamMeasureRepository()
        repeat(5) { i -> repo.put("https://h.tld/e/$i", listOf(1080), playable = true, now = now) }

        repo.clear()

        assertEquals(emptyMap(), repo.all(now))
    }

    /**
     * La purge garde les plus récentes. Une purge qui trierait à l'envers
     * viderait le magasin de ce qu'on vient d'apprendre, et le symptôme serait
     * une lenteur qui revient sans raison au bout d'un moment d'usage.
     */
    @Test
    fun `la purge garde les mesures les plus recentes`() = runTest {
        val repo = StreamMeasureRepository()
        // Au-delà du plafond, en datant chacune pour que l'ordre soit décidable.
        repeat(420) { i ->
            repo.put("https://h.tld/e/$i", listOf(i), playable = true, now = now + i)
        }

        val restantes = repo.all(now + 420)

        assertTrue(restantes.size <= 400, "plafond depasse : ${restantes.size}")
        assertTrue(
            "https://h.tld/e/419" in restantes,
            "la derniere mesure ecrite doit survivre a la purge",
        )
        assertTrue(
            "https://h.tld/e/0" !in restantes,
            "la plus ancienne devait partir la premiere",
        )
    }

    /**
     * **Le gain de l'écriture groupée.** Les sondes d'une fiche aboutissent
     * presque ensemble ; chacune réécrivait le fichier entier. Elles doivent
     * maintenant partir en une seule transaction.
     */
    @Test
    fun `des sondes rapprochees ne font qu une ecriture`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        (0 until 15).map { i ->
            async { repo.put("https://h.tld/e/$i", listOf(1080), playable = true, now = now) }
        }.awaitAll()

        assertEquals(1, compteur.writes, "une ecriture attendue pour quinze sondes")
        assertEquals(15, repo.all(now).size)
    }

    /** Pendant la fenêtre de regroupement, la mesure est déjà visible. */
    @Test
    fun `une mesure en attente d ecriture se relit deja`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        val job = launch { repo.put("https://h.tld/e/1", listOf(720), playable = true, now = now) }
        advanceTimeBy(1)

        assertEquals(0, compteur.writes)
        assertEquals(listOf(720), repo.all(now)["https://h.tld/e/1"]?.heights)
        job.join()
        assertEquals(1, compteur.writes)
    }

    /** Une fiche quittée pendant la fenêtre ne perd pas ce qu'elle a mesuré. */
    @Test
    fun `une sonde annulee ecrit quand meme sa mesure`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        val job = launch { repo.put("https://h.tld/e/1", listOf(480), playable = true, now = now) }
        advanceTimeBy(1)
        job.cancel()
        job.join()

        assertEquals(1, compteur.writes)
        assertEquals(listOf(480), repo.all(now)["https://h.tld/e/1"]?.heights)
    }

    /**
     * Le rythme réel d'un panneau : trois sondes à la fois, une seconde chacune.
     * Une fenêtre plus courte que ce rythme ne regroupe rien.
     */
    @Test
    fun `vingt-huit sondes par vagues de trois tiennent en quatre ecritures`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        (0 until 28).map { i ->
            launch {
                delay(i / 3 * 1_000L)
                repo.put("https://h.tld/e/$i", listOf(1080), playable = true, now = now)
            }
        }.joinAll()

        assertTrue(compteur.writes in 1..4, "ecritures : ${compteur.writes}")
        assertEquals(28, repo.all(now).size)
    }

    /**
     * Des sondes à la même échéance demandent chacune un vidage. Celles qui ont
     * attendu derrière la première n'ont plus rien à écrire : elles emportaient
     * pourtant les mesures arrivées pendant cette écriture, une transaction par
     * sonde. Horloge tenue à la main : `runTest` ferait avancer le temps virtuel
     * pendant que l'écriture, elle, tourne sur un vrai fil.
     */
    @Test
    fun `une mesure arrivee pendant une ecriture attend sa propre echeance`() = runBlocking {
        val feux = Channel<Unit>()
        val compteur = CountingPreferences().also { it.feux = feux }
        overrideStores { compteur }
        val repo = StreamMeasureRepository()
        val horloge = TestCoroutineScheduler()
        val ecran = CoroutineScope(StandardTestDispatcher(horloge))
        fun sonde(i: Int) = ecran.launch { repo.put("https://h.tld/e/$i", listOf(1080), playable = true, now = now) }
        suspend fun attend(jobs: List<Job>) = withTimeout(8_000) {
            while (jobs.any { it.isActive }) {
                horloge.runCurrent()
                delay(1)
            }
        }

        // Une première écriture tient le verrou : les quinze suivantes arrivent à
        // échéance derrière elle, et demandent donc toutes leur vidage.
        val premiere = sonde(0)
        horloge.advanceTimeBy(10_000)
        withTimeout(8_000) { compteur.entrees.receive() }
        val ensemble = (1..15).map(::sonde)
        horloge.advanceTimeBy(10_000)
        feux.send(Unit)

        // La deuxième écriture emporte les quinze ; la tardive arrive pendant.
        withTimeout(8_000) { compteur.entrees.receive() }
        val tardive = sonde(16)
        horloge.runCurrent()
        feux.close()
        attend(ensemble + premiere)
        assertEquals(2, compteur.writes, "la mesure tardive est partie avant son heure")

        horloge.advanceTimeBy(10_000)
        attend(listOf(tardive))
        assertEquals(3, compteur.writes)
        assertEquals(17, repo.all(now).size)
    }

    /** Fermer le panneau n'attend pas la fin de la fenêtre, et n'écrit pas deux fois. */
    @Test
    fun `le vidage explicite ecrit tout de suite et une seule fois`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        val job = launch { repo.put("https://h.tld/e/1", listOf(720), playable = true, now = now) }
        advanceTimeBy(1)
        repo.flushPending()

        assertEquals(1, compteur.writes)
        job.join()
        assertEquals(1, compteur.writes)
        assertEquals(1, repo.all(now).size)
    }

    /** Un disque plein ne doit pas coûter le lot : l'écriture suivante l'emporte. */
    @Test
    fun `un lot dont l ecriture echoue est retente`() = runTest {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val repo = StreamMeasureRepository()

        compteur.enPanne = true
        assertFailsWith<IllegalStateException> {
            repo.put("https://h.tld/e/1", listOf(720), playable = true, now = now)
        }
        compteur.enPanne = false
        repo.put("https://h.tld/e/2", listOf(1080), playable = true, now = now)

        assertEquals(setOf("https://h.tld/e/1", "https://h.tld/e/2"), repo.all(now).keys)
    }

    /**
     * DataStore exécute la transformation dans le contexte de l'appelant : sans
     * changement de fil, l'encodage et l'élagage tournaient sur l'interface.
     */
    @Test
    fun `l ecriture ne tourne pas sur le fil de l appelant`() {
        val compteur = CountingPreferences()
        overrideStores { compteur }
        val fauxMain = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fauxMain.use {
            runBlocking(it) {
                val appelant = Thread.currentThread()
                val mesures = StreamMeasureRepository()
                val job = launch { mesures.put("https://h.tld/e/1", listOf(720), playable = true, now = now) }
                yield()
                mesures.flushPending()
                job.cancelAndJoin()
                SourceCacheRepository().put("movie:1", listOf(EmbedLink("https://h.tld/e/1", "h")), setOf("p"))

                assertEquals(2, compteur.fils.size)
                assertTrue(compteur.fils.none { fil -> fil === appelant })
            }
        }
    }

    private class CountingPreferences : DataStore<Preferences> {
        private val inner = InMemoryPreferences()
        val fils = CopyOnWriteArrayList<Thread>()

        @Volatile
        var enPanne = false

        /** Posés, ils retiennent chaque écriture jusqu'à ce que le test la libère. */
        @Volatile
        var feux: Channel<Unit>? = null
        val entrees = Channel<Unit>(Channel.UNLIMITED)

        @Volatile
        var writes = 0
            private set

        override val data: Flow<Preferences> get() = inner.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            check(!enPanne) { "disque plein" }
            fils += Thread.currentThread()
            writes++
            entrees.send(Unit)
            // Fermés, ils laissent passer : une écriture en trop doit faire échouer
            // le test, pas le suspendre en tenant le verrou des vidages.
            feux?.receiveCatching()
            return inner.updateData(transform)
        }
    }
}
