package fr.moovie.tv.data.sources

import fr.moovie.tv.shared.maintenantMs
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.core.sources.usecase.isMeasureFresh
import fr.moovie.tv.data.store.preferencesStore
import fr.moovie.tv.shared.appVersionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val ENTRY_PREFIX = "measure:"

/** Date d'écriture, à part : l'élagage ne décode plus les 400 JSON. Voir [entriesToPrune]. */
private const val STAMP_PREFIX = "measureat:"

/** Voir [SourceCacheRepository] : même raison, même ordre de grandeur. */
private const val MAX_ENTRIES = 400

/**
 * Fenêtre de regroupement des écritures.
 *
 * Les sondes d'une fiche aboutissent à quelques centaines de millisecondes
 * d'écart. Écrire à chacune réécrivait le fichier entier (jusqu'à 400 entrées)
 * une quinzaine de fois à l'ouverture d'une fiche ; attendre un peu laisse les
 * suivantes rejoindre la même transaction.
 */
private const val FLUSH_WINDOW_MS = 750L

/**
 * Mesures apprises mais pas encore écrites.
 *
 * Partagé par toutes les instances du dépôt, comme le fichier qu'il précède :
 * chaque fiche construit son propre [StreamMeasureRepository], et un tampon par
 * instance laisserait un écran relire le disque sans voir ce qu'un autre vient
 * d'y envoyer.
 */
private object PendingMeasures {
    /** Protège [entries]. */
    val lock = Mutex()

    /** Sérialise les vidages, pour qu'une lecture ne tombe jamais entre deux. */
    val flushLock = Mutex()

    val entries = LinkedHashMap<String, StreamMeasure>()
}

/**
 * Ce qu'une sonde a appris d'un lien d'embed.
 *
 * @param heights toutes les définitions du flux, la meilleure en tête. Le libellé
 *   affiché s'en déduit, et le classement des sources aussi — on ne stocke donc
 *   pas « 1080p », qui est du texte, mais le nombre qui se compare.
 * @param playable verdict de la sonde. Voir [isMeasureFresh] : il ne se garde pas
 *   aussi longtemps qu'une mesure.
 */
@Serializable
data class StreamMeasure(
    val heights: List<Int> = emptyList(),
    val playable: Boolean = true,
    val savedAt: Long = 0,
    val version: String = "",
)

/**
 * Mémoire des mesures de qualité, indexée par **URL d'embed**.
 *
 * ## Ce que ça règle
 *
 * Aucun catalogue n'annonce la définition en listant ses liens : il faut résoudre
 * l'embed puis lire la master playlist. Ce travail n'était gardé que le temps
 * d'une session, si bien que rouvrir une fiche de quinze sources après un
 * redémarrage relançait **quinze extractions** pour retrouver des hauteurs déjà
 * connues — au moment précis où l'application doit paraître prompte.
 *
 * ## Pourquoi un magasin séparé du cache des sources
 *
 * [SourceCacheRepository] est indexé par **titre** et périme en six heures, parce
 * que la liste des liens d'un catalogue bouge. Une mesure, elle, appartient à
 * **un lien** et vit bien plus longtemps. Les loger ensemble ferait jeter les
 * mesures à chaque péremption de la liste, ce qui est exactement le travail qu'on
 * cherche à ne pas refaire ; et un même hébergeur revu sous un autre titre
 * profite ici de ce qu'on sait déjà de lui.
 *
 * ## Global, et non par profil
 *
 * La définition d'un flux est un fait de l'installation, pas un goût. Deux
 * profils qui ouvrent la même fiche n'ont aucune raison de re-sonder chacun de
 * leur côté — d'où l'absence de ce magasin dans
 * [fr.moovie.tv.data.store.PROFILE_SCOPED_STORES].
 */
class StreamMeasureRepository {

