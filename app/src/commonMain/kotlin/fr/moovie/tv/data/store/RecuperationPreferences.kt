package fr.moovie.tv.data.store

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import fr.moovie.tv.shared.dispatcherEs
import fr.moovie.tv.shared.systemeFichiers
import kotlinx.datetime.Clock
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import okio.Buffer
import okio.FileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import okio.Path
import okio.Path.Companion.toPath

/**
 * Fabrique du gestionnaire DataStore : le commun d'androidx le déclare `expect`
 * sans constructeur visible, chaque cible le construit donc elle-même.
 */
internal expect fun gestionnaireCorruption(
    produire: (CorruptionException) -> Preferences,
): ReplaceFileCorruptionHandler<Preferences>

/** Nombre maximal de copies `.corrompu-*` gardées par magasin. */
private const val COPIES_GARDEES = 3

/** Au-delà, on met le fichier de côté sans le charger : la perte est préférable à un tas saturé. */
private const val TAILLE_MAX_RECUPERATION = 16L * 1024 * 1024

/**
 * Crée un magasin sur [chemin] avec le gestionnaire de corruption de l'app.
 *
 * Sans lui, un fichier abîmé lève `CorruptionException` à la première lecture
 * et l'app replante à chaque lancement. Cas réel : un fichier dont la fin
 * (à partir d'un multiple de 4 Kio) était remplie de zéros, alors que tout ce
 * qui précédait était intact.
 *
 * Le gestionnaire ne lève jamais : voir [recupererPreferences].
 */
internal fun creerMagasinPreferences(
    name: String,
    scope: CoroutineScope? = null,
    chemin: () -> String,
): DataStore<Preferences> =
    PreferenceDataStoreFactory.createWithPath(
        scope = scope ?: CoroutineScope(dispatcherEs + SupervisorJob()),
        corruptionHandler = gestionnaireCorruption { _ ->
            recupererPreferences(name, chemin)
        },
        produceFile = { chemin().toPath() },
    )

/**
 * Récupère ce qui reste lisible du fichier [chemin] abîmé. **Ne lève jamais**
 * (hors annulation de coroutine) : une app qui ne s'ouvre plus est pire qu'une
 * perte, et la synchro ramène les données.
 *
 * Ordre :
 * 1. le fichier est mis de côté **sans être chargé** : déplacement atomique vers
 *    `<fichier>.corrompu-<horodatage>`, sinon copie fichier à fichier (écrite
 *    d'abord vers un `.tmp` puis renommée, pour qu'une copie interrompue ne
 *    compte jamais comme une copie) ;
 * 2. on lit et on récupère depuis cette copie (ou depuis l'original si la mise
 *    de côté a échoué) ;
 * 3. si la mise de côté et la lecture échouent toutes deux, ou si le fichier
 *    dépasse [TAILLE_MAX_RECUPERATION], on renvoie un magasin vide et on journalise.
 *
 * On garde le plus long préfixe d'entrées complètes et décodables. Ce qui suit la
 * première entrée malformée est perdu : voir [decouperEntrees].
 */
internal fun recupererPreferences(
    name: String,
    chemin: String,
    fs: FileSystem = systemeFichiers,
): Preferences = recupererPreferences(name, { chemin }, fs)

/**
 * Variante qui évalue [chemin] **dans** la garde : une exception levée par le
 * calcul du chemin est avalée comme les autres.
 */
internal fun recupererPreferences(
    name: String,
    chemin: () -> String,
    fs: FileSystem = systemeFichiers,
): Preferences = try {
    recuperer(name, chemin().toPath(), fs)
} catch (e: Throwable) {
    if (e is CancellationException) throw e
    println("[magasin] $name : récupération impossible (${e::class.simpleName}), magasin remis à zéro")
    emptyPreferences()
}

private fun recuperer(name: String, source: Path, fs: FileSystem): Preferences {
    val taille = try {
        fs.metadataOrNull(source)?.size
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        null
    }
    val cote = mettreDeCote(source, fs)
    if (taille != null && taille > TAILLE_MAX_RECUPERATION) {
        println("[magasin] $name abîmé et trop gros ($taille octets) : magasin remis à zéro")
        return emptyPreferences()
    }
    // Taille inconnue (métadonnées illisibles) : la lecture reste bornée au plafond.
    val octets = try {
        lireBorne(cote ?: source, fs) ?: run {
            println("[magasin] $name abîmé et trop gros (taille inconnue, plus de $TAILLE_MAX_RECUPERATION octets) : magasin remis à zéro")
            return emptyPreferences()
        }
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        println("[magasin] $name illisible (${e::class.simpleName}), mise de côté ${if (cote != null) "faite" else "impossible"} : magasin remis à zéro")
        return emptyPreferences()
    }
    if (cote == null) println("[magasin] $name : mise de côté impossible, récupération depuis l'original")
    val entrees = decouperEntrees(octets)
    val (gardees, prefs) = plusLongPrefixeDecodable(octets, entrees)
    if (gardees == 0) {
        println("[magasin] $name abîmé : aucune entrée récupérable, magasin remis à zéro")
    } else {
        println("[magasin] $name abîmé : $gardees entrées récupérées sur ${entrees.size} lisibles")
    }
    if (cote != null) reecrire(source, prefs, fs)
    return prefs
}

