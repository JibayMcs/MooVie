package fr.moovie.tv.data.download

import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import kotlinx.coroutines.CancellationException
import fr.moovie.tv.shared.enCheminUri
import fr.moovie.tv.shared.maintenantMs
import fr.moovie.tv.shared.espaceLibre
import fr.moovie.tv.shared.systemeFichiers
import okio.Path

/**
 * Port de récupération d'octets.
 *
 * Distinct de `HttpGateway`, qui rend du texte : un segment est binaire et se
 * compte en mégaoctets, il doit aller au fichier sans passer par une `String`.
 * Étroit exprès — le moteur s'éprouve alors avec un faux qui écrit des octets
 * fabriqués, sans réseau ni hébergeur.
 */
// Interface ordinaire et non `fun interface` : la conversion SAM interdit les
// valeurs par défaut, et le rappel de progression en a une — la plupart des
// appels (playlists, segments) n'ont rien à raconter. Aucune lambda n'était
// convertie de toute façon, les deux implémentations sont des classes.
interface ByteFetcher {
    /**
     * Écrit le contenu dans [target] et rend le nombre d'octets écrits.
     *
     * [onProgress] reçoit, pendant le transfert, les octets déjà écrits et la
     * taille annoncée (0 si l'hébergeur ne la dit pas). Sans lui, un fichier
     * unique de plusieurs gigaoctets ne donne aucun signe de vie avant sa
     * dernière seconde : l'écran affichait 0 % pendant une heure pendant que
     * les données arrivaient — l'utilisateur voyait son forfait fondre en face
     * d'une barre immobile.
     */
    suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        target: Path,
        onProgress: suspend (recus: Long, total: Long) -> Unit = { _, _ -> },
    ): Long
}

/**
 * Retrouve une source fraîche pour une clé média.
 *
 * **Indispensable, pas optionnel.** Une URL de flux expire en moins de deux
 * heures ; un film de plusieurs gigaoctets sur une ligne modeste dépasse ce
 * délai. Sans re-résolution, la reprise repartirait de zéro à chaque expiration
 * et un fichier assez gros ne finirait jamais.
 */
fun interface StreamResolver {
    suspend fun resolve(key: String, language: String): PlayableStream?
}

/**
 * Où l'avancement est publié.
 *
 * Un port plutôt que le dépôt : sans lui, éprouver le moteur exigerait un
 * DataStore, donc un appareil. Le dépôt réel s'y branche en une ligne.
 */
fun interface DownloadProgress {
    suspend fun publish(download: Download)
}

/** Ce qu'un téléchargement a produit. */
sealed interface DownloadOutcome {
    data class Done(val bytes: Long) : DownloadOutcome
    data class Failed(val reason: String) : DownloadOutcome
}

/**
 * Télécharge un titre pour la lecture hors ligne.
 *
 * Le résultat est un dossier que **les deux lecteurs ouvrent tels quels** :
 * segments bruts et `stream.m3u8` réécrit en chemins relatifs. C'est ce qui
 * évite d'écrire un téléchargeur par plateforme — le `DownloadManager` de
 * media3 rangerait les segments dans un cache que VLC ne sait pas lire, et un
 * fichier récupéré sur la TV serait inexploitable sur le PC.
 *
 * **Reprenable par construction** : un fichier déjà présent et non vide est
 * sauté. Une coupure ne coûte donc que le segment en cours, et la reprise ne
 * demande aucun état sauvegardé — le disque *est* l'état.
 */