    private val store = preferencesStore("moovie_stream_measures")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Toutes les mesures encore fraîches, par URL d'embed.
     *
     * Tout d'un coup, et non lien par lien : DataStore relit son fichier entier à
     * chaque accès, et l'interroger quinze fois à l'ouverture d'une fiche
     * dépenserait une part de ce qu'on vient d'économiser. L'appelant garde le
     * résultat pour la durée de son écran.
     */
    suspend fun all(now: Long = maintenantMs()): Map<String, StreamMeasure> {
        // Sous le verrou des vidages : une mesure sortie du tampon mais pas
        // encore sur disque serait sinon invisible des deux côtés.
        val (stored, pending) = PendingMeasures.flushLock.withLock {
            store.data.first() to PendingMeasures.lock.withLock { PendingMeasures.entries.toMap() }
        }
        // Jusqu'à 400 JSON : hors du thread de l'appelant, qui est souvent Main.
        return withContext(Dispatchers.Default) {
            val decoded = stored.asMap().mapNotNull { (key, value) ->
                if (!key.name.startsWith(ENTRY_PREFIX)) return@mapNotNull null
                val entry = runCatching { json.decodeFromString<StreamMeasure>(value as String) }
                    .getOrNull() ?: return@mapNotNull null
                key.name.removePrefix(ENTRY_PREFIX) to entry
            }.toMap()
            (decoded + pending).filterValues { entry ->
                isMeasureFresh(entry.savedAt, entry.playable, entry.version, appVersionName, now)
            }
        }
    }

    /**
     * Retient ce qu'une sonde vient d'apprendre.
     *
     * L'écriture est **groupée** : la mesure rejoint un tampon, et un seul
     * `edit` emporte tout ce qui s'y est accumulé pendant [FLUSH_WINDOW_MS].
     * [all] voit le tampon, donc rien ne paraît perdu entre-temps. Si
     * l'appelant est annulé pendant l'attente (fiche quittée), le tampon est
     * écrit quand même : ce qu'on a mesuré ne se refait pas gratuitement.
     */
    suspend fun put(
        url: String,
        heights: List<Int>,
        playable: Boolean,
        now: Long = maintenantMs(),
    ) {
        if (url.isBlank()) return
        val measure = StreamMeasure(heights, playable, now, appVersionName)
        PendingMeasures.lock.withLock { PendingMeasures.entries[url] = measure }
        try {
            delay(FLUSH_WINDOW_MS)
        } finally {
            withContext(NonCancellable) { flush() }
        }
    }

    /**
     * Écrit le tampon en une transaction. Le premier appelant dont la fenêtre
     * expire emporte tout ; les suivants trouvent un tampon vide et n'écrivent
     * rien.
     */
    private suspend fun flush() {
        PendingMeasures.flushLock.withLock {
            val batch = PendingMeasures.lock.withLock {
                PendingMeasures.entries.toMap().also { PendingMeasures.entries.clear() }
            }
            if (batch.isEmpty()) return
            store.edit { prefs ->
                batch.forEach { (url, measure) ->
                    prefs[stringPreferencesKey(ENTRY_PREFIX + url)] = json.encodeToString(measure)
                    prefs[longPreferencesKey(STAMP_PREFIX + url)] = measure.savedAt
                }
                prune(prefs)
            }
        }
    }

    /**
     * Oublie tout.
     *
     * Appelée par le bouton « Vider » des réglages, avec le cache des sources :
     * les deux répondent à la même question — « je crois que l'application me
     * ressert du vieux » — et n'en vider qu'un laisserait la moitié du symptôme.
     */
    suspend fun clear() {
        PendingMeasures.flushLock.withLock {
            PendingMeasures.lock.withLock { PendingMeasures.entries.clear() }
            store.edit { prefs ->
                prefs.asMap().keys
                    .filter { it.name.startsWith(ENTRY_PREFIX) || it.name.startsWith(STAMP_PREFIX) }
                    .toList()
                    .forEach { prefs.remove(stringPreferencesKey(it.name)); prefs.remove(longPreferencesKey(it.name)) }
            }
        }
    }

    /** Garde les [MAX_ENTRIES] mesures les plus récentes, sans décoder de JSON. */
    private fun prune(prefs: MutablePreferences) {
        val map = prefs.asMap()
        val stamps = map.filterKeys { it.name.startsWith(ENTRY_PREFIX) }
            .keys.associate { k ->
                k.name to ((map[longPreferencesKey(STAMP_PREFIX + k.name.removePrefix(ENTRY_PREFIX))] as? Long) ?: 0L)
            }
        entriesToPrune(stamps, MAX_ENTRIES).forEach { name ->
            prefs.remove(stringPreferencesKey(name))
            prefs.remove(longPreferencesKey(STAMP_PREFIX + name.removePrefix(ENTRY_PREFIX)))
        }
    }
}
