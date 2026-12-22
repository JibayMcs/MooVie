package fr.moovie.tv.data.sources

import fr.moovie.tv.shared.maintenantMs
import fr.moovie.tv.core.sources.model.EmbedLink
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.core.sources.usecase.isCacheComplete
import fr.moovie.tv.core.sources.usecase.isProviderFailing
import fr.moovie.tv.data.store.preferencesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import fr.moovie.tv.shared.appBuildId
import kotlinx.serialization.json.Json

private const val ENTRY_PREFIX = "sources:"

/**
 * Date d'écriture d'une entrée, dans une clé à part (`sourcesat:<clé>`).
 *
 * L'élagage lisait `savedAt` en décodant les 80 JSON à chaque `put`. Avec cette
 * clé, il ne lit que des entiers. Une entrée d'avant ce champ n'en a pas : elle
 * compte pour 0, donc part la première - elle périme en six heures de toute façon.
 */
private const val STAMP_PREFIX = "sourcesat:"

/**
 * Pannes des catalogues, par nom : nombre d'échecs d'affilée
 * (`provfailn:<nom>`) et date du dernier (`provfailat:<nom>`). Globales et non
 * par fiche : un domaine coupé l'est pour tous les titres. Voir
 * [isProviderFailing].
 */
private const val FAIL_COUNT_PREFIX = "provfailn:"
private const val FAIL_AT_PREFIX = "provfailat:"

/**
 * Catalogues tenus pour en panne dans ce jeu de préférences, à l'instant [now].
 * Pure, pour être vérifiée sans magasin.
 */
internal fun failingProviders(
    counts: Map<String, Int>,
    lastFailures: Map<String, Long>,
    now: Long,
): Set<String> = counts.filter { (name, n) ->
    isProviderFailing(n, lastFailures[name] ?: 0L, now)
}.keys

/**
 * Noms d'entrées à retirer pour revenir à [max] : les plus anciennes d'abord.
 * Pure, pour être vérifiée sans magasin.
 */
internal fun entriesToPrune(stamps: Map<String, Long>, max: Int): List<String> =
    if (stamps.size <= max) emptyList()
    else stamps.entries.sortedBy { it.value }.take(stamps.size - max).map { it.key }

/**
 * Durée de validité d'une entrée. On ne cache que les **liens d'embed** (la page
 * de l'hébergeur), pas le flux vidéo final : ces pages restent valables
 * longtemps, là où l'URL de flux extraite expire souvent en moins de deux heures
 * et parfois se lie à l'IP. Quelques heures évitent de resservir des liens d'un
 * catalogue qui a bougé.
 */
private const val TTL_MS = 6L * 60 * 60 * 1000

/**
 * L'entrée vient-elle du build qui tourne ?
 *
 * Compare l'identité de build, pas le numéro de version : deux builds du même
 * numéro (test local installé par-dessus la release) ne doivent pas se
 * resservir leurs listes. Une entrée sans identité (vide) est toujours périmée.
 *
 * Isolée pour être vérifiable sans magasin — les tests unitaires Android n'ont
 * pas de DataStore, et l'invariant qui compte est cette comparaison, pas la
 * mécanique de lecture autour.
 */
internal fun writtenByRunningVersion(buildId: String): Boolean =
    buildId.isNotEmpty() && buildId == appBuildId

/** Nombre max d'entrées conservées (purge des plus anciennes au-delà). */
private const val MAX_ENTRIES = 80

