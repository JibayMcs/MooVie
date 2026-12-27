package fr.moovie.tv.ui.player

import fr.moovie.tv.data.download.DownloadQueue
import fr.moovie.tv.data.download.Download
import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.data.cast.CastDevice
import fr.moovie.tv.data.cast.CastNow
import fr.moovie.tv.data.cast.CastPlayback
import fr.moovie.tv.data.cast.CastPresence
import fr.moovie.tv.data.cast.CastSession
import fr.moovie.tv.ui.remote.CastFailureDialog
import fr.moovie.tv.ui.remote.CastTarget
import fr.moovie.tv.ui.remote.CastTargetDialog
import android.app.Activity
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import fr.moovie.tv.data.remote.NowPlaying
import fr.moovie.tv.data.remote.RemoteCast
import fr.moovie.tv.data.remote.RemoteNowPlaying
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import fr.moovie.tv.ui.adaptive.isTouchUi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PictureInPictureAlt
import fr.moovie.tv.ui.components.MoovieIconButton
import fr.moovie.tv.resources.Res
import fr.moovie.tv.resources.player_pause
import fr.moovie.tv.resources.player_notification_channel
import fr.moovie.tv.resources.player_pip
import fr.moovie.tv.resources.player_play
import fr.moovie.tv.resources.player_source_failed
import fr.moovie.tv.resources.player_source_reverted
import org.jetbrains.compose.resources.stringResource
import fr.moovie.tv.ui.navigation.AltSource
import fr.moovie.tv.ui.player.QualityChoice
import fr.moovie.tv.ui.player.qualityOptions
import fr.moovie.tv.ui.player.qualitySection
import fr.moovie.tv.ui.player.bestDownloadStream
import fr.moovie.tv.ui.format.formatNowDateTime
import fr.moovie.tv.core.player.matchAudioTrack
import fr.moovie.tv.data.intro.IntroDbRepository
import androidx.lifecycle.viewmodel.compose.viewModel
import fr.moovie.tv.data.intro.IntroMedia
import fr.moovie.tv.data.settings.ScreensaverDelay
import fr.moovie.tv.data.sources.avecJetonDuParent
import java.util.concurrent.atomic.AtomicReference
import fr.moovie.tv.data.settings.SettingsRepository
import fr.moovie.tv.data.watch.WatchProgressRepository
import fr.moovie.tv.data.watch.shouldSaveProgress
import fr.moovie.tv.exit.AppExit
import fr.moovie.tv.data.watch.nextUpEntry
import fr.moovie.tv.ui.components.MoovieScreensaver
import fr.moovie.tv.R
import fr.moovie.tv.ui.intro.ReportMarkingBanner
import fr.moovie.tv.ui.intro.ReportSegmentViewModel
import fr.moovie.tv.ui.intro.ReportStep
import fr.moovie.tv.ui.intro.reportSegmentSection
import fr.moovie.tv.ui.subtitles.PlayerSubtitlesViewModel
import fr.moovie.tv.ui.subtitles.onlineSubtitleSection
import fr.moovie.tv.ui.subtitles.subtitleFpsSection
import fr.moovie.tv.ui.subtitles.subtitleSyncSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Touches qui, en sortant de l'écran de veille, relancent aussi la lecture.
 * Les flèches ne font que réveiller : on regarde où on en est avant de reprendre.
 */
private val RESUME_KEYS = setOf(
    Key.DirectionCenter,
    Key.Enter,
    Key.NumPadEnter,
    Key.MediaPlayPause,
    Key.MediaPlay,
    Key.Spacebar,
)

/** Touches de validation : OK de la télécommande, Entrée d'un clavier. */
private val CONFIRM_KEYS = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/**
 * Les touches qui veulent dire « reviens ».
 *
 * `Escape` autant que `Back` : le lecteur tourne aussi sur un téléphone posé
 * dans un dock avec un clavier, et sur l'émulateur, où c'est la seule des deux
 * qu'on ait sous la main.
 */
private val RETOUR_KEYS = setOf(Key.Back, Key.Escape)

/** Flèches du mode « seek » barre masquée : elles sautent au lieu de réveiller. */
private val QUICK_SEEK_KEYS = setOf(Key.DirectionLeft, Key.DirectionRight)

/** Flèches verticales : elles ne sautent jamais, voir [playerArrowAction]. */
private val VERTICAL_KEYS = setOf(Key.DirectionUp, Key.DirectionDown)

/** Aiguillage d'une flèche ([playerArrowAction]) ; null pour toute autre touche. */
private fun Key.arrowAction(
    controlsVisible: Boolean,
    anyFocused: Boolean,
    touchUi: Boolean,
): PlayerArrowAction? = when (this) {
    in QUICK_SEEK_KEYS -> playerArrowAction(horizontal = true, controlsVisible, anyFocused, touchUi)
    in VERTICAL_KEYS -> playerArrowAction(horizontal = false, controlsVisible, anyFocused, touchUi)
    else -> null
}

/** Tentatives pour donner le focus au bouton Lecture, voir `focusPlay`. */
private const val PLAY_FOCUS_ATTEMPTS = 6

/** Intervalle entre deux tentatives : quelques images à 60 Hz. */
private const val PLAY_FOCUS_RETRY_MS = 50L

/**
 * Touches qui basculent lecture/pause, **quel que soit l'état de la barre**.
 *
 * Elles n'étaient traitées que barre masquée. Barre visible, l'événement
 * redescendait vers le bouton focalisé — qui n'écoute qu'Entrée, jamais
 * `MediaPlayPause`. Une touche média ne faisait donc rien, et comme la barre
 * reste affichée tant que la lecture est en pause, le premier appui mettait en
 * pause et **plus aucun ne relançait**. Le défaut existait pour une vraie
 * télécommande aussi ; il ne se voyait pas parce qu'on s'y sert d'OK.
 */
private val MEDIA_TOGGLE_KEYS = setOf(
    Key.MediaPlayPause,
    Key.MediaPlay,
    Key.MediaPause,
    Key.Spacebar,
)

/**
 * Lecteur natif Media3/ExoPlayer.
 *
 * Les contrôles sont un **overlay Compose** et non le contrôleur intégré de
 * [PlayerView] : sur Android TV, ce dernier vit dans la hiérarchie de vues
 * Android et le D-pad n'arrivait à focaliser qu'un seul de ses boutons. Ici
 * chaque commande est un focusable Compose ordinaire, donc la navigation à la
 * télécommande fonctionne nativement — y compris le bouton « Passer l'intro /
 * le générique », qui appartient au même arbre de focus.
 *
 * Toute la chrome (barre, menus, titre, pastille, décompte) vient de
 * [fr.moovie.tv.ui.player] partagé : ce fichier ne garde que la surface vidéo,
 * les commandes Media3 via [ExoPlayerController], le focus D-pad et les
 * minuteurs.
 */
/**
 * Fraction de l'épisode au-delà de laquelle on précharge les sources du
 * suivant. Assez tard pour que l'épisode soit probablement fini, assez tôt
 * pour que les catalogues aient le temps de répondre.
 */
private const val PREFETCH_AT = 0.80

/**
 * Fenêtre pendant laquelle une erreur de lecture est imputée au rechargement
 * d'un sous-titre plutôt qu'à la source. Assez large pour couvrir une
 * re-préparation réseau, assez courte pour ne pas masquer une vraie panne.
 */
private const val SUBTITLE_RELOAD_GRACE_MS = 8_000L

/**
 * Pas fin de déplacement pendant un signalement. À la seconde : viser la fin
 * d'une intro demande cette précision, et les 15 s des flèches horizontales ne
 * servent qu'à s'en approcher.
 */
private const val REPORT_FINE_STEP_MS = 1_000L

/**
 * Délai après lequel une visée à la télécommande devient un saut.
 *
 * Assez long pour enchaîner les appuis sans qu'un saut ne parte au milieu,
 * assez court pour que la lecture reprenne là où on visait sans qu'on se
 * demande si l'ordre est passé.
 */
private const val SCRUB_COMMIT_MS = 700L

/**
 * Entrée du lecteur. Lit d'abord le réglage « Vidéo compatible ambiance
 * lumineuse » : la vue vidéo en dépend (SurfaceView ou TextureView), et elle ne
 * doit être créée qu'une fois, avec la bonne. Tant que le réglage n'est pas lu,
 * on ne compose qu'un fond noir, le corps du lecteur n'existe pas encore.
 *
 * Le réglage est donc figé pour toute la durée de la lecture : il s'appliquera
 * à la suivante.
 */
@Composable
fun PlayerScreen(
    streamUrl: String,
    headers: Map<String, String> = emptyMap(),
    audioLanguage: String? = null,
    mediaKey: String = "",
    subtitles: Map<String, String> = emptyMap(),
    title: String = "",
    subtitle: String = "",
    nextSeason: Int = 0,
    nextEpisode: Int = 0,
    updateVersion: String? = null,
    onUpdateSelected: () -> Unit = {},
    posterUrl: String = "",
    startAtMs: Long = 0,
    expectedMinutes: Int = 0,
    sourceUrl: String = "",
    hoster: String = "",
    language: String = "",
    alternatives: List<AltSource> = emptyList(),
    sourceLinks: List<EmbedLink> = emptyList(),
    sourceHeights: Map<String, Int> = emptyMap(),
    sourceDead: Set<String> = emptySet(),
    onBack: () -> Unit,
    onCastStarted: () -> Unit = {},
    onNextEpisode: (tmdbId: Int, season: Int, episode: Int) -> Unit = { _, _, _ -> },
    onPrefetchNext: () -> Unit = {},
    onPlaybackFailed: () -> Unit = onBack,
) {
    val settings = remember { SettingsRepository() }
    val ambientCompatibleVideo by produceState<Boolean?>(initialValue = null) {
        value = settings.ambientCompatibleVideo.first()
    }
    val ambient = ambientCompatibleVideo
    if (ambient == null) {
        Box(Modifier.fillMaxSize().background(Color.Black))
    } else {
        PlayerScreenContent(
            streamUrl = streamUrl,
            headers = headers,
            audioLanguage = audioLanguage,
            mediaKey = mediaKey,
            subtitles = subtitles,
            title = title,
            subtitle = subtitle,
            nextSeason = nextSeason,
            nextEpisode = nextEpisode,
            updateVersion = updateVersion,
            onUpdateSelected = onUpdateSelected,
            posterUrl = posterUrl,
            startAtMs = startAtMs,
            expectedMinutes = expectedMinutes,
            sourceUrl = sourceUrl,
            hoster = hoster,
            language = language,
            alternatives = alternatives,
            sourceLinks = sourceLinks,
            sourceHeights = sourceHeights,
            sourceDead = sourceDead,
            onBack = onBack,
            onCastStarted = onCastStarted,
            onNextEpisode = onNextEpisode,
            onPrefetchNext = onPrefetchNext,
            onPlaybackFailed = onPlaybackFailed,
            ambientCompatibleVideo = ambient,
        )
    }
}