/**
 * Lit [chemin] en flux, sans jamais dépasser [TAILLE_MAX_RECUPERATION] octets en
 * mémoire (à un bloc près). Renvoie null si le fichier est plus gros que le plafond.
 */
private fun lireBorne(chemin: Path, fs: FileSystem): ByteArray? = fs.read(chemin) {
    val tampon = Buffer()
    while (tampon.size <= TAILLE_MAX_RECUPERATION) {
        if (read(tampon, 64L * 1024) == -1L) return@read tampon.readByteArray()
    }
    null
}

private fun fichierReecriture(source: Path) = source.parent!!.div(source.name + ".recupere" + SUFFIXE_TMP)

/**
 * Remet les préférences récupérées à la place du fichier mis de côté (via un `.tmp`
 * renommé). Sans cela, un second gestionnaire ne trouverait plus de fichier. Échec ignoré.
 */
private fun reecrire(source: Path, prefs: Preferences, fs: FileSystem) {
    val tmp = fichierReecriture(source)
    ignorerSaufAnnulation {
        try {
            val tampon = Buffer()
            sansSuspension { PreferencesSerializer.writeTo(prefs, tampon) }
            fs.write(tmp) { writeAll(tampon) }
            fs.atomicMove(tmp, source)
        } catch (e: Throwable) {
            try { fs.delete(tmp) } catch (_: Throwable) {}
            throw e
        }
    }
}

/**
 * Bornes `[début, fin]` (incluses) des entrées top-level complètes, dans
 * l'ordre. S'arrête à la première entrée tronquée ou malformée : octet de
 * champ différent de 0x0a, longueur nulle ou absurde, entrée qui déborde, ou
 * entrée qui touche une zone de zéros finale d'au moins 8 octets (en deçà, la
 * zone n'est pas tenue pour de la corruption et l'entrée est gardée).
 *
 * **On ne resynchronise pas** sur les entrées suivantes. Une entrée lue hors
 * cadre pourrait ressembler à une entrée valide et réintroduire une valeur
 * fausse : on préfère perdre la suite à la rendre silencieusement fausse.
 * Testé par `entreeMalformeeAuMilieuGardeLePrefixe`.
 */
private fun decouperEntrees(octets: ByteArray): List<IntRange> {
    val entrees = mutableListOf<IntRange>()
    // Début de la zone de zéros finale : une entrée qui la touche a été
    // écrasée en cours de route et son contenu ne vaut rien, même si sa
    // longueur annoncée « tient » et que le décodage passerait.
    //
    // Seuil de 8 octets : un fichier sain peut légitimement finir par quelques
    // 0x00 (booléen faux, par exemple). Une zone plus courte n'est donc pas
    // tenue pour de la corruption, et une entrée qui la chevauche est gardée :
    // ses derniers octets valent 0 au lieu de la valeur d'origine. C'est le
    // compromis assumé, plutôt que de jeter une entrée saine pour quelques
    // zéros. Testé par `zerosFinauxCourtsGardesTelQuels`.
    var zeros = octets.size
    while (zeros > 0 && octets[zeros - 1] == 0.toByte()) zeros--
    val zoneZeros = if (octets.size - zeros >= 8) zeros else octets.size
    var pos = 0
    while (pos < octets.size) {
        if (octets[pos] != 0x0a.toByte()) break
        var p = pos + 1
        var longueur = 0L
        var decalage = 0
        var fini = false
        while (p < octets.size && decalage <= 28) {
            val b = octets[p++].toInt() and 0xff
            longueur = longueur or ((b and 0x7f).toLong() shl decalage)
            decalage += 7
            if (b and 0x80 == 0) {
                fini = true
                break
            }
        }
        if (!fini || longueur <= 0 || p + longueur > octets.size) break
        val fin = (p + longueur).toInt()
        // Une entrée commence par la clé (champ 1, longueur délimitée) : sinon
        // on est déjà dans du bruit.
        if (octets[p] != 0x0a.toByte() || fin > zoneZeros) break
        entrees += pos until fin
        pos = fin
    }
    return entrees
}

/**
 * Plus long préfixe de [entrees] qui forme un fichier valide, avec ses préférences.
 *
 * Décodable(k) (les k premières entrées se décodent) est monotone : si k l'est,
 * tout préfixe plus court aussi. Une recherche dichotomique suffit donc, au lieu
 * de décoder chaque préfixe en reculant : chaque décodage recopie le préfixe, et
 * une seule entrée mauvaise au milieu coûtait sinon O(N x taille).
 * Le plancher est 0 entrée (magasin vide), qui décode toujours.
 */