@Serializable
private data class CachedSources(
    val links: List<EmbedLink>,
    val savedAt: Long,
    /**
     * Catalogues **interrogés** pour produire cette entrée — pas seulement ceux
     * qui ont rendu quelque chose. Sans ça, une entrée écrite avant l'ajout d'un
     * provider (ou pendant qu'il était désactivé) resservait indéfiniment sa
     * liste amputée : le catalogue neuf n'était jamais consulté sur les fiches
     * déjà visitées, et l'utilisateur gardait la redondance de l'ancienne
     * version. Vide = entrée d'une version antérieure, à refaire.
     */
    val providers: List<String> = emptyList(),
    /**
     * Identité du build qui a écrit l'entrée ([appBuildId]), pas seulement son
     * numéro de version.
     *
     * Le champ [providers] couvre le catalogue **ajouté** ; celui-ci couvre le
     * catalogue **corrigé**, qui est le cas le plus fréquent et que rien ne
     * rattrapait. Une entrée reste « complète » quand un provider se met à
     * rendre autre chose : mêmes catalogues interrogés, donc resservie telle
     * quelle pendant six heures.
     *
     * Constaté sur anime-sama : la VF venait d'être débloquée, la sonde la
     * voyait, et l'application affichait encore « Aucune source en VF » sur les
     * fiches déjà visitées. Le correctif était bon, le cache le masquait — et
     * rien ne permettait de forcer la relecture.
     *
     * Le numéro de version ne suffit pas : un test local installé par-dessus la
     * release garde le même `versionName` et ressert pourtant les listes de
     * l'ancien code. D'où l'identité de build, qui change à chaque commit.
     *
     * Vide = entrée d'avant ce champ (ou d'une version où il n'existait pas),
     * à refaire. Une identité qui change est un signal bien plus sûr qu'une
     * durée : c'est exactement le moment où le code d'extraction a pu changer.
     */
    val buildId: String = "",
)

/**
 * Cache disque des liens d'embed trouvés par les providers, indexé par clé de
 * lecture ("movie:<id>" / "tv:<id>:s<S>e<E>").
 *
 * Objectif : au retour sur une fiche déjà consultée, afficher les sources
 * immédiatement au lieu de réinterroger les trois providers. Le flux jouable,
 * lui, est toujours ré-extrait au moment de lire.
 *
 * Lectures et écritures s'exécutent sur `Dispatchers.Default`, quel que soit
 * l'appelant : le JSON d'une fiche porte toute sa liste de liens, et DataStore
 * exécute la transformation d'un `edit` dans le contexte de celui qui l'appelle,
 * ici le fil de l'interface.
 */
class SourceCacheRepository {

    private val store = preferencesStore("moovie_sources_cache")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Liens en cache pour cette clé, ou null si absent, périmé, ou **incomplet**.
     *
     * Incomplet = [expectedProviders] contient un catalogue que l'entrée n'a pas
     * interrogé. C'est le cas juste après une mise à jour qui ajoute un provider,
     * ou quand l'utilisateur en réactive un : resservir l'entrée telle quelle
     * masquerait le nouveau catalogue pendant toute la durée de vie du cache.
     */
    suspend fun get(
        key: String,
        expectedProviders: Set<String> = emptySet(),
    ): List<EmbedLink>? = withContext(Dispatchers.Default) { lis(key, expectedProviders) }

    private suspend fun lis(key: String, expectedProviders: Set<String>): List<EmbedLink>? {
        if (key.isBlank()) return null
        val prefs = store.data.first()
        val raw = prefs[stringPreferencesKey(ENTRY_PREFIX + key)] ?: return null
        val entry = runCatching { json.decodeFromString<CachedSources>(raw) }.getOrNull() ?: return null
        if (maintenantMs() - entry.savedAt > TTL_MS) return null
        // Écrite par un autre build : le code qui a produit ces liens n'est
        // plus celui qui tourne.
        if (!writtenByRunningVersion(entry.buildId)) return null
        // Un catalogue en panne répétée est dispensé : sans ça, un seul domaine
        // mort rendait toutes les entrées incomplètes, sur toutes les fiches.
        val failing = if (expectedProviders.isEmpty()) emptySet() else failingIn(prefs)
        if (!isCacheComplete(entry.providers, expectedProviders, failing)) return null
        return entry.links.ifEmpty { null }
    }

    /** Seule porte des écritures : c'est elle qui garantit l'exécution hors du fil appelant. */
    private suspend fun ecris(bloc: (MutablePreferences) -> Unit) {
        withContext(Dispatchers.Default) { store.edit { bloc(it) } }
    }

