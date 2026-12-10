package fr.moovie.tv.data.sync

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.data.store.preferencesStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import fr.moovie.tv.shared.genererUuid
import fr.moovie.tv.shared.octetsAleatoires
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Fournisseur choisi, identifiants, et ce que la dernière synchro a appris.
 *
 * Magasin **global** : la synchro appartient à l'installation, pas à une
 * personne. Un profil « Enfants » n'a pas ses propres identifiants B2 — mais ses
 * données voyagent, puisque le fichier porte tous les profils.
 */
class SyncSettingsRepository {

    private val store = preferencesStore("moovie_sync")
    private val json = Json { ignoreUnknownKeys = true }

    val provider: Flow<SyncProvider> = store.data.map { prefs ->
        prefs[PROVIDER]?.let { name ->
            runCatching { SyncProvider.valueOf(name) }.getOrNull()
        } ?: SyncProvider.NONE
    }

    /**
     * Les identifiants du fournisseur actif, par identifiant de champ.
     *
     * Stockés en clair, comme les clés TMDB et TheIntroDB : le dépôt est public,
     * tout chiffrement embarqué serait réversible par quiconque lit le code, et
     * une fausse sécurité vaut moins qu'une contrainte annoncée.
     */
    val credentials: Flow<Map<String, String>> = store.data.map { prefs ->
        prefs[CREDENTIALS]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        }.orEmpty()
    }

    /**
     * Empreinte de la **destination de synchro**, ou chaîne vide si aucune.
     *
     * ## À quoi elle sert
     *
     * Un téléphone qui diffuse un titre sur le téléviseur doit savoir si les
     * deux appareils écrivent au même endroit. Si oui, laisser le téléviseur
     * enregistrer la progression est sans conséquence — la synchro réconcilie.
     * Si non, ce qu'il écrit **pollue un compte qui n'est pas le bon** : le
     * téléviseur ne sert alors que d'écran, et l'historique appartient au
     * téléphone.
     *
     * ## Pourquoi une empreinte et pas les identifiants
     *
     * Elle traverse le réseau local, sur un serveur **sans TLS** — c'est un
     * choix assumé de l'appairage, un certificat auto-signé apprenant le
     * mauvais réflexe. Envoyer une clé B2 en clair sur ce canal serait une
     * fuite ; une empreinte ne permet que de répondre « pareil ou pas », ce qui
     * est exactement la question posée.
     *
     * ## Ce qu'elle couvre, et pourquoi tout ça
     *
     * Le fournisseur, les identifiants, la phrase secrète **et le profil actif**.
     *
     * Deux appareils sur le même bucket mais avec des phrases différentes ne se
     * lisent pas davantage que deux comptes distincts : les données sont
     * chiffrées avec elle. Les confondre ferait écrire le téléviseur dans un
     * fichier que le téléphone ne saura jamais déchiffrer.
     *
     * Le **profil** pour la même raison, un cran plus bas : chaque profil a ses
     * propres magasins, si bien qu'un téléviseur posé sur « Enfants » qui reçoit
     * une diffusion du profil « Jibay » rangerait la reprise dans le mauvais.
     *
     * Les identifiants de profil sont tirés **localement** : le « Jibay » d'un
     * téléphone et celui d'un téléviseur n'ont aucune raison de coïncider, et
     * seul le profil d'origine est commun par construction. L'empreinte est donc
     * volontairement **stricte plutôt que juste** — elle rapproche ce qu'elle
     * peut prouver, et refuse le reste. Deux profils nommés pareil sur deux
     * appareils ne se reconnaîtront pas, et le téléviseur n'enregistrera rien :
     * ce n'est pas une perte, puisque le téléphone tient déjà le compte et le
     * rattrape de lui-même.
     */
    suspend fun syncFingerprint(): String {
        val active = provider.first()
        if (active == SyncProvider.NONE) return ""
        val creds = credentials.first()
        val material = buildString {
            append(active.name)
            // `toSortedMap()` n'existe que sur la JVM. Trier les entrées par
            // clé donne le **même ordre** — l'ordre naturel des chaînes dans
            // les deux cas — donc la même empreinte. Ce point n'est pas
            // anodin : l'empreinte décide si un appareil a le droit
            // d'enregistrer ce qu'on lui diffuse, et un ordre différent
            // l'invaliderait silencieusement à chaque synchro.
            creds.entries.sortedBy { it.key }.forEach { (k, v) ->
                append('\u0000').append(k).append('=').append(v)
            }
            append('\u0000').append(passphrase.first())
            append('\u0000').append(fr.moovie.tv.data.store.ActiveProfile.id)
        }
        return material.encodeToByteArray()
            .fold(0L) { acc, b -> acc * 31 + b }
            .toULong()
            .toString(16)
            .padStart(16, '0')
    }

    /** Millisecondes epoch de la dernière synchro réussie. 0 = jamais. */
    val lastSyncAt: Flow<Long> = store.data.map { it[LAST_SYNC] ?: 0L }

    /**
     * Ce qui a fait échouer la dernière synchro **de fond**, ou null.
     *
     * Les synchros de fond sont silencieuses — une panne de réseau n'a rien à
     * dire. Mais silencieuses ne veut pas dire invisibles : sans cette trace,
     * une clé fausse laisserait l'app ne rien synchroniser pendant des semaines
     * sans que personne ne puisse le constater. La forme est
     * `CATÉGORIE|détail`, décodée par l'écran.
     */
    val lastFailure: Flow<String?> = store.data.map { it[LAST_FAILURE] }

    suspend fun recordFailure(failure: SyncFailure, detail: String?) {
        store.edit { it[LAST_FAILURE] = listOfNotNull(failure.name, detail).joinToString("|") }
    }

    /**
     * Écart mesuré avec l'horloge du serveur, à ajouter à nos horodatages.
     *
     * Voir [SyncReport.clockOffset] : c'est ce qui rend la dérive d'horloge
     * inoffensive sans exiger que chaque appareil soit à l'heure.
     */
    val clockOffset: Flow<Long> = store.data.map { it[CLOCK_OFFSET] ?: 0L }

    /**
     * Identité stable de l'appareil, forgée au premier besoin.
     *
     * Elle nomme le fichier publié, donc elle doit survivre à tout sauf à une
     * réinstallation : changer d'identifiant abandonnerait l'ancien fichier sur
     * le dépôt, où il continuerait d'être lu par les autres comme s'il venait
     * d'un appareil de plus.
     */
    suspend fun deviceId(): String {
        store.data.first()[DEVICE_ID]?.takeIf { it.isNotBlank() }?.let { return it }
        val fresh = genererUuid().take(12)
        store.edit { it[DEVICE_ID] = fresh }
        return fresh
    }

    suspend fun setProvider(provider: SyncProvider) {
        store.edit { it[PROVIDER] = provider.name }
    }

    suspend fun setCredentials(values: Map<String, String>) {
        store.edit { it[CREDENTIALS] = json.encodeToString(values) }
    }

    suspend fun recordSync(at: Long, clockOffset: Long) {
        store.edit {
            it[LAST_SYNC] = at
            it[CLOCK_OFFSET] = clockOffset
            // Une réussite efface la panne précédente : laisser une vieille
            // erreur à l'écran alors que tout remarche est pire que se taire.
            it.remove(LAST_FAILURE)
        }
    }

    /**
     * Phrase de passe du chiffrement. Vide = les fichiers partent en clair.
     *
     * Elle n'est pas un identifiant du fournisseur : elle vaut pour tous, d'où
     * sa place ici et non dans un descripteur.
     */
    val passphrase: Flow<String> = store.data.map { it[PASSPHRASE].orEmpty() }

    suspend fun setPassphrase(value: String) {
        store.edit { it[PASSPHRASE] = value }
    }

    /**
     * Ouvre le dépôt configuré, ou null si la synchro est éteinte ou incomplète.
     *
     * Le chiffrement s'ajoute ici, en enveloppant : c'est le seul endroit qui
     * connaisse à la fois le fournisseur choisi et la phrase de passe, et
     * l'enveloppe garde le moteur et les adaptateurs à l'écart du sujet.
     */
    suspend fun openStore(): SyncStore? {
        val active = provider.first()
        if (active == SyncProvider.NONE) return null
        val store = SyncProviders.open(active, credentials.first()) ?: return null
        val secret = passphrase.first()
        return if (secret.isBlank()) store else EncryptedSyncStore(store, secret, ::writeSalt)
    }

    /**
     * Sel d'écriture du chiffrement, propre à l'installation, forgé au premier
     * besoin comme [deviceId].
     *
     * Il permet de garder la clé dérivée en cache d'une publication à l'autre :
     * voir [EncryptedSyncStore]. Il n'a rien de secret - il voyage en clair en
     * tête de chaque fichier - et le perdre ne coûte qu'une dérivation.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun writeSalt(): ByteArray {
        store.data.first()[WRITE_SALT]
            ?.let { runCatching { Base64.decode(it) }.getOrNull() }
            ?.takeIf { it.size == EncryptedSyncStore.SALT_BYTES }
            ?.let { return it }
        val fresh = octetsAleatoires(EncryptedSyncStore.SALT_BYTES)
        store.edit { it[WRITE_SALT] = Base64.encode(fresh) }
        return fresh
    }

    private companion object {
        val PROVIDER = stringPreferencesKey("provider")
        val CREDENTIALS = stringPreferencesKey("credentials")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val LAST_SYNC = longPreferencesKey("last_sync_at")
        val CLOCK_OFFSET = longPreferencesKey("clock_offset")
        val LAST_FAILURE = stringPreferencesKey("last_failure")
        val PASSPHRASE = stringPreferencesKey("passphrase")
        val WRITE_SALT = stringPreferencesKey("write_salt")
    }
}