/** Corps du lecteur, une fois le réglage vidéo connu. Voir [PlayerScreen]. */
@Composable
private fun PlayerScreenContent(
    streamUrl: String,
    headers: Map<String, String> = emptyMap(),
    /** Piste audio préférée (ISO 639-1) d'un manifeste multi-pistes ; null = défaut du flux. */
    audioLanguage: String? = null,
    mediaKey: String = "",
    subtitles: Map<String, String> = emptyMap(),
    title: String = "",
    subtitle: String = "",
    nextSeason: Int = 0,
    nextEpisode: Int = 0,
    /** Version disponible, ou null : affiche une pastille discrète en lecture. */
    updateVersion: String? = null,
    onUpdateSelected: () -> Unit = {},
    /** Affiche du titre, utilisée par l'écran de veille. */
    posterUrl: String = "",
    /** Position de départ imposée (diffusion depuis un téléphone). 0 = magasin. */
    startAtMs: Long = 0,
    /** Durée annoncée par TMDB, en minutes (0 = inconnue) — voir [PlayerDurationGuard]. */
    expectedMinutes: Int = 0,
    /**
     * Le lien d'embed derrière ce flux, pour proposer le téléchargement depuis
     * le lecteur. Vide = lecture locale ou source inconnue, et le bouton
     * disparaît.
     */
    sourceUrl: String = "",
    hoster: String = "",
    language: String = "",
    /** Autres sources de la même langue, pour le menu « Qualité ». */
    alternatives: List<AltSource> = emptyList(),
    /** Toutes les sources du titre, toutes langues : la modale « Changer de source ». */
    sourceLinks: List<EmbedLink> = emptyList(),
    sourceHeights: Map<String, Int> = emptyMap(),
    sourceDead: Set<String> = emptySet(),
    onBack: () -> Unit,
    /**
     * La lecture est partie sur un Chromecast : l'écran doit céder la place à
     * celui qui la pilote. Appelé **après** que la session a pris.
     */
    onCastStarted: () -> Unit = {},
    onNextEpisode: (tmdbId: Int, season: Int, episode: Int) -> Unit = { _, _, _ -> },
    /** Appelé une fois quand l'épisode approche de sa fin (voir PREFETCH_AT). */
    onPrefetchNext: () -> Unit = {},
    /** Le flux a cassé en lecture : rend la main à la cascade de sources. */
    onPlaybackFailed: () -> Unit = onBack,
    /** Réglage « Vidéo compatible ambiance lumineuse » : TextureView plutôt que SurfaceView. */
    ambientCompatibleVideo: Boolean,
) {
    val context = LocalContext.current
    // Lu une fois : `isTouchUi` est un CompositionLocal, illisible depuis un
    // LaunchedEffect.
    val touchUi = isTouchUi
    val progress = remember { WatchProgressRepository() }
    val introRepo = remember { IntroDbRepository() }
    val settings = remember { SettingsRepository() }
    val skipEnabled by settings.skipIntroOutro.collectAsStateWithLifecycle(initialValue = true)
    val clockEnabled by settings.playerClock.collectAsStateWithLifecycle(initialValue = true)

    val autoPlayNext by settings.autoPlayNext.collectAsStateWithLifecycle(initialValue = true)
    val screensaverDelay by settings.screensaverDelay.collectAsStateWithLifecycle(
        initialValue = ScreensaverDelay.M15,
    )

    // Hissée hors du lecteur : changer de source, c'est changer d'hébergeur, donc
    // de `Referer`. La fabrique est mutable et ses propriétés s'appliquent aux
    // sources de données créées **ensuite** — les poser avant de monter le
    // nouveau média suffit, sans reconstruire le lecteur.
    // Retenue une fois pour toutes (le lecteur la tient) : ses en-têtes sont
    // reposés à chaque flux ouvert ou remonté, jamais pris au premier affichage.
    val httpFactory = remember {
        DefaultHttpDataSource.Factory().apply {
            if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
        }
    }
    // Le flux ouvert, posé en même temps que les en-têtes : un CDN refuse la
    // variante et les segments sans le jeton du master (voir avecJetonDuParent).
    // Atomique, car lu par les fils de chargement d'ExoPlayer.
    val fluxOuvert = remember { AtomicReference(streamUrl) }
    // Lus par des effets qui survivent à un changement de média (sortie du
    // lecteur, boucle de suivi) : la valeur du moment, pas celle du premier
    // affichage. Sans effet tant qu'Android recrée l'écran à chaque épisode,
    // mais c'est exactement le défaut du desktop, qui ne le recrée pas.
    val mediaKeyCourante by rememberUpdatedState(mediaKey)
    val titreCourant by rememberUpdatedState(title)
    val sousTitreCourant by rememberUpdatedState(subtitle)
    val afficheCourante by rememberUpdatedState(posterUrl)
    val onPrefetchNextCourant by rememberUpdatedState(onPrefetchNext)
    val player = remember {
        ExoPlayer.Builder(context)
            // Tampon borné pour une box à 2 Go : le défaut (50 s, jusqu'à
            // ~100 Mo selon la résolution) fait gonfler le tas et déclenche des
            // GC. 15 s mini / 30 s maxi, 32 Mo, et la taille prime sur la durée.
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
                    .setTargetBufferBytes(32 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build(),
            )
            // `DefaultDataSource` aiguille selon le schéma de l'URI ; `httpFactory`
            // seule ne sait ouvrir que du http(s). Les sous-titres externes vivent
            // en `file://` dans le cache : servis par la fabrique HTTP, ils
            // cassaient sur un ClassCastException (FileURLConnection vers
            // HttpURLConnection), ce que le lecteur signalait comme un flux mort.
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DefaultDataSource.Factory(
                        context,
                        ResolvingDataSource.Factory(httpFactory) { spec ->
                            val demandee = spec.uri.toString()
                            val signee = avecJetonDuParent(fluxOuvert.get(), demandee)
                            if (signee == demandee) spec else spec.withUri(android.net.Uri.parse(signee))
                        },
                    ),
                ),
            )
            .setSeekBackIncrementMs(PLAYER_SEEK_STEP_MS)
            .setSeekForwardIncrementMs(PLAYER_SEEK_STEP_MS)
            // Garde CPU + Wi-Fi éveillés pendant la lecture (évite les coupures
            // de flux quand le réseau se met en veille).
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // ── Focus audio, **sur téléphone seulement** ──────────────────
            //
            // Sans lui, ExoPlayer ne demande jamais le focus : l'application
            // parlait par-dessus un appel entrant, par-dessus un autre lecteur,
            // et continuait à voix haute quand on débranchait son casque. Trois
            // situations qui n'existent que sur un appareil qu'on tient, et que
            // la vignette flottante a rendues quotidiennes.
            //
            // `handleAudioBecomingNoisy` est le débranchement du casque ; il n'a
            // aucun sens sur un téléviseur, dont le son ne se débranche pas.
            //
            // **Pas sur TV, et c'est délibéré.** Une box est seule à jouer, et
            // certaines émettent des pertes de focus transitoires pour un bip
            // système : les honorer mettrait le film en pause au milieu d'une
            // scène, pour un son que personne n'a demandé. Le comportement de
            // la TV, éprouvé depuis un an, ne bouge pas.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                touchUi,
            )
            .setHandleAudioBecomingNoisy(touchUi)
            .build()
            .apply {
                // Aucun sous-titre au démarrage : ExoPlayer active sinon de
                // lui-même une piste dont la langue lui paraît pertinente, et on
                // se retrouve avec des sous-titres sur tous les dialogues sans
                // les avoir demandés. Les afficher reste un choix explicite.
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
    }

    /** Vue du lecteur exposée à la chrome partagée. */
    val controller = remember { ExoPlayerController(player) }

    // Instant du dernier chargement de sous-titre externe.
    //
    // Media3 n'accepte une piste externe qu'au montage du média : l'activer
    // impose de repréparer le flux. Si cette re-préparation échoue, l'erreur
    // ressemble à s'y méprendre à un flux mort — et la cascade renvoyait à la
    // fiche pour chercher une autre source, alors que la lecture allait bien une
    // seconde plus tôt. On distingue les deux par le temps écoulé.
    var subtitleReloadAt by remember { mutableStateOf(0L) }


    // Sans MediaSession, Android route les touches média (play/pause/seek de la
    // télécommande) vers la dernière session système au lieu de l'app.
    // Le relais qui ajoute « épisode précédent / suivant » aux commandes vues du
    // système : voir [EpisodePlayer]. C'est **lui** qu'on confie à la session,
    // pas l'ExoPlayer nu — sinon le volet n'offre qu'une flèche gauche.
    val sessionPlayer = remember(player) { EpisodePlayer(player) }
    val mediaSession = remember { MediaSession.Builder(context, sessionPlayer).build() }

    // Surface vidéo seule : le contrôleur intégré est remplacé par l'overlay
    // Compose, et la vue ne doit pas capter le focus du D-pad.
    //
    // Une seule vue, créée avec le bon type de surface : le réglage est connu
    // avant la composition du corps (voir PlayerScreen). Avec la TextureView, la
    // vue vient du layout XML (Media3 1.4.1 ne règle le type de surface que là).
    val playerView = remember {
        val vue = if (ambientCompatibleVideo) {
            LayoutInflater.from(context).inflate(R.layout.player_view_texture, null) as PlayerView
        } else {
            PlayerView(context)
        }
        vue.apply {
            this.player = player
            useController = false
            isFocusable = false
            isFocusableInTouchMode = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
    }

    // La vue qui dessine les sous-titres appartient à la PlayerView, pas au
    // Player : le contrôleur ne peut pas la trouver seul. On la lui donne ici.
    // L'ordre vis-à-vis du style ne compte pas — il est réappliqué à l'attache.
    LaunchedEffect(playerView) { controller.subtitleView = playerView.subtitleView }
    ApplySubtitleStyle(controller)

    /**
     * Vidéo agrandie pour remplir l'écran, au prix d'un rognage.
     *
     * Le ratio de la source ne se négocie pas : un 16:9 sur un écran en 2,23:1
     * laisse forcément des bandes. Les faire disparaître, c'est déborder de la
     * hauteur et perdre un quart de l'image, haut et bas. Un choix, donc, pas un
     * défaut à corriger d'office — et il se fait au pincement, comme partout.
     */
    var zoomToFill by remember { mutableStateOf(false) }
    LaunchedEffect(zoomToFill, playerView) {
        playerView.resizeMode = if (zoomToFill) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    // ── Diffusion vers un Chromecast, depuis le lecteur ──────────────────────
    //
    // La liste vient de la veille globale ([CastPresence]) : ce n'est pas au
    // lecteur de balayer le réseau, et c'est justement parce que la veille ne
    // tournait que sur la fiche que ce bouton était impossible ici.
    val castAppareils by CastPresence.devices.collectAsStateWithLifecycle()
    val castHotesMoovie by CastPresence.moovieHosts.collectAsStateWithLifecycle()
    val castCibles = remember(castAppareils, castHotesMoovie) {
        // Un appareil qui fait tourner Moo-vie n'est pas un Chromecast, même
        // s'il répond au protocole : voir castTargetsFor, dont c'est la règle.
        castAppareils.filterNot { it.host in castHotesMoovie }
    }
    var castChoix by remember { mutableStateOf<List<CastDevice>>(emptyList()) }
    var castEchoue by remember { mutableStateOf(false) }
    val castScope = rememberCoroutineScope()

    /**
     * Reprend sur le récepteur ce qui joue ici, **à la seconde où on en est**.
     *
     * Rien n'est re-résolu : le flux est déjà là, avec ses en-têtes, et c'est
     * exactement ce dont le relais a besoin. C'est ce qui rend la reprise
     * immédiate, là où partir de la fiche coûte la cascade complète.
     */
    fun diffuseVers(appareil: CastDevice) {
        castChoix = emptyList()
        val depart = controller.positionMs()
        // Couper ici avant de partir là-bas : deux lectures du même flux, c'est
        // deux fois la bande passante d'un hébergeur qui la compte, pour une
        // seule image regardée.
        runCatching { player.pause() }
        castScope.launch {
            val session = CastSession(appareil)
            val parti = session.start(
                stream = PlayableStream(
                    url = streamUrl,
                    format = StreamFormat.UNKNOWN,
                    headers = headers,
                ),
                title = title,
                subtitle = subtitle,
                artwork = posterUrl,
                positionMs = depart,
            )
            if (!parti) {
                // La lecture locale reste où elle était : un échec de diffusion
                // ne doit pas coûter le film qu'on était en train de regarder.
                session.stop()
                castEchoue = true
                return@launch
            }
            CastNow.start(
                session,
                CastPlayback(
                    device = appareil,
                    title = title,
                    subtitle = subtitle,
                    artwork = posterUrl,
                    mediaKey = mediaKey,
                ),
            )
            onCastStarted()
        }
    }

    // ── État observé par l'UI ────────────────────────────────────────────────
    var isPlaying by remember { mutableStateOf(false) }
    // Pause **voulue** (playWhenReady faux), à distinguer d'`isPlaying` : celui-ci
    // retombe à faux le temps d'un rechargement, après chaque saut. Le prendre
    // pour une pause réaffichait la barre au premier saut, et la flèche suivante
    // naviguait dans les boutons au lieu de sauter (mesuré sur Mi Box, 12/11/2026).
    var pausedByUser by remember { mutableStateOf(false) }
    //
    // **Position, durée et tampon ne se lisent jamais dans le corps de cet
    // écran** : la boucle de suivi les réécrit deux fois par seconde, et une
    // lecture ici recomposait tout le lecteur à chaque tick, ce qui se paie sur
    // une box ou une TV d'entrée de gamme. Les enfants reçoivent des lambdas
    // `() -> Long` qu'ils n'appellent que dans leur propre portée ; ici, on ne
    // les lit que dans des coroutines et des gestionnaires d'événements, qui ne
    // s'abonnent à rien.
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    // Fin du tampon Media3, pour la piste de chargement de la barre.
    var bufferedMs by remember { mutableLongStateOf(0L) }
    var tracks by remember { mutableStateOf(PlayerTracks()) }
    var speed by remember { mutableStateOf(1f) }
    var controlsVisible by remember { mutableStateOf(true) }
    // Horloge du bandeau. Rafraîchie à la minute, et seulement quand les
    // contrôles sont visibles : un film dure deux heures, réveiller la
    // composition pour une horloge cachée ne servirait qu'à chauffer la box.
    var clock by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(clockEnabled, controlsVisible) {
        if (!clockEnabled || !controlsVisible) {
            clock = null
            return@LaunchedEffect
        }
        while (true) {
            val now = System.currentTimeMillis()
            clock = formatNowDateTime(now)
            // Se cale sur le changement de minute plutôt que d'attendre 60 s
            // en aveugle, sinon l'heure affichée traîne jusqu'à une minute.
            delay(60_000 - now % 60_000)
        }
    }
    var activityTick by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<PlayerDialogKind?>(null) }
    // Position en cours de réglage à la télécommande (null = pas en mode réglage).
    var scrubTarget by remember { mutableStateOf<Long?>(null) }
    // Touches ←/→ dont le KeyDown a été traité par le mode seek barre masquée :
    // leur KeyUp est avalé, même sur un simple appui, pour ne pas atteindre le
    // nœud focalisé (couche de réveil ou bouton « Passer »).
    val quickSeekHeld = remember { mutableSetOf<Key>() }
    // Dérivé : la barre n'a besoin que de savoir *si* on vise, pas où — sans
    // quoi chaque cran de visée recomposerait toute la barre de contrôles.
    val scrubbing by remember { derivedStateOf { scrubTarget != null } }
    // Fin de lecture atteinte : déclenche l'enchaînement (remis à false = annulé).
    var ended by remember(streamUrl) { mutableStateOf(false) }
    // Secondes restantes du décompte (null = pas de décompte en cours).
    var autoNextSeconds by remember(streamUrl) { mutableStateOf<Int?>(null) }
    // Fenêtre d'apparition initiale de la pastille de mise à jour.
    var updateChipFresh by remember(updateVersion) { mutableStateOf(updateVersion != null) }
    // Écran de veille affiché (lecture en pause depuis le délai choisi).
    var screensaverOn by remember { mutableStateOf(false) }
    // Appui en cours qui a servi à sortir de la veille : sa fin doit être avalée.
    var swallowUntilRelease by remember { mutableStateOf(false) }
    // Mode « seek » barre masquée (←/→ sautent sans réveiller les boutons) et
    // combo « 3× Droite puis OK ». Horloge monotone : un réglage de l'heure
    // pendant le film ne doit ni armer ni désarmer quoi que ce soit.
    val quickSeek = remember { QuickSeekCombo(now = { SystemClock.uptimeMillis() }) }
    // Retour visuel du mode seek, replié [QUICK_SEEK_WINDOW_MS] après le
    // dernier appui (le compteur relance le minuteur à chaque flèche).
    var quickSeekVisible by remember { mutableStateOf(false) }
    var quickSeekTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(quickSeekTick) {
        if (quickSeekTick == 0) return@LaunchedEffect
        delay(QUICK_SEEK_WINDOW_MS)
        quickSeekVisible = false
    }

    // ── Vignette (picture-in-picture) ────────────────────────────────────────
    //
    // Sur téléphone seulement : voir [Pip]. La taille de l'image est lue à
    // l'appel plutôt que suivie dans un état — elle ne sert qu'à construire les
    // paramètres de la vignette, et le lecteur la connaît mieux que nous.
    val enPip by Pip.actif.collectAsStateWithLifecycle()
    // Le bouton de la barre n'a de sens que là où la vignette existe : sur un
    // téléviseur, et sur une version d'Android qui l'ignore, il ne ferait rien.
    val pipDisponible = remember(context, touchUi) { touchUi && Pip.disponible(context) }
    Pip.Register(
        actif = touchUi,
        taille = { player.videoSize },
        enLecture = { controller.isPlaying },
        bascule = { controller.togglePause() },
        libellePause = stringResource(Res.string.player_pause),
        libelleLecture = stringResource(Res.string.player_play),
    )
    // Réaccorde la vignette à chaque changement de lecture : c'est ce qui arme
    // la bascule automatique d'Android 12+ **et** retourne l'icône du bouton.
    LaunchedEffect(isPlaying) {
        (context as? Activity)?.let { Pip.rafraichit(it) }
    }
    // Une boîte de dialogue ou une barre de contrôles dessinées dans 200 dp de
    // large sont illisibles, et la vignette a ses propres commandes.
    LaunchedEffect(enPip) {
        if (enPip) {
            dialog = null
            controlsVisible = false
            screensaverOn = false
        }
    }

    fun wake() {
        controlsVisible = true
        activityTick++
    }

    // Sous-titres en ligne : le fichier chargé (déjà recalé). Déclaré avant les
    // remontages de média, qui doivent le remettre (voir [remonterFlux]).
    val subsViewModel: PlayerSubtitlesViewModel = viewModel()
    val subsState by subsViewModel.state.collectAsStateWithLifecycle()
    val subsFile by subsViewModel.file.collectAsStateWithLifecycle()

    // Prépare le média (avec sous-titres externes) et reprend à la position sauvée.
    LaunchedEffect(streamUrl) {
        player.stop()
        player.clearMediaItems()
        // Les en-têtes de **ce** flux : la fabrique est retenue une fois pour
        // toutes, et ceux du premier flux ne valent pas pour un autre hébergeur.
        httpFactory.setDefaultRequestProperties(headers)
        fluxOuvert.set(streamUrl)
        // Simple préférence : un choix manuel de piste (override) la devance.
        // Écrite à chaque flux, null compris : le lecteur est réutilisé d'un
        // média à l'autre, et sans cela la langue du flux précédent (VO « en »)
        // resterait sur le suivant.
        player.applyPreferredAudioLanguage(audioLanguage)

        // Pas de fichier externe à l'ouverture : il n'arrive qu'ensuite, par
        // l'effet `subsFile`, qui le charge lui-même.
        player.setMediaItem(mediaItemPour(streamUrl, subtitles, fichierExterne = null))

        // Une position imposée prime sur le magasin : elle vient d'un autre
        // appareil, qui sait mieux que celui-ci où en est le spectateur.
        val resumeAt = when {
            startAtMs > 0 -> startAtMs
            mediaKey.isNotBlank() -> progress.position(mediaKey)
            else -> 0L
        }
        if (resumeAt > 0) player.seekTo(resumeAt)
        player.prepare()
        player.playWhenReady = true
    }

    // ── Qualité ──────────────────────────────────────────────────────────
    //
    // Deux mécaniques derrière un seul menu : plafonner le flux courant, ce
    // qu'ExoPlayer fait à chaud et sans coupure ; ou changer de source, ce qui
    // impose de remonter un média et de se recaler.
    var quality by remember(streamUrl) { mutableStateOf<QualityChoice>(QualityChoice.Auto) }
    val qualityScope = rememberCoroutineScope()
    var activeSource by remember(streamUrl) {
        mutableStateOf(EmbedLink(url = sourceUrl, hoster = hoster, language = language.ifBlank { null }))
    }
    // Le flux qui joue, tel qu'une bascule le remonterait : de quoi revenir à lui.
    var fluxCourant by remember(streamUrl) {
        mutableStateOf(
            FluxEnCours(
                PlayableStream(
                    streamUrl,
                    StreamFormat.UNKNOWN,
                    headers,
                    // Ses sous-titres annexes : un retour à ce flux doit les remettre.
                    subtitleUrls = subtitles,
                    audioLanguage = audioLanguage,
                ),
                activeSource,
            ),
        )
    }

    // ── Changer de source ────────────────────────────────────────────────
    //
    // Le menu Paramètres ouvre la liste de **toutes** les sources du titre. Le
    // choix résout la source comme la fiche le fait, puis remonte le média en
    // gardant la position. Le flux d'origine continue de jouer pendant la
    // résolution : la position se lit donc au moment de la bascule, pas avant.
    var switchingUrl by remember(streamUrl) { mutableStateOf<String?>(null) }
    var switchFailed by remember(streamUrl) { mutableStateOf(false) }
    val basculeGarde = remember(streamUrl) { BasculeGarde() }
    // Bascule pas encore validée par la lecture : une erreur dans la fenêtre la défait.
    // Close dès que le nouveau flux a réellement joué (voir l'effet ci-dessous).
    var basculeEnVerif by remember(streamUrl) { mutableStateOf<BasculeEnVerif?>(null) }
    var basculeRepli by remember(streamUrl) { mutableStateOf(false) }
    // Échec d'une bascule demandée par le menu Qualité : `switchFailed` n'est lu
    // que par la modale des sources, qui n'est pas ouverte dans ce cas. Sans ce
    // mot à l'écran, le choix restait sans effet et sans explication.
    var echecQualite by remember(streamUrl) { mutableStateOf(false) }

    // Changer d'épisode, c'est changer de flux : une résolution encore en vol pour
    // l'épisode précédent ne doit ni remonter sur le lecteur, ni servir de repli.
    DisposableEffect(streamUrl) {
        onDispose { basculeGarde.annule() }
    }

    /**
     * **Le seul remontage d'un flux déjà ouvert** : changement de qualité,
     * bascule de source, retour au flux précédent.
     *
     * Un `MediaItem` neuf ne garde rien de l'ancien : les sous-titres du flux et
     * le fichier externe chargé y sont donc remis ici, faute de quoi ils
     * disparaissaient à chaque changement de source alors que le menu les disait
     * toujours actifs.
     */
    fun remonterFlux(stream: PlayableStream, atMs: Long) {
        httpFactory.setDefaultRequestProperties(stream.headers)
        fluxOuvert.set(stream.url)
        // La langue du nouveau flux, null compris : celle du flux d'origine ne
        // vaut pas pour une autre source.
        player.applyPreferredAudioLanguage(stream.audioLanguage)
        player.setMediaItem(mediaItemPour(stream.url, stream.subtitleUrls, subsFile))
        player.prepare()
        player.seekTo(atMs.coerceAtLeast(0L))
        player.playWhenReady = true
    }

    /**
     * Bascule vers [link]. [qualite] : le choix du menu Qualité qui l'a
     * demandée, retenu seulement si la bascule aboutit.
     *
     * Les deux portes (modale des sources, menu Qualité) passent par ici, donc
     * par la même garde : la dernière demande l'emporte, quelle que soit celle qui
     * finit de résoudre en premier, et un flux qui casse juste après ramène au
     * précédent au lieu de renvoyer à la cascade.
     */
    fun switchSource(link: EmbedLink, qualite: QualityChoice? = null) {
        if (link.url == activeSource.url) {
            dialog = null
            return
        }
        val jeton = basculeGarde.ouvre()
        switchingUrl = link.url
        switchFailed = false
        echecQualite = false
        qualityScope.launch {
            val stream = resoudreBascule(link, expectedMinutes.takeIf { it > 0 })
            // Un choix plus récent, ou la fermeture de la modale, a remplacé celui-ci.
            if (!basculeGarde.estCourant(jeton)) return@launch
            switchingUrl = null
            // Échec : le flux en cours continue, et la modale le dit.
            if (stream == null) {
                switchFailed = true
                // Venue du menu Qualité, la demande n'a pas de modale pour le dire.
                if (qualite != null) echecQualite = true
                return@launch
            }
            val avant = player.currentPosition
            val at = positionApresBascule(avant, player.duration)
            val precedent = fluxCourant
            remonterFlux(stream, at)
            fluxCourant = FluxEnCours(stream, link)
            basculeEnVerif = BasculeEnVerif(precedent, positionMs = avant, debutMs = System.currentTimeMillis())
            // La source qui joue : modale, menu Qualité et téléchargement la lisent.
            activeSource = link
            qualite?.let { quality = it }
            dialog = null
        }
    }

    /**
     * Remonte le flux d'avant la bascule, à la position où l'on était. Appelé quand
     * le nouveau flux casse dans la fenêtre : l'ancien était jouable, c'est lui qui
     * reprend, et la cascade ne s'en mêle pas.
     */
    fun revenirAuFluxPrecedent(retour: BasculeEnVerif) {
        basculeEnVerif = null
        val prec = retour.precedent
        remonterFlux(prec.stream, retour.positionMs)
        fluxCourant = prec
        activeSource = prec.source
        basculeRepli = true
    }

    fun applyQuality(choice: QualityChoice) {
        when (choice) {
            is QualityChoice.Auto -> {
                player.trackSelectionParameters =
                    player.trackSelectionParameters.buildUpon().clearVideoSizeConstraints().build()
                quality = choice
            }
            is QualityChoice.Height -> {
                // Un plafond, pas un verrou : sous une définition donnée le
                // flux reste adaptatif, et une connexion qui faiblit peut
                // toujours descendre. Verrouiller ferait caler la lecture.
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(Int.MAX_VALUE, choice.height)
                    .build()
                quality = choice
            }
            is QualityChoice.Source -> {
                val alt = alternatives.firstOrNull { it.url == choice.url } ?: return
                // Une alternative garde la langue de l'écran, comme à sa résolution.
                // Même chemin qu'un choix dans la modale : garde, vérification de
                // jouabilité, et repli sur le flux en cours s'il ne tient pas.
                // Un échec laisse jouer ce qui marche, sans changer la qualité affichée.
                switchSource(
                    EmbedLink(url = alt.url, hoster = alt.hoster, language = language.ifBlank { null }),
                    qualite = choice,
                )
            }
        }
    }

    // Le nouveau flux a joué : la bascule est validée, une erreur ultérieure n'est plus la sienne.
    LaunchedEffect(basculeEnVerif) {
        if (basculeEnVerif == null) return@LaunchedEffect
        delay(500)
        while (!(player.isPlaying && player.currentPosition > 0)) delay(250)
        basculeEnVerif = null
    }

    LaunchedEffect(echecQualite) {
        if (echecQualite) {
            delay(BASCULE_REPLI_AFFICHAGE_MS)
            echecQualite = false
        }
    }

    LaunchedEffect(basculeRepli) {
        if (basculeRepli) {
            delay(BASCULE_REPLI_AFFICHAGE_MS)
            basculeRepli = false
        }
    }

    // Le téléphone peut déplacer la lecture, et seulement tant que le lecteur
    // est à l'écran. Le saut est réenvoyé sur ce fil-ci : l'appel arrive d'une
    // socket, et le lecteur n'accepte d'ordres que du fil principal.
    val seekScope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        RemoteNowPlaying.attachSeek { target ->
            seekScope.launch { controller.seekTo(target) }
        }
        // Sans cet effacement, le téléphone garderait à l'écran un mini-lecteur
        // figé sur l'épisode qu'on vient de quitter — pire que de n'afficher
        // rien, parce qu'il invite à appuyer sur des boutons qui ne font plus
        // rien.
        onDispose { RemoteNowPlaying.clear() }
    }

    /** Clé de titre (`tv:<id>`) : la préférence audio vaut pour toute la série. */
    val titleKey = remember(mediaKey) {
        parseMediaKey(mediaKey)?.let { if (it.isTv) "tv:${it.tmdbId}" else null }
    }

    // Réapplique la piste audio retenue sur cette série. Le libellé, jamais
    // l'identifiant : celui-ci est propre au flux (voir matchAudioTrack).
    var audioRestored by remember(mediaKey) { mutableStateOf(false) }
    LaunchedEffect(tracks.audio, titleKey) {
        val key = titleKey ?: return@LaunchedEffect
        if (audioRestored || tracks.audio.size < 2) return@LaunchedEffect
        val remembered = progress.audioTrack(key) ?: return@LaunchedEffect
        val target = matchAudioTrack(remembered, tracks.audio.map { it.label }) ?: return@LaunchedEffect
        val track = tracks.audio.firstOrNull { it.label == target } ?: return@LaunchedEffect
        audioRestored = true
        if (!track.selected) {
            controller.selectAudio(track.id)
            tracks = controller.tracks()
        }
    }

    // Scope volontairement détaché de la composition : la comptabilité de fin
    // part au moment précis où l'on quitte le lecteur, et un
    // `rememberCoroutineScope` serait annulé avant que DataStore ait écrit.
    val exitScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    /**
     * Marque le média terminé : sortie de « Reprendre la lecture » et bascule
     * en « vu ». Un seul point de passage pour les deux façons de finir un
     * média — fin atteinte et générique passé — sinon la seconde oublie ce que
     * la première fait, ce qui laissait l'épisode dans la reprise alors qu'on
     * venait d'en sauter le générique.
     */
    fun markFinished() {
        // La clé du média **qui joue** : la fonction est appelée depuis des
        // écouteurs posés une fois pour toutes, qui survivent à un changement
        // d'épisode quand l'écran n'est pas recréé.
        val cle = mediaKeyCourante
        val duration = controller.durationMs()
        if (cle.isNotBlank() && duration > 0) {
            // Rien n'est écrit pour une diffusion venue d'un autre compte : le
            // téléviseur n'est qu'un écran, l'historique appartient au téléphone.
            if (!RemoteCast.isEphemeral(cle)) {
                exitScope.launch { progress.save(cle, duration, duration) }
            }
        }
        // La série doit rester dans « Reprendre la lecture » : l'entrée qu'on
        // vient de terminer en sort, et celle de l'épisode suivant n'existe pas
        // encore. Sans ce repère, finir un épisode faisait disparaître la série
        // du seul rail où l'on va voir où l'on en est.
        if (nextSeason > 0 && nextEpisode > 0) {
            nextUpEntry(cle, title, posterUrl.takeIf { it.isNotBlank() }, nextSeason, nextEpisode)
                ?.let { next -> exitScope.launch { progress.queueNext(next) } }
        }
    }

    // État du saut de générique, relevé par la boucle unique ci-dessous.
    var media by remember(streamUrl) { mutableStateOf<IntroMedia?>(null) }
    var activeSkip by remember { mutableStateOf<SkipKind?>(null) }

    // Dernière écriture de la reprise : position et horloge (voir
    // [shouldSaveProgress]). Un simple conteneur, pas un état : y toucher ne
    // doit rien recomposer.
    val dernierSave = remember(mediaKey) { longArrayOf(-1L, -1L) }

    /** Écrit la reprise si la règle l'autorise. `urgent` : pause ou seek. */
    fun sauverReprise(urgent: Boolean) {
        val cle = mediaKeyCourante
        if (cle.isBlank() || RemoteCast.isEphemeral(cle)) return
        val position = controller.positionMs()
        val maintenant = android.os.SystemClock.elapsedRealtime()
        val du = shouldSaveProgress(
            positionMs = position,
            lastSavedPositionMs = dernierSave[0].takeIf { it >= 0 },
            lastSavedAtMs = dernierSave[1].takeIf { it >= 0 },
            nowMs = maintenant,
            urgent = urgent,
        )
        if (!du) return
        dernierSave[0] = position
        dernierSave[1] = maintenant
        val duration = controller.durationMs()
        exitScope.launch { progress.save(cle, position, duration) }
    }

    // **La seule boucle de polling du lecteur** (500 ms). Elle nourrit :
    // - la barre de progression (position, durée, tampon) ;
    // - le mini-lecteur du téléphone, publié au plus toutes les 2 s, en
    //   réutilisant l'objet (`copy`) tant que titre et média ne changent pas ;
    // - le segment à sauter (intro / générique) ;
    // - la sauvegarde de reprise (30 s, voir [shouldSaveProgress]) et
    //   l'amorce du préchargement de l'épisode suivant.
    // Trois boucles à cadences voisines allouaient et réveillaient le fil
    // principal pour rien, sur une box où chaque GC se paie en images perdues.
    LaunchedEffect(mediaKey) {
        var prefetchAsked = false
        var base: NowPlaying? = null
        var basePour: List<String>? = null
        var dernierePub: Long? = null
        while (true) {
            val pos = controller.positionMs()
            val duree = controller.durationMs()
            val joue = controller.isPlaying
            positionMs = pos
            durationMs = duree
            bufferedMs = controller.bufferedMs()

            val maintenant = android.os.SystemClock.elapsedRealtime()
            if (RemoteNowPlaying.publishDue(dernierePub, maintenant)) {
                dernierePub = maintenant
                val identite = listOf(titreCourant, sousTitreCourant, afficheCourante, mediaKey)
                val courant = base
                base = if (courant != null && basePour == identite) {
                    courant
                } else {
                    basePour = identite
                    NowPlaying(
                        title = titreCourant,
                        subtitle = sousTitreCourant,
                        artwork = afficheCourante,
                        mediaKey = mediaKey,
                    )
                }
                RemoteNowPlaying.publish(
                    base!!.copy(positionMs = pos, durationMs = duree, playing = joue),
                )
            }

            val m = media
            val intro = m?.intro?.firstOrNull()
            val credits = m?.credits?.firstOrNull()
            activeSkip = when {
                intro?.endMs != null && pos >= (intro.startMs ?: 0L) && pos <= intro.endMs ->
                    SkipKind.INTRO
                credits?.startMs != null && pos >= credits.startMs &&
                    (credits.endMs == null || pos <= credits.endMs) -> SkipKind.CREDITS
                else -> null
            }

            if (joue && mediaKey.isNotBlank()) {
                // Point de départ : la position où la lecture s'est établie
                // (reprise comprise) n'a pas à être réécrite telle quelle.
                if (dernierSave[0] < 0) {
                    dernierSave[0] = pos
                    dernierSave[1] = maintenant
                }
                sauverReprise(urgent = false)
                // Assez tard pour que l'épisode soit probablement fini, assez
                // tôt pour que les catalogues aient le temps de répondre — ils
                // mettent plusieurs secondes, et c'est ce délai qu'on payait
                // jusqu'ici en écran noir après le générique.
                if (!prefetchAsked && duree > 0 && pos >= duree * PREFETCH_AT) {
                    prefetchAsked = true
                    onPrefetchNextCourant()
                }
            }
            delay(500)
        }
    }

    // Flux nettement plus court que le média annoncé (logo, bande-annonce) :
    // on emprunte le chemin d'échec habituel, la cascade passe à la suivante.
    PlayerDurationGuard(
        controller = controller,
        mediaId = streamUrl,
        expectedMinutes = expectedMinutes,
        onTooShort = onPlaybackFailed,
    )

    // ── Intro / générique (TheIntroDB) ───────────────────────────────────────
    val pid = remember(mediaKey) { parseMediaKey(mediaKey) }

    // Épisode suivant, tel que la fiche le connaît : il sait passer d'une saison
    // à l'autre, là où « épisode + 1 » tomberait dans le vide en fin de saison.
    // Null sur un film et sur le dernier épisode de la série.
    val suivant = episodeSuivant(pid, nextSeason, nextEpisode)
    val hasNextEpisode = suivant != null

    /**
     * **Le seul chemin vers la suite** : bouton « Suivant », générique passé,
     * commande système, combo. Passer au suivant, c'est en avoir fini avec
     * celui-ci (sans quoi les titres absents de TheIntroDB n'avaient aucun
     * chemin vers « vu »). Sans suite, c'est la sortie du lecteur : ouvrir
     * l'épisode d'après le dernier menait à une fiche sans épisode.
     */
    fun goToNextEpisode() {
        markFinished()
        if (suivant != null) {
            onNextEpisode(suivant.tmdbId, suivant.season, suivant.episode)
        } else {
            onBack()
        }
    }

    // Commandes dans le volet et sur l'écran verrouillé. Sur téléphone
    // seulement : Android TV n'a pas de volet de notifications, la notification
    // y serait invisible et son seul effet serait d'exister.
    // Les deux commandes d'épisode, posées sur le relais : elles alimentent à la
    // fois les flèches de la notification et celles que le système dessine sur
    // l'écran verrouillé, les secondes ne lisant que la session.
    // Relancé quand la suite change : la commande capture l'épisode visé.
    LaunchedEffect(sessionPlayer, pid, suivant) {
        sessionPlayer.onPrecedent = pid
            ?.takeIf { it.isTv && it.episode > 1 }
            ?.let { p -> { onNextEpisode(p.tmdbId, p.season, p.episode - 1) } }
        sessionPlayer.onSuivant = { goToNextEpisode() }.takeIf { pid?.isTv == true }
    }

    PlayerMediaNotification(
        actif = touchUi,
        player = sessionPlayer,
        session = mediaSession,
        titre = title,
        soustitre = subtitle,
        posterUrl = posterUrl,
        nomCanal = stringResource(Res.string.player_notification_channel),
    )

    // Récupère les segments une fois la durée connue (meilleur choix de version).
    LaunchedEffect(streamUrl, skipEnabled, pid) {
        if (!skipEnabled || pid == null) return@LaunchedEffect
        repeat(20) {
            if (controller.durationMs() > 0) return@repeat
            delay(500)
        }
        media = introRepo.fetch(
            pid.tmdbId,
            pid.isTv,
            pid.season,
            pid.episode,
            controller.durationMs(),
        )
    }

    val reportViewModel: ReportSegmentViewModel = viewModel()
    val reportStep by reportViewModel.step.collectAsStateWithLifecycle()
    val canReport by reportViewModel.canReport.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { reportViewModel.refreshAvailability() }

    // Ce que TheIntroDB ne connaît pas pour cet épisode. `media` à null couvre
    // les deux cas qui se ressemblent de l'extérieur : titre absent de la base,
    // ou réseau muet.
    val introMissing = media?.intro?.isEmpty() ?: true
    val creditsMissing = media?.credits?.isEmpty() ?: true
    LaunchedEffect(pid, media) {
        reportViewModel.bind(pid, controller.durationMs())
    }

    // Garde l'écran allumé tant que ça joue (anti-veille de l'Android TV) et
    // tient l'UI au courant de l'état de lecture / des pistes disponibles.
    // Relancé à chaque épisode : le listener capture l'état remonté pour ce flux
    // (bascule en vérification), qui change avec `streamUrl`.
    DisposableEffect(player, playerView, streamUrl) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                playerView.keepScreenOn = playing
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                pausedByUser = !playWhenReady
                // Pause : on écrit sans attendre la cadence de 30 s.
                if (!playWhenReady) sauverReprise(urgent = true)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                // Après un seek : la nouvelle position est celle de la reprise.
                if (reason == Player.DISCONTINUITY_REASON_SEEK) sauverReprise(urgent = true)
            }

            override fun onTracksChanged(newTracks: Tracks) {
                tracks = controller.tracks()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) ended = true
            }

            // Le flux a cassé une fois ouvert (manifeste vide, segments en 403,
            // codec refusé) : la sonde ne valide qu'un accès au premier octet.
            // On rend la main à la cascade plutôt que de laisser un écran noir.
            override fun onPlayerError(error: PlaybackException) {
                // Erreur juste après un chargement de sous-titre : c'est la
                // re-préparation qui a échoué, pas la source. On repart sans le
                // sous-titre plutôt que de sacrifier la lecture en cours. Le
                // compteur est remis à zéro : un second échec, lui, est bien un
                // problème de flux et repart vers la cascade.
                if (System.currentTimeMillis() - subtitleReloadAt < SUBTITLE_RELOAD_GRACE_MS) {
                    subtitleReloadAt = 0L
                    controller.loadExternalSubtitle(null)
                    return
                }
                // Erreur juste après une bascule : le nouveau flux n'a pas tenu, mais
                // l'ancien jouait. On y revient plutôt que de sortir vers la cascade.
                val retour = basculeEnVerif
                if (retour != null && dansFenetreBascule(retour.debutMs, System.currentTimeMillis())) {
                    revenirAuFluxPrecedent(retour)
                    return
                }
                onPlaybackFailed()
            }
        }
        isPlaying = player.isPlaying
        pausedByUser = !player.playWhenReady
        playerView.keepScreenOn = player.isPlaying
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            playerView.keepScreenOn = false
        }
    }

    // Fermeture réelle de l'application (téléviseur) : la position doit être
    // écrite **avant** que le processus ne meure. L'écriture de sortie
    // ci-dessous ne suffit pas, elle part en asynchrone pendant que la
    // composition se défait, et rien n'attendrait qu'elle aboutisse. Voir
    // AppExit, qui appelle ceci sur le fil principal et attend la fin.
    DisposableEffect(mediaKey) {
        val retire = AppExit.beforeExit {
            val position = runCatching { controller.positionMs() }.getOrDefault(0L)
            val duration = runCatching { controller.durationMs() }.getOrDefault(0L)
            if (mediaKey.isNotBlank() && position > 0 && !RemoteCast.isEphemeral(mediaKey)) {
                progress.save(mediaKey, position, duration)
            }
        }
        onDispose { retire() }
    }

    DisposableEffect(Unit) {
        onDispose {
            // Avancement de sortie, **avant** de libérer le player : c'est la
            // seule écriture qui couvre le lecteur quitté en pause, que la
            // boucle périodique ignore (elle n'écrit que `if (isPlaying)`), et
            // les quelques secondes gagnées depuis son dernier passage. Sans
            // elle, Android était le seul des trois à ne rien retenir en
            // sortant — desktop et iOS le font depuis toujours — et un média
            // arrêté au générique n'avait aucun chemin vers « vu ».
            //
            // Sur `exitScope`, détaché de la composition : un
            // `rememberCoroutineScope` serait annulé avant que DataStore ait
            // écrit. `runCatching` parce que le player peut déjà être hors
            // d'état de répondre.
            val position = runCatching { controller.positionMs() }.getOrDefault(0L)
            val duration = runCatching { controller.durationMs() }.getOrDefault(0L)
            // La clé du média **qui joue**, pas celle du premier affichage.
            val cle = mediaKeyCourante
            if (cle.isNotBlank() && position > 0 && !RemoteCast.isEphemeral(cle)) {
                exitScope.launch { progress.save(cle, position, duration) }
            }
            playerView.player = null
            mediaSession.release()
            player.release()
        }
    }

    // Le saut part de lui-même, peu après le dernier appui.
    //
    // C'est ce qui remplace la validation par OK, et ce qui rend la visée
    // tenable sur un flux HLS : dix crans de suite ne provoquent qu'un seul
    // saut, là où sauter à chaque flèche relancerait dix fois le chargement du
    // segment. L'effet se relance à chaque appui, donc le compte repart tant que
    // le doigt bouge.
    LaunchedEffect(scrubTarget) {
        val target = scrubTarget ?: return@LaunchedEffect
        delay(SCRUB_COMMIT_MS)
        controller.seekTo(target)
        scrubTarget = null
    }

    // Auto-masquage : la barre reste affichée en pause et tant qu'un menu est
    // ouvert, sinon elle se replie après 4 s sans appui.
    // `isPlaying` reste une **clé** sans décider de l'affichage : le démarrage de
    // la lecture doit relancer le minuteur, sans quoi la barre affichée pendant le
    // chargement initial ne se repliait jamais.
    LaunchedEffect(activityTick, pausedByUser, isPlaying, dialog) {
        if (pausedByUser || dialog != null) {
            controlsVisible = true
            return@LaunchedEffect
        }
        delay(4000)
        controlsVisible = false
    }

    val wakeFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val skipFocus = remember { FocusRequester() }
    val autoNextFocus = remember { FocusRequester() }
    // Vrai quand un élément de l'écran détient le focus. Barre affichée, la
    // couche de réveil n'est plus focalisable : faux veut alors dire que le
    // focus s'est perdu, et qu'une flèche irait se chercher une cible seule
    // (la barre de progression, en général — voir [PlayerArrowAction.FOCUS_PLAY]).
    var anyFocused by remember { mutableStateOf(false) }

    /**
     * Donne le focus au bouton Lecture/Pause, en réessayant quelques images.
     *
     * Un seul `requestFocus` 60 ms après l'affichage ne suffisait pas toujours :
     * la barre entre en glissant, la couche de réveil perd son focus dans la
     * même image, et sur la box la demande pouvait échouer en silence. Le
     * focus n'était alors nulle part — aucun bouton visiblement focalisé — et
     * la première flèche le donnait à la barre de progression.
     */
    suspend fun focusPlay() {
        repeat(PLAY_FOCUS_ATTEMPTS) {
            runCatching { playFocus.requestFocus() }
            delay(PLAY_FOCUS_RETRY_MS)
            if (anyFocused) return
        }
    }

    // Pastille de mise à jour : visible quelques secondes à la détection, puis
    // seulement avec la barre de contrôles — on prévient sans imposer un
    // élément fixe à l'écran pendant tout le film.
    LaunchedEffect(updateVersion) {
        if (updateVersion == null) return@LaunchedEffect
        updateChipFresh = true
        delay(PLAYER_UPDATE_CHIP_MS)
        updateChipFresh = false
    }
    // Le fichier arrive déjà recalé : le lecteur n'a qu'à le charger.
    //
    // **Jamais sur la valeur initiale.** Un LaunchedEffect se déclenche dès la
    // première composition, donc avec `null` : sans ce garde-fou, chaque
    // ouverture du lecteur repréparait le flux qui venait de démarrer — et un
    // lien d'hébergeur supporte mal d'être redemandé. L'échec remontait alors à
    // `onPlayerError`, qui rend la main à la cascade : retour à la fiche et
    // nouvelle résolution des sources, sans que rien n'ait été demandé.
    var subsApplied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(subsFile) {
        if (subsFile == null && subsApplied == null) return@LaunchedEffect
        subsApplied = subsFile
        subtitleReloadAt = System.currentTimeMillis()
        controller.loadExternalSubtitle(subsFile)
    }
    DisposableEffect(Unit) { onDispose { subsViewModel.onLeave() } }

    // Version à afficher sur la pastille, ou null s'il n'y a rien à montrer :
    // porter la non-nullité dans la valeur évite de la revérifier plus bas.
    val chipVersion = updateVersion?.takeIf { updateChipFresh || controlsVisible }

    // Veille : uniquement sur une lecture en pause, et repoussée à chaque appui
    // (activityTick est incrémenté par le gestionnaire de touches racine).
    LaunchedEffect(isPlaying, screensaverDelay, activityTick) {
        screensaverOn = false
        // Jamais sur téléphone : le système y éteint l'écran de lui-même, et
        // l'affiche rebondissante n'a de sens que devant une télé qu'on a
        // laissée allumée.
        if (touchUi) return@LaunchedEffect
        if (isPlaying || screensaverDelay == ScreensaverDelay.NEVER) return@LaunchedEffect
        delay(screensaverDelay.minutes * 60_000L)
        screensaverOn = true
    }

    // Garde l'écran allumé pendant la veille, sinon la TV s'éteindrait avant
    // même qu'elle apparaisse. Borné : une pause oubliée ne doit pas laisser la
    // dalle allumée toute la nuit.
    LaunchedEffect(screensaverOn) {
        if (!screensaverOn) {
            // Sortie de veille : la couche disparaît et le focus retombe sur le
            // premier bouton de la barre, c'est-à-dire Retour. On le ramène sur
            // Lecture, sinon l'appui suivant quitte le film.
            if (controlsVisible) {
                delay(60)
                runCatching { playFocus.requestFocus() }
            }
            return@LaunchedEffect
        }
        playerView.keepScreenOn = true
        delay(PLAYER_SCREENSAVER_AWAKE_MS)
        playerView.keepScreenOn = false
    }

    /** Interrompt l'enchaînement : `ended` à false annule la coroutine en cours. */
    fun cancelAutoNext() {
        autoNextSeconds = null
        ended = false
    }

    // Fin d'un média : on le marque terminé (il sort de « Reprendre » et passe
    // en vu), puis on enchaîne l'épisode suivant après un décompte annulable.
    // Sans suite (film, fin de série) ou auto-play coupé : simple retour.
    LaunchedEffect(ended) {
        if (!ended) return@LaunchedEffect
        markFinished()

        if (suivant == null || !autoPlayNext) {
            onBack()
            return@LaunchedEffect
        }
        controlsVisible = true
        var remaining = PLAYER_AUTO_NEXT_SECONDS
        while (remaining > 0) {
            autoNextSeconds = remaining
            delay(1000)
            remaining--
        }
        autoNextSeconds = null
        onNextEpisode(suivant.tmdbId, suivant.season, suivant.episode)
    }

    // Le focus suit l'état : barre visible → bouton Lecture ; barre masquée avec
    // un bouton « Passer » → ce bouton ; sinon la couche de réveil plein écran.
    LaunchedEffect(controlsVisible, activeSkip != null, autoNextSeconds != null) {
        delay(60)
        runCatching {
            when {
                autoNextSeconds != null -> autoNextFocus.requestFocus()
                controlsVisible -> null
                activeSkip != null -> skipFocus.requestFocus()
                else -> wakeFocus.requestFocus()
            }
        }
        if (autoNextSeconds == null && controlsVisible) focusPlay()
    }

    // Mise en pause barre déjà affichée (touche média, OK sur un autre bouton
    // de la barre) : le focus revient sur Lecture/Pause, comme à l'affichage.
    // Pas au doigt, ni sous un menu ou un décompte, qui ont leur propre focus.
    LaunchedEffect(pausedByUser) {
        if (!pausedByUser || touchUi || !controlsVisible) return@LaunchedEffect
        if (dialog != null || autoNextSeconds != null) return@LaunchedEffect
        delay(60)
        focusPlay()
    }

    fun doSkip() {
        val m = media ?: return
        when (activeSkip) {
            SkipKind.INTRO -> m.intro.firstOrNull()?.endMs?.let { controller.seekTo(it) }
            // Passer le générique, c'est avoir fini le média : la suite, ou la
            // sortie s'il n'y en a pas (film, dernier épisode).
            SkipKind.CREDITS -> goToNextEpisode()
            null -> Unit
        }
    }

    /** Applique tout de suite une visée en attente, s'il y en a une. */
    fun commitScrub() {
        scrubTarget?.let { controller.seekTo(it) }
        scrubTarget = null
    }

    /**
     * Saut du mode seek barre masquée.
     *
     * Un appui franc saute **aussitôt** : c'est ce qu'on attend d'une flèche
     * devant l'image. Les répétitions d'un appui maintenu, elles, ne font que
     * cumuler la cible dans [scrubTarget] : vingt sauts par seconde
     * relanceraient vingt fois le chargement du segment HLS. La cible est
     * appliquée au relâchement (ou par le minuteur de visée, à défaut), en un
     * seul seekTo.
     */
    fun quickSeekBy(deltaMs: Long, repeat: Boolean) {
        val duration = controller.durationMs()
        val max = if (duration > 0) duration else Long.MAX_VALUE
        val target = ((scrubTarget ?: controller.positionMs()) + deltaMs).coerceIn(0L, max)
        if (repeat) {
            scrubTarget = target
        } else {
            scrubTarget = null
            controller.seekTo(target)
        }
        positionMs = target
        quickSeek.onSeek(forward = deltaMs > 0, repeat = repeat)
        quickSeekVisible = true
        quickSeekTick++
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // ── Pilotage au doigt ────────────────────────────────────────────
            //
            // Toute la chrome de ce lecteur se réveille sur un appui *touche* :
            // sur un téléphone, où il n'y en a aucune, elle était donc
            // inatteignable — ni pause, ni recherche, ni retour. Un simple
            // écouteur tactile suffit à la rendre accessible, et il ne gêne pas
            // la télécommande, qui n'émet pas d'événement de pointeur.
            .then(
                if (!isTouchUi) {
                    Modifier
                } else {
                    Modifier.pointerInput(Unit) {
                        detectTapGestures(
                            // Appui simple : montre la chrome, ou la range si
                            // elle est déjà là. C'est le geste attendu partout.
                            onTap = {
                                if (screensaverOn) {
                                    screensaverOn = false
                                    activityTick++
                                } else if (autoNextSeconds != null) {
                                    cancelAutoNext()
                                } else if (controlsVisible) {
                                    controlsVisible = false
                                } else {
                                    wake()
                                }
                            },
                            // Double appui : recule ou avance de 15 s selon la
                            // moitié touchée, sans passer par la barre — c'est
                            // le geste que tout lecteur mobile propose.
                            onDoubleTap = { offset ->
                                val backwards = offset.x < size.width / 2f
                                controller.seekBy(
                                    if (backwards) -PLAYER_SEEK_STEP_MS else PLAYER_SEEK_STEP_MS,
                                )
                                wake()
                            },
                        )
                    }
                },
            )
            // Pincement : écarter remplit l'écran, resserrer rend l'image
            // entière. Bloc séparé du précédent — deux détecteurs de gestes ne
            // cohabitent pas dans un même `pointerInput`.
            .then(
                if (!isTouchUi) {
                    Modifier
                } else {
                    Modifier.pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            // Seuil large : sous 5 %, c'est le tremblement de
                            // deux doigts posés, pas une intention.
                            if (zoom > 1.05f) zoomToFill = true
                            if (zoom < 0.95f) zoomToFill = false
                        }
                    }
                },
            )
            .onFocusChanged { anyFocused = it.hasFocus }
            .onPreviewKeyEvent { event ->
                // Écran de veille : la touche ne sert qu'à en sortir. OK et les
                // touches de lecture relancent en plus le film — revenir devant
                // sa TV et appuyer sur OK veut dire « reprends », pas « quitte ».
                //
                // Le KeyUp est avalé lui aussi (swallowUntilRelease) : la barre
                // de contrôles est déjà affichée sous la veille, et la fin de
                // l'appui atteignait son bouton focalisé — d'où le retour à la
                // fiche au lieu de la reprise.
                if (screensaverOn || swallowUntilRelease) {
                    when (event.type) {
                        KeyEventType.KeyDown -> {
                            if (screensaverOn) {
                                screensaverOn = false
                                activityTick++
                                if (event.key in RESUME_KEYS && !controller.isPlaying) {
                                    controller.togglePause()
                                }
                            }
                            swallowUntilRelease = true
                        }
                        else -> swallowUntilRelease = false
                    }
                    return@onPreviewKeyEvent true
                }
                // Fin d'un appui maintenu en mode seek : la cible cumulée par
                // les répétitions part maintenant, en un seul saut.
                if (event.type == KeyEventType.KeyUp && event.key in QUICK_SEEK_KEYS &&
                    quickSeekHeld.remove(event.key)
                ) {
                    // Fin de l'appui ayant sauté en mode seek : le KeyUp ne part
                    // vers aucun nœud, appui franc ou maintenu.
                    if (!controlsVisible && scrubTarget != null) commitScrub()
                    return@onPreviewKeyEvent true
                }
                if (event.type == KeyEventType.KeyUp && !controlsVisible &&
                    event.key in QUICK_SEEK_KEYS && scrubTarget != null
                ) {
                    commitScrub()
                    return@onPreviewKeyEvent true
                }
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                // Le combo exige des Droite **consécutifs** : toute autre touche
                // que les flèches horizontales et OK rompt la série.
                if (event.key !in QUICK_SEEK_KEYS && event.key !in CONFIRM_KEYS) {
                    quickSeek.reset()
                    quickSeekVisible = false
                }
                // Le panneau des épisodes se ferme avant tout le reste. Les
                // autres menus sont des `Dialog`, qui interceptent Retour eux-
                // mêmes ; celui-ci glisse dans la page et ne le fait pas — sans
                // cette ligne, Retour quitterait le lecteur avec le panneau
                // encore ouvert par-dessus.
                if (dialog == PlayerDialogKind.EPISODES && event.key in RETOUR_KEYS) {
                    dialog = null
                    return@onPreviewKeyEvent true
                }
                // Décompte en cours : la 1re touche l'interrompt, quelle qu'elle
                // soit — on ne subit pas l'enchaînement en réveillant les contrôles.
                if (autoNextSeconds != null) {
                    cancelAutoNext()
                    return@onPreviewKeyEvent true
                }
                // Capture en cours : OK relève la position, Retour abandonne.
                // Prioritaire sur tout le reste, y compris la mise en pause —
                // pendant qu'on chronomètre, OK ne peut vouloir dire qu'une
                // chose. Le KeyUp est avalé pour qu'il n'atteigne pas la barre
                // au moment où elle réapparaît.
                if (reportStep is ReportStep.Marking) {
                    when (event.key) {
                        in CONFIRM_KEYS -> {
                            reportViewModel.mark(controller.positionMs())
                            // Une intro se relève en deux bornes : tant que la
                            // seconde manque, ouvrir la modale la ferait
                            // apparaître vide par-dessus l'image qu'on est
                            // justement en train de chronométrer.
                            if (reportViewModel.step.value !is ReportStep.Marking) {
                                dialog = PlayerDialogKind.REPORT
                            }
                            swallowUntilRelease = true
                        }
                        Key.Back, Key.Escape -> reportViewModel.cancel()
                        // On doit pouvoir **se déplacer** pendant la capture :
                        // attendre qu'une intro qu'on connaît déjà se termine
                        // est absurde quand on peut aller directement au bon
                        // endroit. Deux granularités, mappées naturellement sur
                        // la croix : horizontal pour approcher, vertical pour
                        // ajuster à la seconde. Le timecode visé est affiché.
                        Key.DirectionLeft -> controller.seekBy(-PLAYER_SEEK_STEP_MS)
                        Key.DirectionRight -> controller.seekBy(PLAYER_SEEK_STEP_MS)
                        Key.DirectionDown -> controller.seekBy(-REPORT_FINE_STEP_MS)
                        Key.DirectionUp -> controller.seekBy(REPORT_FINE_STEP_MS)
                        else -> return@onPreviewKeyEvent true
                    }
                    positionMs = controller.positionMs()
                    return@onPreviewKeyEvent true
                }
                // Une touche média dit ce qu'elle veut, et le dit seule : elle
                // se traite donc **avant** la question de la barre. Elle réveille
                // les contrôles au passage, parce qu'on veut voir ce qu'on vient
                // de faire.
                if (event.key in MEDIA_TOGGLE_KEYS) {
                    controller.togglePause()
                    wake()
                    return@onPreviewKeyEvent true
                }
                if (!controlsVisible) {
                    // Combo « 3× Droite puis OK » : celui qui avance de trois
                    // crans d'affilée et valide aussitôt veut en finir avec
                    // l'épisode, pas le mettre en pause. Interrogé avant
                    // « Passer » : armé, le combo est une intention plus récente
                    // et plus explicite que la présence du bouton. Hors série ou
                    // sans suite connue, OK retombe sur la pause ci-dessous.
                    if (event.key in CONFIRM_KEYS) {
                        commitScrub()
                        quickSeekVisible = false
                        if (quickSeek.onConfirm() && hasNextEpisode) {
                            goToNextEpisode()
                            swallowUntilRelease = true
                            return@onPreviewKeyEvent true
                        }
                    }
                    // Exception au réveil : le bouton « Passer » est fait pour
                    // être utilisé barre masquée, et le focus lui est donné
                    // explicitement dans ce cas. Valider dessus doit donc
                    // l'actionner.
                    //
                    // Sans ce cas, l'appui était consommé pour réveiller la barre,
                    // le focus filait au bouton Lecture — et le KeyUp, lui, n'est
                    // pas consommé : il atterrissait sur ce bouton. Appuyer sur
                    // « Passer l'intro » mettait donc le film en pause sans rien
                    // passer, alors que le focus visuel était bien sur le bouton.
                    // D'où le swallowUntilRelease : la fin de l'appui ne doit
                    // atteindre personne.
                    if (activeSkip != null && event.key in CONFIRM_KEYS) {
                        doSkip()
                        swallowUntilRelease = true
                        return@onPreviewKeyEvent true
                    }
                    // Barre masquée, ←/→ : saut direct, sans réveiller les
                    // boutons. Les réveiller donnait le focus à la barre, et la
                    // flèche suivante partait vers « Reculer » au lieu de
                    // sauter, puis OK activait ce bouton au lieu de mettre en
                    // pause. Seul un retour léger (progression et temps visé)
                    // s'affiche ; la barre ne reparaît qu'à ↑/↓ ou OK.
                    //
                    // Télécommande seulement : sur téléphone les flèches
                    // viennent d'un clavier, et le geste reste celui d'avant.
                    val arrow = event.key.arrowAction(controlsVisible, anyFocused, touchUi)
                    if (arrow == PlayerArrowAction.QUICK_SEEK) {
                        quickSeekBy(
                            if (event.key == Key.DirectionRight) PLAYER_SEEK_STEP_MS else -PLAYER_SEEK_STEP_MS,
                            repeat = event.nativeKeyEvent.repeatCount > 0,
                        )
                        quickSeekHeld += event.key
                        return@onPreviewKeyEvent true
                    }
                    // Barre masquée : la 1re touche ne fait que réveiller les
                    // contrôles, elle n'est pas transmise aux boutons — sinon on
                    // déclencherait une action invisible pour l'utilisateur.
                    //
                    // Une exception, où l'intention ne fait aucun doute : **OK**.
                    // Sur une télécommande de TV, OK devant une image sans
                    // contrôles veut dire « mets en pause » ; obliger à un
                    // premier appui pour révéler la barre puis à un second pour
                    // agir fait payer deux gestes ce que l'utilisateur demandait
                    // au premier. (Les touches média, elles, sont traitées plus
                    // haut — elles n'ont pas à dépendre de la barre.)
                    if (event.key in CONFIRM_KEYS) {
                        controller.togglePause()
                        // OK va donner le focus au bouton Lecture en réveillant
                        // la barre, et le KeyUp — qui n'est pas consommé —
                        // l'atteindrait : la pause serait aussitôt annulée. Même
                        // piège que pour « Passer l'intro » juste au-dessus.
                        swallowUntilRelease = true
                    }
                    wake()
                    return@onPreviewKeyEvent true
                }
                // Barre visible : toute touche relance le minuteur, la navigation
                // reste gérée par les boutons focalisés. Une flèche qui navigue
                // entre les boutons n'est pas un saut : elle ne compte pas pour
                // le combo.
                quickSeek.reset()
                activityTick++
                // Barre affichée mais focus perdu : la flèche ramène le focus
                // sur Lecture/Pause au lieu de laisser Compose viser la barre de
                // progression, qui aurait pris ←/→ pour un réglage de dix
                // secondes.
                if (event.key.arrowAction(controlsVisible, anyFocused, touchUi) ==
                    PlayerArrowAction.FOCUS_PLAY
                ) {
                    runCatching { playFocus.requestFocus() }
                    return@onPreviewKeyEvent true
                }
                false
            },
    ) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { playerView })

        // Voile de démarrage : l'affiche tant que l'image n'est pas là.
        //
        // Résoudre une source et **jouer** sont deux attentes distinctes. La
        // première a son écran — celui de la diffusion — mais elle cède la place
        // dès que l'URL est connue, alors qu'ExoPlayer doit encore se remplir.
        // Entre les deux il ne restait qu'un écran noir : sur une source déjà en
        // cache, la résolution prend deux secondes et c'est l'attente du tampon
        // qu'on voit, sans rien pour dire qu'il se passe quelque chose.
        //
        // Le voile tombe à la **première image**, pas à `isPlaying` : le lecteur
        // se déclare jouant avant d'avoir décodé quoi que ce soit, et le noir
        // reparaissait alors une fraction de seconde.
        var premiereImage by remember(streamUrl) { mutableStateOf(false) }
        // `snapshotFlow` plutôt qu'une clé `positionMs` : la clé relançait l'effet,
        // et recomposait tout l'écran, à chaque tick de position. Ici, la lecture
        // se fait dans l'effet et il se termine à la première position non nulle.
        LaunchedEffect(streamUrl) {
            snapshotFlow { positionMs > 0 }.first { it }
            premiereImage = true
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = !premiereImage,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xFF080808)),
                contentAlignment = Alignment.Center,
            ) {
                if (posterUrl.isNotBlank()) {
                    fr.moovie.tv.ui.components.MoovieAsyncImage(
                        model = posterUrl,
                        contentDescription = title,
                        modifier = Modifier.size(width = 200.dp, height = 300.dp),
                    )
                }
            }
        }

        // Couche de réveil : cible de focus quand la barre est masquée. Elle
        // cesse d'être focalisable dès que la barre s'affiche, sinon la
        // recherche de focus du D-pad retomberait dessus au lieu des boutons.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(wakeFocus)
                .focusable(enabled = !controlsVisible),
        )

        // Titre du média, visible avec les contrôles (souris ou télécommande).
        AnimatedVisibility(
            visible = controlsVisible && !enPip,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            PlayerTitleOverlay(title = title, subtitle = subtitle, clock = clock)
            ReportMarkingBanner(reportStep, positionMs = { positionMs })
        }

        // Bouton « Passer l'intro / le générique », au-dessus de la barre pour
        // rester atteignable au D-pad quand les contrôles sont affichés.
        val skip = activeSkip
        if (skip != null && !enPip) {
            PlayerSkipButton(
                kind = skip,
                onClick = { doSkip() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = 48.dp,
                        bottom = when {
                            controlsVisible -> 128.dp
                            // Laisse la place au retour du mode seek, en bas.
                            quickSeekVisible -> 96.dp
                            else -> 48.dp
                        },
                    )
                    .focusRequester(skipFocus),
            )
        }

        // Retour visuel du mode seek : progression et temps visé, sans
        // aucun élément focalisable (voir [PlayerQuickSeekFeedback]).
        AnimatedVisibility(
            visible = quickSeekVisible && !controlsVisible && !enPip,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            PlayerQuickSeekFeedback(
                positionMs = scrubTarget ?: positionMs,
                durationMs = durationMs,
            )
        }

        // Pastille de mise à jour, en haut à droite (le titre occupe la gauche).
        // L'horloge occupe ce même coin : la pastille se pose alors *sous* elle,
        // sinon les deux se superposent et deviennent illisibles.
        if (chipVersion != null && !enPip) {
            PlayerUpdateChip(
                version = chipVersion,
                onClick = {
                    controller.pause()
                    onUpdateSelected()
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 48.dp, top = if (clock != null) 76.dp else 32.dp),
            )
        }

        // Décompte d'enchaînement, au-dessus de la barre de contrôles.
        autoNextSeconds?.takeIf { !enPip }?.let { seconds ->
            PlayerAutoNextCountdown(
                seconds = seconds,
                cancelFocus = autoNextFocus,
                onCancel = { cancelAutoNext() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 48.dp, bottom = 128.dp),
            )
        }

        AnimatedVisibility(
            visible = controlsVisible && !enPip,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            PlayerControlBar(
                isPlaying = isPlaying,
                // Lambdas : la position n'est lue que par la rangée de
                // progression de la barre, voir PlayerProgressRow.
                positionMs = { scrubTarget ?: positionMs },
                durationMs = { durationMs },
                scrubbing = scrubbing,
                bufferedMs = { bufferedMs },
                // Intro / générique repérés sur la barre, à la SponsorBlock.
                // Les mêmes bornes que les boutons « Passer » : rien de plus à
                // aller chercher, on cesse juste de les réserver aux boutons.
                segments = remember(media) { media?.toPlayerSegments().orEmpty() },
                showEpisodeButtons = pid?.isTv == true,
                canGoPrevious = pid != null && pid.isTv && pid.episode > 1,
                playFocus = playFocus,
                onBack = onBack,
                onTogglePause = { controller.togglePause() },
                onSeekBack = { controller.seekBy(-PLAYER_SEEK_STEP_MS) },
                onSeekForward = { controller.seekBy(PLAYER_SEEK_STEP_MS) },
                // OK, ou la barre qu'on quitte : dans les deux cas on applique
                // la visée sans attendre le délai. Sans visée en cours, il n'y a
                // rien à faire — surtout pas un saut sur place, qui coûterait un
                // rechargement de segment pour ne rien changer.
                onCommitScrub = {
                    scrubTarget?.let { controller.seekTo(it) }
                    scrubTarget = null
                },
                onNudgeScrub = { delta ->
                    val max = if (durationMs > 0) durationMs else Long.MAX_VALUE
                    scrubTarget = ((scrubTarget ?: positionMs) + delta).coerceIn(0L, max)
                },
                onPreviousEpisode = {
                    pid?.let { onNextEpisode(it.tmdbId, it.season, it.episode - 1) }
                },
                // Marqué vu, puis la suite (saison suivante comprise), ou la
                // sortie après le dernier épisode : voir [goToNextEpisode].
                onNextEpisode = { goToNextEpisode() },
                // Seulement sur une série, et seulement si l'on sait de
                // laquelle il s'agit : la clé de média porte l'identifiant TMDB.
                onOpenEpisodes = pid?.takeIf { it.isTv }?.let { { dialog = PlayerDialogKind.EPISODES } },
                onOpenSubtitles = { dialog = PlayerDialogKind.SUBTITLES },
                onOpenSettings = { dialog = PlayerDialogKind.SETTINGS },
                // **Reprendre sur la télé ce qui joue ici.** Null tant qu'aucun
                // récepteur ne répond : une icône inerte est une cible de trop.
                //
                // Seuls les Chromecast sont proposés, et non les téléviseurs
                // Moo-vie : ces derniers ne reçoivent pas un flux mais une
                // intention, qu'ils résolvent avec leurs propres sources. Passer
                // *cette* lecture-ci à une Moo-vie n'est donc pas le même geste,
                // et mérite mieux qu'un raccourci qui ferait croire à une
                // symétrie. La fiche, elle, propose bien les deux.
                onCast = castCibles.firstOrNull()?.let { premier ->
                    {
                        if (castCibles.size > 1) {
                            castChoix = castCibles
                        } else {
                            diffuseVers(premier)
                        }
                    }
                },
                onDownload = if (mediaKey.isNotBlank() && activeSource.url.isNotBlank()) {
                    {
                        // On cherche mieux avant de mettre en file : le fichier
                        // se garde, contrairement à la lecture qu'on a lancée
                        // vite. Voir bestDownloadStream — quelques secondes au
                        // plus, et le flux en cours sert de repli.
                        qualityScope.launch {
                        val (dlUrl, dlHoster, dlStream) = bestDownloadStream(
                            playingUrl = activeSource.url,
                            playingHoster = activeSource.hoster,
                            playingStream = PlayableStream(
                                url = streamUrl,
                                format = StreamFormat.UNKNOWN,
                                headers = headers,
                            ),
                            playingHeight = player.videoHeights().firstOrNull() ?: 0,
                            alternatives = alternatives,
                            language = activeSource.language.orEmpty(),
                            expectedMinutes = expectedMinutes.takeIf { it > 0 },
                        )
                        DownloadQueue.enqueue(
                            Download(
                                key = mediaKey,
                                title = title,
                                subtitle = subtitle,
                                imageUrl = posterUrl.takeIf { it.isNotBlank() },
                                // Déduits de la clé plutôt que laissés vides :
                                // un téléchargement sans titre d'origine ne sait
                                // plus dire de quelle série il vient.
                                tmdbId = parseMediaKey(mediaKey)?.tmdbId ?: 0,
                                isTv = parseMediaKey(mediaKey)?.isTv ?: false,
                                createdAt = System.currentTimeMillis(),
                                sourceUrl = dlUrl,
                                hoster = dlHoster,
                                language = activeSource.language.orEmpty(),
                            ),
                            dlStream,
                        )
                        }
                    }
                } else {
                    null
                },
                mediaKey = mediaKey,
                onReportSegment = if (canReport && (introMissing || creditsMissing)) {
                    {
                        reportViewModel.bind(pid, controller.durationMs())
                        reportViewModel.open(introMissing, creditsMissing)
                        dialog = PlayerDialogKind.REPORT
                    }
                } else {
                    null
                },
                onActivity = { activityTick++ },
                // Au doigt, la barre se manipule directement : toucher place la
                // lecture, glisser la déplace. Le mode « scrub » de la
                // télécommande — OK pour entrer, flèches pour viser, OK pour
                // valider — n'a pas d'équivalent tactile et laissait la barre
                // inerte. Null hors tactile : sur TV il rendrait la barre
                // sensible à un pointeur qui n'existe pas.
                onSeekToFraction = if (!isTouchUi) {
                    null
                } else {
                    { fraction ->
                        if (durationMs > 0) controller.seekTo((fraction * durationMs).toLong())
                    }
                },
                // Passage en vignette au doigt. Le geste d'accueil y mène déjà,
                // mais il faut le savoir : un bouton est ce qui **apprend** que
                // la fonction existe. Il se pose dans le créneau réservé aux
                // commandes de plateforme, la vignette n'existant pas ailleurs.
                trailing = {
                    if (pipDisponible) {
                        MoovieIconButton(
                            onClick = { (context as? Activity)?.let { Pip.entre(it) } },
                            icon = Icons.Default.PictureInPictureAlt,
                            contentDescription = stringResource(Res.string.player_pip),
                        )
                    }
                },
            )
        }

        // Plusieurs récepteurs : on demande lequel. Un seul ne se choisit pas —
        // la modale ne s'ouvre qu'à partir de deux, comme sur la fiche.
        if (castChoix.size > 1) {
            CastTargetDialog(
                targets = castChoix.map { CastTarget.Chromecast(it) },
                onPick = { cible ->
                    (cible as? CastTarget.Chromecast)?.let { diffuseVers(it.device) }
                },
                onDismiss = { castChoix = emptyList() },
            )
        }

        // La liste des épisodes, en panneau glissant. Hors PiP : la fenêtre y
        // fait quelques centimètres, et un panneau de quatre cents points la
        // recouvrirait entièrement.
        pid?.takeIf { it.isTv && !enPip }?.let { identite ->
            PlayerEpisodesPanel(
                visible = dialog == PlayerDialogKind.EPISODES,
                tmdbId = identite.tmdbId,
                saisonCourante = identite.season,
                episodeCourant = identite.episode,
                onJouer = { saison, numero ->
                    dialog = null
                    onNextEpisode(identite.tmdbId, saison, numero)
                },
                onFermer = { dialog = null },
            )
        }

        // La diffusion n'a pas pris : on le dit, et la lecture locale continue
        // là où elle était. Rester muet ferait croire à un bouton mort.
        if (castEchoue) {
            CastFailureDialog(onDismiss = { castEchoue = false })
        }

        // Sous-titres en ligne : la recherche ne part qu'à l'ouverture du menu.
        // Elle est gratuite, mais inutile tant que personne ne la demande — et à
        // ce moment-là le flux est prêt, donc sa cadence est connue.
        LaunchedEffect(dialog) {
            if (dialog == PlayerDialogKind.SUBTITLES && subsState.candidates.isEmpty()) {
                subsViewModel.load(mediaKey, title, controller.videoFps())
            }
        }

        // Le panneau des épisodes est rendu plus haut, dans la page : il n'a
        // rien à faire parmi les modales centrées.
        @Suppress("KotlinConstantConditions")
        when (dialog.takeIf { !enPip && it != PlayerDialogKind.EPISODES }) {
            PlayerDialogKind.EPISODES -> Unit
            PlayerDialogKind.SUBTITLES -> PlayerOptionsDialog(
                sections = listOf(
                    subtitleSection(tracks) { trackId ->
                        // Choisir une piste intégrée retire le sous-titre externe :
                        // les deux affichés ensemble se chevauchent.
                        subsViewModel.clear()
                        controller.selectSubtitle(trackId)
                        tracks = controller.tracks()
                        dialog = null
                    },
                    onlineSubtitleSection(subsState) { candidate ->
                        subsViewModel.pick(candidate)
                        dialog = null
                    },
                    // Le réglage garde la modale ouverte : on ajuste par appuis
                    // successifs, la refermer à chaque pas serait intenable.
                    subtitleSyncSection(
                        state = subsState,
                        onNudge = subsViewModel::nudge,
                        onReset = subsViewModel::resetTiming,
                    ),
                    subtitleFpsSection(subsState) { subsViewModel.assumeSubtitleFps(it) },
                ),
                onDismiss = { dialog = null },
            )
            PlayerDialogKind.REPORT -> PlayerOptionsDialog(
                sections = listOf(
                    reportSegmentSection(
                        step = reportStep,
                        onMark = { kind ->
                            // La capture se fait sur l'image : la modale doit
                            // disparaître, sinon on chronomètre à l'aveugle.
                            reportViewModel.startMarking(kind)
                            dialog = null
                            controlsVisible = false
                        },
                        onSend = reportViewModel::send,
                        onRedo = {
                            reportViewModel.open(introMissing, creditsMissing)
                        },
                    ),
                ),
                onDismiss = {
                    dialog = null
                    reportViewModel.cancel()
                },
            )
            PlayerDialogKind.SETTINGS -> PlayerOptionsDialog(
                sections = listOf(
                    speedSection(speed) {
                        speed = it
                        controller.setSpeed(it)
                        dialog = null
                    },
                    qualitySection(
                        qualityOptions(
                            currentHeights = player.videoHeights(),
                            alternatives = alternatives.filter { it.url != activeSource.url },
                            selected = quality,
                        ),
                    ) { id ->
                        QualityChoice.parse(id)?.let { applyQuality(it) }
                        dialog = null
                    },
                    audioSection(tracks) { trackId ->
                        controller.selectAudio(trackId)
                        tracks = controller.tracks()
                        // Retenu au niveau du *titre* : on choisit une langue
                        // pour une série, pas pour un épisode.
                        titleKey?.let { key ->
                            tracks.audio.firstOrNull { it.id == trackId }?.label?.let { label ->
                                exitScope.launch { progress.setAudioTrack(key, label) }
                            }
                        }
                        dialog = null
                    },
                    sourceSection(enabled = sourceLinks.size > 1) { dialog = PlayerDialogKind.SOURCES },
                ).filter { it.options.isNotEmpty() },
                onDismiss = { dialog = null },
            )
            PlayerDialogKind.SOURCES -> PlayerSourcesDialog(
                // Mémorisé : l'écran du lecteur se recompose à chaque avancée de
                // la position, et reclassait toutes les sources à chaque fois.
                sections = remember(sourceLinks, sourceHeights, sourceDead, activeSource) {
                    sourcePickerSections(
                        links = sourceLinks,
                        heights = sourceHeights,
                        dead = sourceDead,
                        currentUrl = activeSource.url,
                        preferred = activeSource.language,
                    )
                },
                switchingUrl = switchingUrl,
                failed = switchFailed,
                onPick = { switchSource(it) },
                onDismiss = {
                    // Fermer pendant une résolution l'annule : le flux ne doit pas
                    // changer après que l'utilisateur est passé à autre chose.
                    basculeGarde.annule()
                    switchingUrl = null
                    dialog = null
                },
            )
            null -> Unit
        }

        // Écran de veille : recouvre tout, y compris la barre de contrôles qui
        // reste ouverte en pause. Toute touche le referme et rend la main au
        // lecteur, toujours en pause.
        if (screensaverOn && !enPip) {
            MoovieScreensaver(
                posterUrl = posterUrl.takeIf { it.isNotBlank() },
                onDismiss = {
                    screensaverOn = false
                    activityTick++
                },
            )
        }

        // Repli après une bascule dont le nouveau flux n'a pas démarré : un mot,
        // sans boîte de dialogue, le temps de le lire.
        if (basculeRepli && !enPip) {
            Text(
                stringResource(Res.string.player_source_reverted),
                style = MaterialTheme.typography.labelLarge,
                color = Color(0xFFE0A0A0),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 140.dp, start = 32.dp, end = 32.dp),
            )
        }

        // Même mot que la modale des sources, pour une bascule lancée depuis le
        // menu Qualité : le flux en cours continue, mais le choix n'a pas abouti.
        if (echecQualite && !basculeRepli && !enPip && dialog != PlayerDialogKind.SOURCES) {
            Text(
                stringResource(Res.string.player_source_failed),
                style = MaterialTheme.typography.labelLarge,
                color = Color(0xFFE0A0A0),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 140.dp, start = 32.dp, end = 32.dp),
            )
        }
    }
}

/**
 * Les définitions que le flux courant annonce, de la plus haute à la plus basse.
 *
 * Lues à l'ouverture du menu plutôt que suivies en continu : elles ne changent
 * qu'au montage d'un média, et un écouteur de plus sur le lecteur serait un
 * écouteur de plus à défaire.
 */
private fun ExoPlayer.videoHeights(): List<Int> = runCatching {
    currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_VIDEO }
        .flatMap { group -> (0 until group.length).map { group.getTrackFormat(it).height } }
        .filter { it > 0 }
        .distinct()
        .sortedDescending()
}.getOrDefault(emptyList())

/** Simple préférence de piste audio ; un choix manuel (override) la devance. */
private fun androidx.media3.common.Player.applyPreferredAudioLanguage(language: String?) {
    trackSelectionParameters =
        trackSelectionParameters.buildUpon().setPreferredAudioLanguage(language).build()
}