    /** Catalogues actuellement en panne répétée, lus dans [prefs]. */
    private fun failingIn(prefs: Preferences): Set<String> {
        val map = prefs.asMap()
        val counts = map.entries
            .filter { it.key.name.startsWith(FAIL_COUNT_PREFIX) }
            .associate { it.key.name.removePrefix(FAIL_COUNT_PREFIX) to ((it.value as? Int) ?: 0) }
        if (counts.isEmpty()) return emptySet()
        val stamps = counts.keys.associateWith { name ->
            (map[longPreferencesKey(FAIL_AT_PREFIX + name)] as? Long) ?: 0L
        }
        return failingProviders(counts, stamps, maintenantMs())
    }

    /**
     * Retient ce que les catalogues viennent de faire : [answered] ont répondu
     * (même sans rien trouver), [failed] sont tombés en délai dépassé ou en
     * exception. Une réponse remet le compteur à zéro ; un échec l'incrémente.
     */
    suspend fun recordProviderOutcomes(answered: Set<String>, failed: Set<String>) {
        if (answered.isEmpty() && failed.isEmpty()) return
        val now = maintenantMs()
        ecris { prefs ->
            answered.forEach { name ->
                prefs.remove(intPreferencesKey(FAIL_COUNT_PREFIX + name))
                prefs.remove(longPreferencesKey(FAIL_AT_PREFIX + name))
            }
            (failed - answered).forEach { name ->
                val key = intPreferencesKey(FAIL_COUNT_PREFIX + name)
                prefs[key] = (prefs[key] ?: 0) + 1
                prefs[longPreferencesKey(FAIL_AT_PREFIX + name)] = now
            }
        }
    }

    /**
     * Mémorise les liens d'une fiche (ignoré si la recherche n'a rien donné).
     *
     * [providers] est l'ensemble **interrogé**, catalogues muets compris : un
     * provider qui n'a rien pour ce titre a quand même fait son travail, et
     * l'exclure ferait rejeter l'entrée à chaque relecture.
     */
    suspend fun put(key: String, links: List<EmbedLink>, providers: Set<String> = emptySet()) {
        if (key.isBlank() || links.isEmpty()) return
        ecris { prefs ->
            prefs[stringPreferencesKey(ENTRY_PREFIX + key)] = json.encodeToString(
                CachedSources(links, maintenantMs(), providers.sorted(), appBuildId),
            )
            prefs[longPreferencesKey(STAMP_PREFIX + key)] = maintenantMs()
            prune(prefs)
        }
    }

    /**
     * Oublie une entrée. Appelé quand aucun lien issu du cache n'a pu être lu :
     * ils sont probablement tous morts, mieux vaut refaire une vraie recherche.
     */
    suspend fun invalidate(key: String) {
        if (key.isBlank()) return
        ecris {
            it.remove(stringPreferencesKey(ENTRY_PREFIX + key))
            it.remove(longPreferencesKey(STAMP_PREFIX + key))
        }
    }

    /**
     * Vide tout le cache des sources, pannes de catalogues comprises : le
     * bouton « Vider » est le recours quand quelque chose a bougé, il doit
     * repartir d'une page blanche.
     */
    suspend fun clear() {
        ecris { prefs ->
            prefs.asMap().keys
                .filter {
                    it.name.startsWith(ENTRY_PREFIX) || it.name.startsWith(STAMP_PREFIX) ||
                        it.name.startsWith(FAIL_COUNT_PREFIX) || it.name.startsWith(FAIL_AT_PREFIX)
                }
                .toList()
                .forEach {
                    prefs.remove(stringPreferencesKey(it.name))
                    prefs.remove(longPreferencesKey(it.name))
                    prefs.remove(intPreferencesKey(it.name))
                }
        }
    }

    /** Garde les [MAX_ENTRIES] entrées les plus récentes, sans décoder de JSON. */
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