class DownloadEngine(
    private val fetcher: ByteFetcher,
    private val progress: DownloadProgress,
    private val resolver: StreamResolver,
    /**
     * Où poser les segments, la playlist et les temporaires d'un téléchargement.
     * Injecté pour que les tests n'écrivent pas dans le dossier de données de la
     * personne qui lance la suite. L'affiche n'y passe pas : elle a son propre
     * injecteur, [posterFetcher].
     */
    private val dirFor: (String) -> Path = ::downloadDir,
    /**
     * Espace libre du volume qui reçoit les fichiers. Injecté pour la même
     * raison que [dirFor] : un test ne peut pas remplir un vrai disque.
     */
    private val freeSpace: (Path) -> Long = ::espaceLibre,
    /**
     * Récupère l'affiche d'un titre (clé, id TMDB, série ou non, URL de repli).
     * Injecté pour la même raison que [dirFor] : la version de production écrit
     * dans le dossier réel des téléchargements et interroge TMDB.
     */
    private val posterFetcher: suspend (key: String, tmdbId: Int, isTv: Boolean, imageUrl: String?) -> Path? =
        ::fetchDownloadPoster,
) {

    suspend fun run(download: Download, stream: PlayableStream): DownloadOutcome {
        val dir = dirFor(download.key).also(systemeFichiers::createDirectories)
        // Une mort brutale du processus peut avoir laissé un temporaire de
        // playlist dans le dossier du titre, visible de la bibliothèque : on le
        // retire avant de recommencer.
        runCatching {
            systemeFichiers.list(dir)
                .filter { it.name.startsWith("playlist-") && it.name.endsWith(".m3u8") }
                .forEach(systemeFichiers::delete)
        }
        // Avant d'ouvrir quoi que ce soit : commencer pour s'arrêter à mi-course
        // laisse des octets qui ne serviront jamais, sur un disque qui manque
        // déjà de place.
        if (diskFull(dir)) return DownloadOutcome.Failed(DISK_FULL)
        // Une piste audio choisie (VO d'un master PurStream) : le fichier garderait
        // toutes les pistes, lues par défaut dans la langue du site, sous une
        // étiquette qui annonce l'autre. Mieux vaut refuser que mal étiqueter.
        if (stream.audioLanguage != null) return DownloadOutcome.Failed(AUDIO_CHOISIE)
        affiche(download)
        return try {
            if (isHls(stream.url)) hls(download, stream, dir) else direct(download, stream, dir)
        } catch (e: CancellationException) {
            // L'annulation n'est pas un échec du téléchargement : elle remonte
            // à la file, qui décide (pause, ou arrêt de l'application).
            throw e
        } catch (e: Exception) {
            DownloadOutcome.Failed(e.message ?: e.toString())
        }
    }

    /**
     * L'affiche du titre, posée à côté de ses segments.
     *
     * **Au meilleur effort, et jamais bloquant** : une vignette manquante ne
     * doit pas coûter le film. L'échec est donc avalé, et le fichier partiel
     * effacé pour qu'une reprise retente au lieu d'afficher un octet illisible.
     *
     * Quelques dizaines de kilo-octets à côté de plusieurs gigaoctets : le coût
     * ne se discute pas, et c'est la seule façon d'avoir une bibliothèque
     * illustrée quand il n'y a plus de réseau pour aller la chercher.
     */
    private suspend fun affiche(download: Download) {
        runCatching {
            posterFetcher(download.key, download.tmdbId, download.isTv, download.imageUrl)
        }
    }

    /** Les trois sources qui livrent un MP4 : un seul fichier, rien à réécrire. */
    private suspend fun direct(
        download: Download,
        stream: PlayableStream,
        dir: Path,
    ): DownloadOutcome {
        val target = dir / "video.mp4"
        publish(download.copy(state = DownloadState.RUNNING, totalSegments = 1, doneSegments = 0))

        // Rendu compte pendant le transfert, et **espacé dans le temps** : la
        // publication écrit dans DataStore, et un fichier de deux gigaoctets
        // passe par ce rappel des dizaines de milliers de fois. Une seconde
        // entre deux écritures suffit largement à une barre de progression, et
        // laisse le magasin tranquille.
        var dernierePublication = 0L
        val bytes = fetchDirect(download, stream, target) { recus, total ->
            val maintenant = maintenantMs()
            if (maintenant - dernierePublication >= PROGRESS_INTERVAL_MS) {
                dernierePublication = maintenant
                publish(
                    download.copy(
                        state = DownloadState.RUNNING,
                        totalSegments = 1,
                        doneSegments = 0,
                        bytes = recus,
                        totalBytes = total,
                    ),
                )
            }
        }
        publish(
            download.copy(
                state = DownloadState.DONE,
                totalSegments = 1,
                doneSegments = 1,
                bytes = bytes,
                totalBytes = bytes,
            ),
        )
        return DownloadOutcome.Done(bytes)
    }

    private suspend fun hls(
        download: Download,
        stream: PlayableStream,
        dir: Path,
    ): DownloadOutcome {
        val local = mediaPlaylist(stream, dir)
            ?: return DownloadOutcome.Failed("Aucune variante lisible dans la playlist")
        if (local.resources.isEmpty()) return DownloadOutcome.Failed("Playlist sans segment")

        // La playlist n'existe sous son vrai nom qu'une fois **tous** les
        // segments posés : c'est sa présence que les lecteurs prennent pour
        // « téléchargé ». Écrite d'emblée sous `stream.m3u8`, un titre en pause
        // ou en échec remplaçait la lecture réseau et s'arrêtait net au premier
        // segment manquant. Un `stream.m3u8` laissé par une version antérieure
        // sur un téléchargement inachevé est retiré : s'il est là, c'est qu'on
        // reprend, donc qu'il ment.
        val finale = dir / PLAYLIST_NAME
        val partielle = dir / PARTIAL_PLAYLIST_NAME
        runCatching { systemeFichiers.delete(finale) }
        systemeFichiers.write(partielle) { writeUtf8(local.text) }

        // La source courante, et les URL qu'elle désigne. Remplacées ensemble
        // après une re-résolution : le jeton neuf sert à tous les segments
        // suivants, au lieu d'une extraction complète par segment.
        var courante = SourceHls(stream, local)
        var done = 0
        var bytes = 0L
        publish(
            download.copy(
                state = DownloadState.RUNNING,
                totalSegments = local.resources.size,
                doneSegments = 0,
            ),
        )

        for (index in local.resources.indices) {
            val target = dir / local.resources[index].localName
            // Le disque est l'état : ce qui est déjà là ne se retélécharge pas.
            val dejaLa = systemeFichiers.metadataOrNull(target)?.size ?: 0L
            bytes += if (dejaLa > 0) {
                dejaLa
            } else {
                val (recus, suivante) = fetchSegment(download, courante, index, target, dir)
                courante = suivante
                recus
            }
            done++
            // On ne publie pas à chaque segment : une série en compte des
            // milliers, et chaque publication est une écriture DataStore.
            if (done % PROGRESS_EVERY == 0 || done == local.resources.size) {
                // Contrôlé à la cadence des publications, pas à chaque segment :
                // interroger le système de fichiers des milliers de fois coûte
                // plus que ce que ça protège. On s'arrête proprement, et les
                // segments déjà là restent — de la place libérée, et la reprise
                // repart d'où elle en était.
                if (diskFull(dir)) {
                    publish(
                        download.copy(
                            state = DownloadState.RUNNING,
                            totalSegments = local.resources.size,
                            doneSegments = done,
                            bytes = bytes,
                        ),
                    )
                    return DownloadOutcome.Failed(DISK_FULL)
                }
                publish(
                    download.copy(
                        state = DownloadState.RUNNING,
                        totalSegments = local.resources.size,
                        doneSegments = done,
                        bytes = bytes,
                    ),
                )
            }
        }

        // Tout est là : la playlist prend son nom, et le titre devient lisible.
        systemeFichiers.atomicMove(partielle, finale)
        publish(
            download.copy(
                state = DownloadState.DONE,
                totalSegments = local.resources.size,
                doneSegments = done,
                bytes = bytes,
            ),
        )
        return DownloadOutcome.Done(bytes)
    }

    /** Une source HLS et les ressources que sa playlist désigne, dans l'ordre. */
    private class SourceHls(val stream: PlayableStream, val playlist: LocalPlaylist) {
        val resources: List<HlsResource> get() = playlist.resources
    }

    /**
     * La playlist média de [source], localisée. Une master ne contient aucun
     * segment : on redescend d'un cran sur sa meilleure variante. Null si la
     * master n'en propose aucune.
     */
    private suspend fun mediaPlaylist(source: PlayableStream, dir: Path): LocalPlaylist? {
        var playlistUrl = source.url
        var playlistText = fetchText(source, playlistUrl, dir)
        if (HlsPlaylist.isMaster(playlistText)) {
            playlistUrl = HlsPlaylist.pickVariant(playlistText, playlistUrl) ?: return null
            playlistText = fetchText(source, playlistUrl, dir)
        }
        return HlsPlaylist.localize(playlistText, playlistUrl)
    }

    /**
     * Récupère le segment [index], et **re-résout une fois** si l'hébergeur
     * refuse.
     *
     * Un refus en cours de route veut presque toujours dire que le jeton a
     * expiré, et ce jeton est souvent dans l'URL du segment elle-même : rejouer
     * l'ancienne URL avec des en-têtes frais ne suffit pas. On recharge donc la
     * playlist de la source fraîche et on y retrouve le segment **par son
     * index** : même rang, même nom local, URL neuve. Si la nouvelle playlist ne
     * décrit pas le même découpage (autre variante, autre nombre de segments,
     * autres durées `#EXTINF`, voir [HlsPlaylist.sameSegmentation]), ses URL
     * désigneraient d'autres octets que ceux déjà sur le disque : on échoue
     * alors proprement, avec un message qui le dit, plutôt que de mélanger deux
     * encodages dans le même dossier ou de rejouer les anciennes URL, dont le
     * jeton vient justement d'être refusé. Même chose si la source fraîche
     * n'est plus du HLS ou si sa playlist ne se lit pas : rien ne permet alors
     * de vérifier le découpage.
     *
     * La source rendue est celle à utiliser pour la suite.
     */
    private suspend fun fetchSegment(
        download: Download,
        courante: SourceHls,
        index: Int,
        target: Path,
        dir: Path,
    ): Pair<Long, SourceHls> = try {
        fetcher.fetch(courante.resources[index].url, courante.stream.headers, target) to courante
    } catch (annulation: CancellationException) {
        // Coroutine annulée : pas de nouvelle résolution, elle n'aurait qu'un
        // appel réseau inutile à faire pendant l'arrêt.
        throw annulation
    } catch (first: Exception) {
        val fresh = resolver.resolve(download.key, download.language) ?: throw first
        if (!isHls(fresh.url)) throw DecoupageDifferent(first)
        val fraiche = try {
            mediaPlaylist(fresh, dir)
        } catch (annulation: CancellationException) {
            throw annulation
        } catch (_: Exception) {
            null
        } ?: throw first
        if (!HlsPlaylist.sameSegmentation(courante.playlist, fraiche)) throw DecoupageDifferent(first)
        val suivante = SourceHls(fresh, fraiche)
        fetcher.fetch(suivante.resources[index].url, fresh.headers, target) to suivante
    }

    /**
     * La source re-résolue ne découpe plus le flux comme celle dont les segments
     * sont déjà sur le disque. Le message est celui que verra l'utilisateur.
     */
    private class DecoupageDifferent(cause: Throwable) :
        IllegalStateException("La source a changé de découpage, téléchargement à relancer", cause)

    /**
     * Récupère le fichier unique, et **re-résout une fois** si l'hébergeur
     * refuse. Le jeton d'un MP4 direct est dans son URL : c'est sur l'URL
     * fraîche qu'on recommence, pas sur l'ancienne avec des en-têtes neufs.
     */
    private suspend fun fetchDirect(
        download: Download,
        stream: PlayableStream,
        target: Path,
        onProgress: suspend (recus: Long, total: Long) -> Unit,
    ): Long = try {
        fetcher.fetch(stream.url, stream.headers, target, onProgress)
    } catch (annulation: CancellationException) {
        throw annulation
    } catch (first: Exception) {
        val fresh = resolver.resolve(download.key, download.language) ?: throw first
        // Une source devenue HLS entre-temps écrirait une playlist sous le nom
        // `video.mp4` : mieux vaut échouer que livrer un fichier illisible.
        if (isHls(fresh.url)) throw first
        fetcher.fetch(fresh.url, fresh.headers, target, onProgress)
    }

    /**
     * Le fichier temporaire vit dans le dossier du téléchargement ([dir], celui
     * que [dirFor] a donné) et non dans celui du système : `File.createTempFile`
     * n'a pas d'équivalent commun, et le temporaire doit être sur **le même
     * volume** que sa destination. Il ne passe jamais par la racine réelle des
     * téléchargements, sans quoi l'injection de [dirFor] serait ignorée et un
     * test écrirait dans les données de l'utilisateur (ou échouerait là où le
     * contexte Android n'existe pas). Le temporaire est supprimé dans tous les
     * cas, mais une mort brutale du processus peut en laisser un orphelin.
     */
    private suspend fun fetchText(stream: PlayableStream, url: String, dir: Path): String {
        val temp = dir / "playlist-${url.hashCode().toUInt().toString(16)}.m3u8"
        return try {
            fetcher.fetch(url, stream.headers, temp)
            systemeFichiers.read(temp) { readUtf8() }
        } finally {
            runCatching { systemeFichiers.delete(temp) }
        }
    }

    private suspend fun publish(download: Download) = progress.publish(download)

    private fun isHls(url: String) = ".m3u8" in url.substringBefore('?').lowercase()

    /**
     * Reste-t-il trop peu de place pour continuer ?
     *
     * On garde une réserve plutôt que d'écrire jusqu'au dernier octet : un
     * volume plein ne gêne pas que le téléchargement, il empêche le système
     * d'écrire ses propres fichiers, et la reprise elle-même a besoin d'un peu
     * d'air. Sans cette garde, remplir le disque arrêtait le téléchargement
     * sans un mot — le symptôme rapporté était « ça s'est arrêté tout seul ».
     *
     * Une erreur de lecture ne bloque pas : mieux vaut tenter et échouer sur
     * l'écriture que refuser un téléchargement parfaitement possible.
     */
    private fun diskFull(dir: Path): Boolean {
        val free = runCatching { freeSpace(dir) }.getOrDefault(Long.MAX_VALUE)
        return free < MIN_FREE_BYTES
    }

    private companion object {
        const val PROGRESS_EVERY = 10

        /**
         * Écart minimal entre deux publications de progression, sur un fichier
         * unique. Chaque publication est une écriture DataStore, et le rappel
         * arrive à chaque bloc lu — des dizaines de milliers de fois sur un
         * film. Une seconde suffit à une barre qui avance ; en dessous, on
         * userait le magasin pour une différence que personne ne voit.
         */
        const val PROGRESS_INTERVAL_MS = 1_000L

        /**
         * Réserve à ne pas entamer, 500 Mo. Assez pour que le système respire
         * et que la reprise ait de quoi écrire, assez peu pour ne pas rendre
         * inutilisable un appareil qui n'a que quelques giga-octets.
         */
        const val MIN_FREE_BYTES = 500L * 1024 * 1024

        const val AUDIO_CHOISIE =
            "Téléchargement impossible : cette source choisit sa piste audio à la lecture, ce que le téléchargement ne gère pas."
        const val DISK_FULL = "Espace de stockage insuffisant : libérez de la place, le téléchargement reprendra où il en est."
    }
}

