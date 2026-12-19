package fr.moovie.tv.data.store

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.core.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import okio.Buffer
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Source

class RecuperationPreferencesTest {

    private lateinit var dossier: File
    private lateinit var fichier: File

    @BeforeTest
    fun prepare() {
        dossier = File.createTempFile("moovie-reco", "").also { it.delete(); it.mkdirs() }
        fichier = File(dossier, "test.preferences_pb")
    }

    @AfterTest
    fun nettoie() {
        fermer()
        dossier.deleteRecursively()
    }

    private val scopes = mutableListOf<CoroutineScope>()

    /** Un magasin sur [fichier] ; DataStore interdit deux instances vivantes, d'où [fermer]. */
    private fun ouvrir(chemin: File = fichier): DataStore<Preferences> {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        scopes += scope
        return creerMagasinPreferences("test", scope) { chemin.absolutePath }
    }

    private fun fermer() {
        runBlocking { scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() } }
        scopes.clear()
    }

    private fun ecrire200() = runBlocking {
        ouvrir().edit { p ->
            for (i in 0 until 200) {
                when (i % 5) {
                    0 -> p[stringPreferencesKey("s$i")] = "valeur-$i-".repeat(12)
                    1 -> p[longPreferencesKey("l$i")] = i * 1_000_000_007L
                    2 -> p[intPreferencesKey("i$i")] = i
                    3 -> p[booleanPreferencesKey("b$i")] = i % 2 == 0
                    else -> p[stringSetPreferencesKey("e$i")] = setOf("a$i".repeat(8), "b$i".repeat(8))
                }
            }
        }
        fermer()
    }

    private fun lire(): Map<String, Any> = runBlocking {
        // Nouveau magasin sur le même fichier : l'ancien est jeté avec son scope.
        ouvrir().data.first().asMap().mapKeys { it.key.name }
    }.also { fermer() }

    private fun copies() = dossier.listFiles { f -> ".corrompu-" in f.name }.orEmpty()

    @Test
    fun finAZeroRendLesEntreesEntieresAvantLaZone() {
        ecrire200()
        val complet = fichier.readBytes()
        assertTrue(complet.size > 4096)
        val abime = complet.copyOf().also { for (i in 4096 until it.size) it[i] = 0 }
        fichier.writeBytes(abime)
        val lues = lire()
        assertTrue(lues.isNotEmpty() && lues.size < 200, "entrées : ${lues.size}, fichier ${complet.size}")
        // Chaque entrée gardée a sa valeur d'origine.
        val origine = File(dossier, "o.preferences_pb").also { it.writeBytes(complet) }
        val attendu = runBlocking {
            ouvrir(origine).data.first().asMap().mapKeys { it.key.name }
        }
        fermer()
        lues.forEach { (k, v) -> assertEquals(attendu[k], v) }
    }

    @Test
    fun fichierToutAZeroOuAleatoireDonneUnMagasinVide() {
        fichier.writeBytes(ByteArray(5000))
        assertTrue(lire().isEmpty())
        fichier.writeBytes(Random(42).nextBytes(3000).also { it[0] = 0x7f })
        assertTrue(lire().isEmpty())
    }

    @Test
    fun fichierTronqueAuMilieuDUneEntreeRecupereLePrefixe() {
        ecrire200()
        val complet = fichier.readBytes()
        fichier.writeBytes(complet.copyOf(complet.size - 3))
        val lues = lire()
        assertTrue(lues.size in 150..199, "entrées : ${lues.size}")
    }

    @Test
    fun uneCopieCorrompuEstCreee() {
        ecrire200()
        val complet = fichier.readBytes()
        val abime = complet.copyOf().also { for (i in 4096 until it.size) it[i] = 0 }
        fichier.writeBytes(abime)
        lire()
        val c = copies()
        assertEquals(1, c.size)
        assertTrue(c[0].readBytes().contentEquals(abime))
    }

    @Test
    fun ecritureEtRelectureApresRecuperation() {
        ecrire200()
        val complet = fichier.readBytes()
        fichier.writeBytes(complet.copyOf().also { for (i in 4096 until it.size) it[i] = 0 })
        val cle = stringPreferencesKey("nouveau")
        val store = ouvrir()
        runBlocking { store.edit { it[cle] = "ok" } }
        val relu: Preferences = runBlocking { store.data.first() }
        assertEquals("ok", relu[cle])
        // Le fichier réécrit est sain : une nouvelle ouverture ne crée pas de copie.
        fermer()
        val avant = copies().size
        assertEquals("ok", lire()["nouveau"])
        assertEquals(avant, copies().size)
    }

    @Test
    fun fichierSainResteIntactSansCopie() {
        ecrire200()
        val avant = fichier.readBytes()
        assertEquals(200, lire().size)
        assertTrue(avant.contentEquals(fichier.readBytes()))
        assertEquals(0, copies().size)
    }

    // ---- Cas limites : la récupération ne doit jamais lever ----

    /** Octets bruts, pour fabriquer des fichiers mal formés à la main. */
    private fun octets(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** Octets sérialisés d'un jeu de préférences, tels que DataStore les écrit. */
    private fun octetsDe(prefs: Preferences): ByteArray = runBlocking {
        val tampon = Buffer()
        PreferencesSerializer.writeTo(prefs, tampon)
        tampon.readByteArray()
    }

    private fun entreeSeule(cle: String): ByteArray =
        octetsDe(mutablePreferencesOf().also { it[stringPreferencesKey(cle)] = "v-$cle" })

    /** Lit le fichier de test par la voie de récupération, sans passer par DataStore. */
    private fun recuperer(): Map<String, Any> =
        recupererPreferences("test", fichier.absolutePath).asMap().mapKeys { it.key.name }

    @Test
    fun fichierDeZeroOctetDonneUnMagasinVide() {
        fichier.writeBytes(octets())
        assertTrue(recuperer().isEmpty())
    }

    @Test
    fun varintSansFinNeLeveRien() {
        fichier.writeBytes(octets(0x0a, 0x80, 0x80, 0x80, 0x80, 0x80))
        assertTrue(recuperer().isEmpty())
        ecrire200()
        val complet = fichier.readBytes()
        fichier.writeBytes(complet + octets(0x0a, 0x80, 0x80, 0x80, 0x80, 0x80))
        assertEquals(200, recuperer().size)
    }

    @Test
    fun longueurNulleOuEnormeNeLeveRien() {
        ecrire200()
        val complet = fichier.readBytes()
        // Longueur nulle, puis 2^34 (varint à cinq octets) : bien au-delà de la fin du fichier.
        fichier.writeBytes(complet + octets(0x0a, 0x00))
        assertEquals(200, recuperer().size)
        fichier.writeBytes(complet + octets(0x0a, 0x80, 0x80, 0x80, 0x80, 0x40))
        assertEquals(200, recuperer().size)
        fichier.writeBytes(octets(0x0a, 0x00))
        assertTrue(recuperer().isEmpty())
        fichier.writeBytes(octets(0x0a, 0x80, 0x80, 0x80, 0x80, 0x40))
        assertTrue(recuperer().isEmpty())
    }

    @Test
    fun entreeMalformeeAuMilieuGardeLePrefixe() {
        // Cadrage valide (longueur 2, octet 0x0a) mais contenu tronqué : le décodage
        // échoue. Les entrées suivantes, valides, ne sont pas récupérées : pas de resynchronisation.
        val prefixe = entreeSeule("k1")
        val malformee = octets(0x0a, 0x02, 0x0a, 0x09)
        fichier.writeBytes(prefixe + malformee + entreeSeule("k3") + entreeSeule("k4"))
        assertEquals(setOf("k1"), recuperer().keys)
    }

    @Test
    fun zerosFinauxCourtsGardesTelQuels() {
        // Sous le seuil de 8 octets, la zone de zéros n'est pas tenue pour de la corruption :
        // aucune entrée n'est écartée (la dernière peut garder des zéros à la place de sa valeur).
        ecrire200()
        val complet = fichier.readBytes()
        fichier.writeBytes(complet.copyOf().also { for (i in it.size - 5 until it.size) it[i] = 0 })
        assertEquals(200, recuperer().size)
        // À partir de 8 octets, la dernière entrée, qui touche la zone, est écartée.
        fichier.writeBytes(complet.copyOf().also { for (i in it.size - 8 until it.size) it[i] = 0 })
        assertEquals(199, recuperer().size)
    }

    @Test
    fun fichierDUnMegaOctetNeLeveRien() {
        val gros = mutablePreferencesOf().also {
            for (i in 0 until 20_000) it[stringPreferencesKey("cle$i")] = "valeur-$i-".repeat(3)
        }
        val octets = octetsDe(gros)
        assertTrue(octets.size >= 900_000, "taille : ${octets.size}")
        fichier.writeBytes(octets.copyOf().also { for (i in it.size - 4096 until it.size) it[i] = 0 })
        val lues = recuperer()
        assertTrue(lues.isNotEmpty() && lues.size < 20_000, "entrées : ${lues.size}")
        assertEquals("valeur-0-valeur-0-valeur-0-", lues["cle0"])
    }

    /** Système de fichiers dont on choisit ce qui échoue. */
    private class FsCapricieux(
        val refuseDeplacement: Boolean = false,
        val refuseCopie: Boolean = false,
        val refuseLecture: Boolean = false,
        val copiePartielle: Boolean = false,
        val refuseMetadonnees: Boolean = false,
    ) : ForwardingFileSystem(FileSystem.SYSTEM) {
        override fun metadataOrNull(path: Path): FileMetadata? {
            if (refuseMetadonnees) throw IOException("métadonnées refusées")
            return super.metadataOrNull(path)
        }

        override fun atomicMove(source: Path, target: Path) {
            if (refuseDeplacement && !target.name.endsWith(".tmp") && !source.name.endsWith(".tmp")) {
                throw IOException("déplacement refusé")
            }
            super.atomicMove(source, target)
        }

        override fun copy(source: Path, target: Path) {
            if (copiePartielle) {
                FileSystem.SYSTEM.write(target) { write(FileSystem.SYSTEM.read(source) { readByteArray() }.copyOf(10)) }
                throw IOException("copie interrompue")
            }
            if (refuseCopie) throw IOException("copie refusée")
            super.copy(source, target)
        }

        override fun source(file: Path): Source {
            if (refuseLecture) throw IOException("lecture refusée")
            return super.source(file)
        }
    }

    private fun abimer(): ByteArray {
        ecrire200()
        val abime = fichier.readBytes().copyOf().also { for (i in 4096 until it.size) it[i] = 0 }
        fichier.writeBytes(abime)
        return abime
    }

    @Test
    fun lectureEtMiseDeCoteImpossiblesRendentUnMagasinVideSansLever() {
        val abime = abimer()
        val fs = FsCapricieux(refuseDeplacement = true, refuseCopie = true, refuseLecture = true)
        val prefs = recupererPreferences("test", fichier.absolutePath, fs)
        assertTrue(prefs.asMap().isEmpty())
        assertTrue(abime.contentEquals(fichier.readBytes()))
        // Un répertoire à la place du fichier : rien ne marche, rien ne lève.
        val repertoire = File(dossier, "vrai.preferences_pb").also { it.mkdirs() }
        assertTrue(recupererPreferences("test", repertoire.absolutePath).asMap().isEmpty())
    }

    @Test
    fun miseDeCoteImpossibleMaisLectureOkRecupereDepuisLOriginal() {
        abimer()
        val fs = FsCapricieux(refuseDeplacement = true, refuseCopie = true)
        val prefs = recupererPreferences("test", fichier.absolutePath, fs)
        assertTrue(prefs.asMap().isNotEmpty())
        assertEquals(0, copies().size)
        assertTrue(fichier.exists())
    }

    @Test
    fun copieQuiEchoueApresLectureReussieNeLevePas() {
        // Déplacement refusé, repli sur la copie qui échoue aussi : la lecture de l'original réussit.
        abimer()
        val fs = FsCapricieux(refuseDeplacement = true, copiePartielle = true)
        val prefs = recupererPreferences("test", fichier.absolutePath, fs)
        assertTrue(prefs.asMap().isNotEmpty())
    }

    @Test
    fun copieInterrompueNeCompteJamaisCommeCopie() {
        abimer()
        val fs = FsCapricieux(refuseDeplacement = true, copiePartielle = true)
        recupererPreferences("test", fichier.absolutePath, fs)
        // Le fragment `.tmp` est nettoyé et aucune copie « valide » n'existe.
        assertEquals(0, copies().size)
    }

    @Test
    fun fichierAuDessusDuPlafondEstMisDeCoteSansEtreCharge() {
        fichier.writeBytes(ByteArray(16 * 1024 * 1024 + 1) { 1 })
        assertTrue(recupererPreferences("test", fichier.absolutePath).asMap().isEmpty())
        assertEquals(1, copies().size)
    }

    @Test
    fun metadonneesIllisiblesFichierGeantMisDeCoteSansEtreCharge() {
        fichier.writeBytes(ByteArray(16 * 1024 * 1024 + 1) { 1 })
        val fs = FsCapricieux(refuseMetadonnees = true)
        assertTrue(recupererPreferences("test", fichier.absolutePath, fs).asMap().isEmpty())
        assertEquals(1, copies().size)
    }

    @Test
    fun metadonneesIllisiblesPetitFichierEstRecupere() {
        abimer()
        val fs = FsCapricieux(refuseMetadonnees = true)
        assertTrue(recupererPreferences("test", fichier.absolutePath, fs).asMap().isNotEmpty())
        assertEquals(1, copies().size)
    }

    @Test
    fun cheminQuiLeveNeLevePas() {
        assertTrue(recupererPreferences("test", { error("chemin introuvable") }).asMap().isEmpty())
    }

    @Test
    fun elagageGardeToujoursLaCopieLaPlusRecente() {
        val vieilles = (1L..5L).map { File(dossier, "test.preferences_pb.corrompu-$it").also { f -> f.writeBytes(byteArrayOf(1)) } }
        abimer()
        recupererPreferences("test", fichier.absolutePath)
        val restantes = copies().map { it.name }
        assertEquals(3, restantes.size, "$restantes")
        // La copie fraîche (la plus récente) est là, avec les deux plus récentes des anciennes.
        assertTrue(restantes.any { (it.substringAfterLast('-').toLong()) > 1_000_000L })
        assertTrue(vieilles[4].exists() && vieilles[3].exists())
        assertTrue(!vieilles[0].exists())
    }

    @Test
    fun clearProfileStoresSupprimeLesCopiesDuProfil() {
        val chemin = { nom: String -> File(dossier, "$nom.preferences_pb").absolutePath }
        val nom = profileStoreName(STORE_WATCH, "p2")
        val autre = File(dossier, "moovie_watch.preferences_pb.corrompu-1").also { it.writeBytes(byteArrayOf(1)) }
        File(dossier, "$nom.preferences_pb.corrompu-1").writeBytes(byteArrayOf(1))
        File(dossier, "$nom.preferences_pb.corrompu-2.tmp").writeBytes(byteArrayOf(1))
        runBlocking {
            viderMagasinsProfil(
                "p2",
                magasin = { n -> ouvrir(File(chemin(n))) },
                chemin = chemin,
                fichiersReels = true,
            )
        }
        fermer()
        assertEquals(listOf(autre.name), copies().map { it.name })
        // Profil d'origine : rien n'est touché.
        runBlocking { viderMagasinsProfil(DEFAULT_PROFILE_ID, { error("non") }, chemin, true) }
    }

    @Test
    fun supprimerLesCopiesLaisseLeFichierVivant() {
        ecrire200()
        fichier.writeBytes(fichier.readBytes().copyOf().also { for (i in 4096 until it.size) it[i] = 0 })
        lire()
        assertEquals(1, copies().size)
        val partielle = File(dossier, "test.preferences_pb.corrompu-2.tmp").also { it.writeBytes(byteArrayOf(1)) }
        val reecriture = File(dossier, "test.preferences_pb.recupere.tmp").also { it.writeBytes(byteArrayOf(1)) }
        // Un autre magasin du dossier n'est pas concerné.
        val autre = File(dossier, "autre.preferences_pb.recupere.tmp").also { it.writeBytes(byteArrayOf(1)) }
        supprimerCopiesCorrompues(fichier.absolutePath)
        assertEquals(0, copies().size)
        assertTrue(!partielle.exists() && !reecriture.exists())
        assertTrue(autre.exists())
        assertTrue(fichier.exists())
    }
}
