package fr.moovie.tv.data.sync

import fr.moovie.tv.shared.chiffrerAesGcm
import fr.moovie.tv.shared.dechiffrerAesGcm
import fr.moovie.tv.shared.deriverCleAes
import fr.moovie.tv.shared.octetsAleatoires
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class EncryptedSyncStoreTest {

    /** Dépôt en mémoire : on inspecte ce qui est *réellement* écrit. */
    private class MemoryStore : SyncStore {
        val files = mutableMapOf<String, String>()
        override suspend fun list() = files.keys.map { SyncFile(it, 0) }
        override suspend fun read(name: String) = files[name]
        override suspend fun write(name: String, content: String): Long {
            files[name] = content
            return 1_000
        }
    }

    private val plain = """{"version":2,"profiles":[{"id":"default","watched":["movie:1"]}]}"""

    @Test
    fun `un aller-retour rend le contenu intact`() = runTest {
        val store = MemoryStore()
        val encrypted = EncryptedSyncStore(store, "correct horse battery staple")

        encrypted.write("moovie-sync-pc.json", plain)

        assertEquals(plain, encrypted.read("moovie-sync-pc.json"))
    }

    /** **Le test qui compte** : rien de lisible ne doit atteindre le dépôt. */
    @Test
    fun `le depot ne voit jamais le contenu en clair`() = runTest {
        val store = MemoryStore()

        EncryptedSyncStore(store, "phrase").write("moovie-sync-pc.json", plain)

        val stored = store.files.getValue("moovie-sync-pc.json")
        assertFalse("movie:1" in stored)
        assertFalse("profiles" in stored)
        assertTrue(stored.startsWith("MOOVIE-ENC1:"))
    }

    /**
     * Une mauvaise phrase rend null au lieu de lever : le moteur passe au
     * fichier suivant. Synchroniser avec deux appareils sur trois vaut mieux
     * que pas du tout.
     */
    @Test
    fun `une mauvaise phrase ne fait pas echouer la synchro`() = runTest {
        val store = MemoryStore()
        EncryptedSyncStore(store, "la bonne").write("f.json", plain)

        assertNull(EncryptedSyncStore(store, "la mauvaise").read("f.json"))
    }

    /** Un fichier écrit en clair par un appareil sans phrase est ignoré, pas fatal. */
    @Test
    fun `un fichier en clair est ignore quand on chiffre`() = runTest {
        val store = MemoryStore()
        store.files["ancien.json"] = plain

        assertNull(EncryptedSyncStore(store, "phrase").read("ancien.json"))
    }

    /**
     * Deux écritures du même contenu ne doivent pas produire le même chiffré :
     * le sel est désormais fixe par appareil, mais le vecteur d'initialisation
     * est tiré à chaque fois. Sinon on révélerait qu'il ne s'est rien passé
     * entre deux synchros.
     */
    @Test
    fun `deux ecritures identiques donnent deux chiffres differents`() = runTest {
        val store = MemoryStore()
        val encrypted = EncryptedSyncStore(store, "phrase")

        encrypted.write("a.json", plain)
        val first = store.files.getValue("a.json")
        encrypted.write("a.json", plain)

        assertFalse(first == store.files.getValue("a.json"))
    }

    /** Le listage reste en clair : chiffrer les noms empêcherait de lister. */
    @Test
    fun `les noms de fichiers restent lisibles`() = runTest {
        val store = MemoryStore()
        val encrypted = EncryptedSyncStore(store, "phrase")

        encrypted.write("moovie-sync-pc.json", plain)

        assertEquals(listOf("moovie-sync-pc.json"), encrypted.list().map { it.name })
    }

    /**
     * **Les fichiers déjà sur le dépôt restent lisibles.** L'ancienne version
     * tirait un sel neuf à chaque écriture ; le fichier est reconstruit ici
     * exactement comme elle l'écrivait (`MOOVIE-ENC1:` + base64 de
     * `sel || iv || chiffré || tag`, PBKDF2 à 210 000 itérations).
     */
    @Test
    fun `un fichier chiffre a l ancien format se relit`() = runTest {
        val store = MemoryStore()
        val phrase = "ancien format"
        val salt = octetsAleatoires(16)
        val key = deriverCleAes(phrase, salt, 210_000, 256)
        store.files["vieux.json"] =
            "MOOVIE-ENC1:" + Base64.encode(salt + chiffrerAesGcm(key, plain.encodeToByteArray()))

        assertEquals(plain, EncryptedSyncStore(store, phrase).read("vieux.json"))
    }

    /**
     * Et l'inverse : ce qu'on écrit maintenant garde l'enveloppe d'avant, sel
     * de l'appareil en tête. Un appareil resté sur l'ancienne version, qui lit
     * le sel dans le fichier, le relit sans rien savoir du changement.
     */
    @Test
    fun `l enveloppe ecrite reste sel iv corps`() = runTest {
        val store = MemoryStore()
        val phrase = "enveloppe"
        val salt = ByteArray(16) { it.toByte() }

        EncryptedSyncStore(store, phrase, writeSalt = { salt }).write("f.json", plain)

        val blob = Base64.decode(store.files.getValue("f.json").removePrefix("MOOVIE-ENC1:"))
        assertTrue(blob.copyOfRange(0, 16).contentEquals(salt))
        val key = deriverCleAes(phrase, salt, 210_000, 256)
        assertEquals(plain, dechiffrerAesGcm(key, blob.copyOfRange(16, blob.size)).decodeToString())
    }

    /**
     * **Une seule dérivation par appareil, pas une par écriture.** C'est tout
     * l'objet du sel persistant : avant lui, chaque publication refaisait
     * PBKDF2, et la TV gelait à chaque fin de lecture.
     */
    @Test
    fun `ecrire plusieurs fois ne derive la cle qu une fois`() = runTest {
        EncryptedSyncStore.clearKeyCache()
        val store = MemoryStore()
        var derivations = 0
        val salt = octetsAleatoires(16)
        val encrypted = EncryptedSyncStore(
            store,
            "compteur de derivations",
            writeSalt = { salt },
            derive = { p, s, i, b -> derivations++; deriverCleAes(p, s, i, b) },
        )

        repeat(5) { encrypted.write("moi.json", plain) }
        assertEquals(1, derivations)

        // Relire son propre fichier retombe aussi sur la clé en cache.
        assertEquals(plain, encrypted.read("moi.json"))
        assertEquals(1, derivations)
    }

    /** Le cache ne grossit plus sans limite, un fichier à sel aléatoire après l'autre. */
    @Test
    fun `le cache de cles est borne`() = runTest {
        EncryptedSyncStore.clearKeyCache()
        val store = MemoryStore()
        // Dérivation factice : seule la taille du cache est en jeu, pas PBKDF2.
        val fake: suspend (String, ByteArray, Int, Int) -> ByteArray = { _, s, _, _ -> s + s }

        repeat(EncryptedSyncStore.MAX_KEYS + 10) {
            EncryptedSyncStore(store, "borne", writeSalt = { octetsAleatoires(16) }, derive = fake)
                .write("f$it.json", plain)
        }

        assertEquals(EncryptedSyncStore.MAX_KEYS, EncryptedSyncStore.cachedKeyCount())
        EncryptedSyncStore.clearKeyCache()
    }
}
