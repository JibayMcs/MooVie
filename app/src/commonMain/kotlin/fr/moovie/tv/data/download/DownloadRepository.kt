package fr.moovie.tv.data.download

import fr.moovie.tv.shared.Verrou
import fr.moovie.tv.shared.avec
import fr.moovie.tv.shared.systemeFichiers
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.data.store.preferencesStore
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Le magasin que la file lit et écrit.
 *
 * Un port, comme [DownloadProgress] : sans lui, éprouver la file exigerait un
 * DataStore, donc un appareil. [DownloadRepository] en est l'implémentation.
 */
interface DownloadStore {
    val downloads: Flow<List<Download>>
    suspend fun get(key: String): Download?
    suspend fun put(download: Download)
    suspend fun remove(key: String)
}

/**
 * La liste des téléchargements et leur état.
 *
 * Magasin **global**, non scindé par profil : voir [Download]. Une entrée par
 * clé média, et non une liste sérialisée d'un bloc — deux téléchargements
 * avancent en parallèle du point de vue de l'écran, et réécrire toute la liste
 * à chaque segment ferait de la barre de progression un point de contention.
 */
class DownloadRepository : DownloadStore {

    private val store = preferencesStore("moovie_downloads")
    /** Le flux **partagé** : un seul décodage pour tous les abonnés. */
    override val downloads: Flow<List<Download>> get() = flowPartage(store)

    override suspend fun get(key: String): Download? = store.data.first()[keyOf(key)]
        ?.let { runCatching { json.decodeFromString<Download>(it) }.getOrNull() }

    override suspend fun put(download: Download) {
        store.edit { it[keyOf(download.key)] = json.encodeToString(download) }
    }

    /**
     * Retire l'entrée **et les fichiers**.
     *
     * Les deux ensemble, jamais l'un sans l'autre : une entrée sans fichiers
     * annonce un titre illisible, des fichiers sans entrée occupent le disque
     * sans que rien ne les nomme.
     */
    override suspend fun remove(key: String) {
        store.edit { it.remove(keyOf(key)) }
        runCatching { systemeFichiers.deleteRecursively(downloadDir(key)) }
    }

    /**
     * Ce que les téléchargements occupent réellement, mesuré sur le disque.
     *
     * On somme les fichiers plutôt que les valeurs enregistrées : un
     * téléchargement interrompu par une coupure de courant laisse des octets que
     * personne n'a comptés, et c'est précisément quand le disque se remplit que
     * le chiffre doit être juste.
     */
    fun bytesOnDisk(): Long = moovieDownloadsDir()
        // `listRecursively` remplace `walkBottomUp` : l'ordre n'importe pas
        // pour une somme, seule la couverture compte.
        .let { racine ->
            if (systemeFichiers.metadataOrNull(racine)?.isDirectory != true) return 0L
            systemeFichiers.listRecursively(racine)
                .mapNotNull { systemeFichiers.metadataOrNull(it) }
                .filter { it.isRegularFile }
                .sumOf { it.size ?: 0L }
        }

    private fun keyOf(mediaKey: String) = stringPreferencesKey(PREFIX + mediaKey)

    companion object {
        private const val PREFIX = "dl:"

        private val json = Json { ignoreUnknownKeys = true }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var partage: Pair<DataStore<Preferences>, Flow<List<Download>>>? = null

        /**
         * Les téléchargements, décodés **une fois** hors du thread UI.
         *
         * Cinq écrans collectaient chacun `store.data` et redécodaient toutes les
         * entrées JSON à chaque émission, sur le thread principal. Ici le décodage
         * tourne sur `Default`, ne repart que si la liste change, et s'arrête
         * quand plus personne n'écoute. `replay = 1` plutôt qu'un `StateFlow` :
         * `first()` doit attendre la vraie liste, pas une liste vide d'amorçage.
         */
        val partages: Flow<List<Download>>
            get() = flowPartage(preferencesStore("moovie_downloads"))

        private val verrou = Verrou()

        private fun flowPartage(store: DataStore<Preferences>): Flow<List<Download>> = verrou.avec {
            partage?.takeIf { it.first === store }?.let { return@avec it.second }
            val flux = store.data
                .map { prefs ->
                    prefs.asMap().mapNotNull { (k, v) ->
                        if (!k.name.startsWith(PREFIX)) return@mapNotNull null
                        runCatching { json.decodeFromString<Download>(v as String) }.getOrNull()
                    }.sortedByDescending { it.createdAt }
                }
                .flowOn(Dispatchers.Default)
                .distinctUntilChanged()
                .shareIn(scope, SharingStarted.WhileSubscribed(5_000), replay = 1)
            partage = store to flux
            flux
        }
    }
}