/** Nom de la playlist locale, celle que les lecteurs ouvriront. */
const val PLAYLIST_NAME = "stream.m3u8"

/**
 * Nom de la playlist tant que le téléchargement n'est pas fini. Renommée en
 * [PLAYLIST_NAME] au dernier segment : sa présence sous ce nom-là n'engage
 * donc personne à la lire.
 */
const val PARTIAL_PLAYLIST_NAME = "stream.m3u8.partial"

/** Le fichier à lire pour un titre téléchargé, ou null s'il n'est pas complet. */
fun playableFile(key: String): Path? = playableFileIn(downloadDir(key))

/**
 * [playableFile] sur un dossier donné, pour l'éprouver hors du dossier réel.
 *
 * Une playlist finale ne suffit pas à elle seule : les versions antérieures
 * l'écrivaient **avant** le premier segment, et des téléchargements inachevés
 * la portent encore sur les appareils. On vérifie donc que son dernier segment
 * est sur le disque. Les ressources se téléchargent dans l'ordre de la
 * playlist, et chacune n'apparaît sous son nom qu'une fois complète : le
 * dernier présent, tous le sont. Un téléchargement terminé par une ancienne
 * version passe ce contrôle tel quel, sans migration.
 */
internal fun playableFileIn(dir: Path): Path? {
    val playlist = dir / PLAYLIST_NAME
    if (systemeFichiers.exists(playlist) && hlsComplete(dir, playlist)) return playlist
    val mp4 = dir / "video.mp4"
    return mp4.takeIf { (systemeFichiers.metadataOrNull(it)?.size ?: 0L) > 0L }
}