private fun plusLongPrefixeDecodable(
    octets: ByteArray,
    entrees: List<IntRange>,
): Pair<Int, Preferences> {
    var bas = 0
    var prefs: Preferences = emptyPreferences()
    var haut = entrees.size
    while (bas < haut) {
        val milieu = (bas + haut + 1) / 2
        val essai = decoder(octets, entrees[milieu - 1].last)
        if (essai != null) {
            bas = milieu
            prefs = essai
        } else {
            haut = milieu - 1
        }
    }
    return bas to prefs
}

/**
 * Décode `octets[0..=derniere]`, ou null si ce préfixe n'est pas un fichier valide.
 * L'annulation est relancée ; toute autre erreur, `Error` comprise, signifie
 * « non décodable ».
 */
private fun decoder(octets: ByteArray, derniere: Int): Preferences? = try {
    val tampon = Buffer().write(octets, 0, derniere + 1)
    sansSuspension { PreferencesSerializer.readFrom(tampon) }
} catch (e: Throwable) {
    if (e is CancellationException) throw e
    null
}

private fun prefixeCopie(source: Path) = "${source.name}.corrompu-"

private const val SUFFIXE_TMP = ".tmp"

/** Copies `.corrompu-*` complètes de [source], dans son dossier (les `.tmp` en cours n'en sont pas). */
private fun copiesDe(source: Path, fs: FileSystem): List<Path> =
    fs.listOrNull(source.parent!!).orEmpty()
        .filter { it.name.startsWith(prefixeCopie(source)) && !it.name.endsWith(SUFFIXE_TMP) }

/**
 * Met [source] de côté sans la charger : déplacement atomique, sinon copie
 * fichier à fichier via un `.tmp` renommé. Renvoie la copie, ou null si tout a échoué.
 */
private fun mettreDeCote(source: Path, fs: FileSystem): Path? {
    val dest = source.parent!!.div("${prefixeCopie(source)}${Clock.System.now().toEpochMilliseconds()}")
    val tmp = dest.parent!!.div(dest.name + SUFFIXE_TMP)
    var fait = false
    try {
        fs.atomicMove(source, dest)
        fait = true
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        try {
            fs.copy(source, tmp)
            fs.atomicMove(tmp, dest)
            fait = true
        } catch (e2: Throwable) {
            if (e2 is CancellationException) throw e2
        } finally {
            if (!fait) try { fs.delete(tmp) } catch (_: Throwable) {}
        }
    }
    if (!fait) return null
    elaguerCopies(source, dest, fs)
    return dest
}

/** Ne garde que les [COPIES_GARDEES] plus récentes ; [recente] n'est jamais supprimée. Échec ignoré. */
private fun elaguerCopies(source: Path, recente: Path, fs: FileSystem) {
    val prefixe = prefixeCopie(source)
    ignorerSaufAnnulation {
        copiesDe(source, fs)
            .filter { it != recente }
            .sortedBy { it.name.removePrefix(prefixe).toLongOrNull() ?: 0L }
            .dropLast(COPIES_GARDEES - 1)
            .forEach { fs.delete(it) }
    }
}

/**
 * Supprime les copies `.corrompu-*` de [chemin] (y compris un `.tmp` de copie
 * partielle orphelin) et le `.recupere.tmp` d'une réécriture interrompue, à la
 * suppression d'un profil : elles contiennent des données personnelles. Le fichier
 * vivant n'est jamais touché, il ne porte pas ce suffixe. Échec ignoré.
 */
internal fun supprimerCopiesCorrompues(chemin: String, fs: FileSystem = systemeFichiers) {
    val source = chemin.toPath()
    ignorerSaufAnnulation {
        val reecriture = fichierReecriture(source).name
        fs.listOrNull(source.parent!!).orEmpty()
            .filter { it.name.startsWith(prefixeCopie(source)) || it.name == reecriture }
            .forEach { fs.delete(it) }
    }
}

/** Exécute [bloc] en avalant les erreurs, sauf l'annulation de coroutine. */
private inline fun ignorerSaufAnnulation(bloc: () -> Unit) {
    try {
        bloc()
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
    }
}

/**
 * Exécute un `suspend` qui ne suspend jamais, depuis un contexte qui ne l'est pas.
 *
 * Le gestionnaire de DataStore n'est pas `suspend`, alors que
 * `PreferencesSerializer.readFrom` l'est, sans rien attendre : il lit un tampon
 * mémoire. Si jamais il suspendait, on lève plutôt que d'attendre à l'aveugle.
 */
private fun <T> sansSuspension(bloc: suspend () -> T): T {
    var resultat: Result<T>? = null
    bloc.startCoroutine(Continuation(EmptyCoroutineContext) { resultat = it })
    return (resultat ?: error("le décodage a suspendu")).getOrThrow()
}