private fun hlsComplete(dir: Path, playlist: Path): Boolean {
    val text = runCatching { systemeFichiers.read(playlist) { readUtf8() } }.getOrNull() ?: return false
    val dernier = text.lineSequence()
        .map { it.trim() }
        .lastOrNull { it.isNotEmpty() && !it.startsWith("#") }
        ?: return false
    // Un nom local est plat (`seg00042.ts`) : une ligne qui désigne autre chose
    // n'est pas une playlist écrite par le moteur.
    if ('/' in dernier || ':' in dernier) return false
    return (systemeFichiers.metadataOrNull(dir / dernier)?.size ?: 0L) > 0L
}

/**
 * La copie locale sous forme de flux, ou null.
 *
 * Rendre un [PlayableStream] plutôt qu'un chemin permet à toute la chaîne de
 * lecture de rester identique : le lecteur ne sait pas qu'il ouvre un fichier,
 * et rien de ce qui suit — reprise, sous-titres, épisode suivant — n'a besoin
 * d'un cas particulier.
 *
 * **Aucun en-tête** : c'est ce qui rend la lecture réellement hors ligne. Un
 * `Referer` sur un `file://` n'aurait aucun sens, et sa présence trahirait que
 * quelque chose part encore sur le réseau.
 */
fun localStream(key: String): PlayableStream? {
    val file = playableFile(key) ?: return null
    return PlayableStream(
        url = fileUrl(file),
        format = if (file.name == PLAYLIST_NAME) StreamFormat.HLS else StreamFormat.MP4,
    )
}

/**
 * L'URL `file://` d'un fichier local, avec **trois** barres obliques.
 *
 * `File.toURI()` rend la forme dégénérée `file:/home/…`, à une seule barre.
 * Android la tolère, libVLC non : il n'y reconnaît aucun schéma, traite la
 * chaîne comme un chemin relatif et la résout contre le répertoire de travail.
 * D'où l'erreur observée, où le chemin du dépôt se retrouvait collé devant
 * celui du téléchargement :
 *
 *     .../Moo-vie/app/file:/home/…/downloads/tv_108978_s2e3/stream.m3u8
 *
 * On préfixe donc explicitement `file://`, ce qui donne `file:///home/…`.
 * `enCheminUri` reproduit l'échappement de `URI.rawPath` — non-ASCII laissés
 * intacts, ASCII interdits cités — et il est comparé à lui dans
 * `UriFichierTest`.
 */
internal fun fileUrl(file: Path): String = "file://" + enCheminUri(file.toString())
