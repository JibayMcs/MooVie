package fr.moovie.tv.data.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.core.subtitles.model.SubtitleBackdrop
import fr.moovie.tv.core.subtitles.model.SubtitleColor
import fr.moovie.tv.core.subtitles.model.SubtitleSize
import fr.moovie.tv.core.subtitles.model.SubtitleStyle
import fr.moovie.tv.data.net.DohProvider
import fr.moovie.tv.data.store.preferencesStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Réglages utilisateur persistés. Tout ce qui doit être saisi/choisi par
 * l'utilisateur (clé TMDB, langue de stream, langue d'UI…) passe par ici.
 * À étendre par catégorie au fur et à mesure (sources, lecture, interface).
 */
class SettingsRepository {

    private val store = preferencesStore("moovie_settings")

    /**
     * Un réglage n'émet que lorsque **sa** valeur change.
     *
     * Le magasin réémet tout son contenu à chaque écriture, quelle que soit la
     * clé touchée. Sans filtre, régler la taille des sous-titres réveillait le
     * `combine(dohEnabled, dohProvider)` des points d'entrée, qui rappelait
     * `AppDns.configure` : client DoH reconstruit, cache DNS vidé, pour un
     * réglage sans aucun rapport.
     */
    private fun <T> setting(read: (Preferences) -> T): Flow<T> =
        store.data.map(read).distinctUntilChanged()

    val tmdbApiKey: Flow<String> =
        setting { it[TMDB_API_KEY].orEmpty() }

    /**
     * L'installation a-t-elle été menée à son terme ?
     *
     * **Pourquoi une réponse à part, alors que la clé TMDB semblait suffire.**
     * Elle a suffi tant que l'installation ne demandait que cette clé : l'écran
     * se refermait sur la première saisie, et « avoir une clé » valait « avoir
     * fini ». Le parcours pose maintenant d'autres questions après elle — la
     * langue des flux, la lecture, le profil — et une clé saisie ne dit plus
     * rien de celles-là. Sans ce drapeau, l'application se serait rouverte sur
     * l'accueil au premier redémarrage, en sautant tout ce qui suit la clé.
     *
     * **Absent vaut « oui » quand une clé existe déjà.** C'est la migration, et
     * elle tient en une ligne parce qu'elle décrit exactement ce qu'on sait
     * d'une installation d'avant : personne n'a jamais répondu à ce parcours,
     * mais quelqu'un a bien configuré cette application. La renvoyer dans un
     * questionnaire au premier lancement de la mise à jour aurait été une
     * punition pour être resté.
     */
    val onboardingDone: Flow<Boolean> =
        setting { it[ONBOARDING_DONE] ?: it[TMDB_API_KEY].orEmpty().isNotBlank() }

    suspend fun setOnboardingDone(value: Boolean) =
        store.edit { it[ONBOARDING_DONE] = value }

    val streamLanguage: Flow<StreamLanguage> =
        setting {
            runCatching { StreamLanguage.valueOf(it[STREAM_LANGUAGE] ?: "VF") }
                .getOrDefault(StreamLanguage.VF)
        }

    /** Providers désactivés par l'utilisateur (par défaut : aucun). */
    val disabledProviders: Flow<Set<String>> =
        setting { prefs ->
            prefs[DISABLED_PROVIDERS]?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
        }

    /**
     * Ordre de priorité des providers (les premiers sont joués en premier).
     * Les providers absents de la liste passent en fin, dans l'ordre du registre.
     */
    val providerOrder: Flow<List<String>> =
        setting { prefs ->
            prefs[PROVIDER_ORDER]?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
        }

    /** DoH activé (par défaut oui : nécessaire au contournement du blocage FAI). */
    val dohEnabled: Flow<Boolean> =
        setting { it[DOH_ENABLED] ?: true }

    /** Résolveur DoH choisi (par défaut Cloudflare). */
    val dohProvider: Flow<DohProvider> =
        setting {
            runCatching { DohProvider.valueOf(it[DOH_PROVIDER] ?: "CLOUDFLARE") }
                .getOrDefault(DohProvider.CLOUDFLARE)
        }

    /** Boutons « Passer l'intro / le générique » (TheIntroDB) — activés par défaut. */
    val skipIntroOutro: Flow<Boolean> =
        setting { it[SKIP_INTRO_OUTRO] ?: true }

    suspend fun setSkipIntroOutro(value: Boolean) =
        store.edit { it[SKIP_INTRO_OUTRO] = value }

    /**
     * Masque les cartes de statistiques de l'historique — activé par défaut :
     * la page s'ouvre sur la grille pleine hauteur, les stats ne sont qu'un
     * bonus qu'on va chercher.
     */
    val hideHistoryWidgets: Flow<Boolean> =
        setting { it[HIDE_HISTORY_WIDGETS] ?: true }

    suspend fun setHideHistoryWidgets(value: Boolean) =
        store.edit { it[HIDE_HISTORY_WIDGETS] = value }

    /**
     * Animation de lancement — **inactive par défaut**.
     *
     * Elle se pose *au-dessus* de l'app pendant que l'accueil charge, elle ne
     * retarde donc rien. Reste qu'on la revoit à chaque ouverture : au bout de
     * la centième, aller droit au but est le comportement qu'on attend, et une
     * app se juge sur son millième lancement plutôt que sur le premier. Ceux qui
     * la veulent l'activent ; l'inverse imposait un détour par les réglages à
     * tout le monde.
     */
    val splashAnimation: Flow<Boolean> =
        setting { it[SPLASH_ANIMATION] ?: false }

    suspend fun setSplashAnimation(value: Boolean) =
        store.edit { it[SPLASH_ANIMATION] = value }

    /** Fréquence de vérification des mises à jour (30 min par défaut). */
    val updateInterval: Flow<UpdateInterval> =
        setting {
            runCatching { UpdateInterval.valueOf(it[UPDATE_INTERVAL] ?: "M30") }
                .getOrDefault(UpdateInterval.M30)
        }

    suspend fun setUpdateInterval(value: UpdateInterval) =
        store.edit { it[UPDATE_INTERVAL] = value.name }

    /**
     * Recevoir aussi les préversions (« release candidates »).
     *
     * **Inactif par défaut**, et ce n'est pas de la timidité : une rc est
     * publiée précisément parce qu'elle n'a pas encore été éprouvée sur du
     * vrai matériel. L'activer, c'est accepter d'être celui qui l'éprouve.
     *
     * Sans lui, tester une préversion imposait de la télécharger et de
     * l'installer à la main sur chaque appareil — au point qu'on était tenté de
     * publier une version finale rien que pour pouvoir l'essayer, ce qui la
     * mettait chez tout le monde avant le moindre test. C'est ce nœud-là que ce
     * réglage dénoue.
     *
     * Repasser au canal stable ne désinstalle rien : on garde la préversion en
     * place jusqu'à ce que la version définitive la dépasse, ce que la
     * comparaison de versions sait faire.
     */
    val updatePrereleases: Flow<Boolean> =
        setting { it[UPDATE_PRERELEASES] ?: false }

    suspend fun setUpdatePrereleases(value: Boolean) =
        store.edit { it[UPDATE_PRERELEASES] = value }

    /** Délai avant l'écran de veille en pause (15 min par défaut). */
    val screensaverDelay: Flow<ScreensaverDelay> =
        setting {
            runCatching { ScreensaverDelay.valueOf(it[SCREENSAVER_DELAY] ?: "M15") }
                .getOrDefault(ScreensaverDelay.M15)
        }

    suspend fun setScreensaverDelay(value: ScreensaverDelay) =
        store.edit { it[SCREENSAVER_DELAY] = value.name }

    /** Enchaînement automatique de l'épisode suivant en fin de lecture. */
    val autoPlayNext: Flow<Boolean> =
        setting { it[AUTO_PLAY_NEXT] ?: true }

    suspend fun setAutoPlayNext(value: Boolean) =
        store.edit { it[AUTO_PLAY_NEXT] = value }

    /**
     * Date et heure en haut du lecteur. Activées par défaut : devant un film,
     * savoir l'heure sans sortir de l'app est précisément ce qu'on cherche.
     */
    val playerClock: Flow<Boolean> =
        setting { it[PLAYER_CLOCK] ?: true }

    suspend fun setPlayerClock(value: Boolean) =
        store.edit { it[PLAYER_CLOCK] = value }

    /**
     * Bande-annonce lancée d'elle-même dans le fond de la fiche.
     *
     * Activée par défaut, mais coupable : elle démarre une lecture que personne
     * n'a demandée, et sur une box de 2017 comme sur une connexion partagée,
     * c'est un coût qu'il faut pouvoir refuser. Le bouton « Bande-annonce »,
     * lui, reste là quel que soit ce réglage — c'est l'automatisme qu'on
     * désactive, pas la fonctionnalité.
     */
    val trailerAutoplay: Flow<Boolean> =
        setting { it[TRAILER_AUTOPLAY] ?: true }

    suspend fun setTrailerAutoplay(value: Boolean) =
        store.edit { it[TRAILER_AUTOPLAY] = value }

    /**
     * Son de l'aperçu, distinct de l'aperçu lui-même.
     *
     * Deux réglages parce que ce sont deux gênes différentes : l'image qui
     * bouge coûte du décodage, le son qui démarre seul se remarque dans une
     * pièce. On peut vouloir garder le décor animé en silence, et c'est le
     * reproche le plus courant fait à ce genre d'interface.
     *
     * Sans effet hors du bureau : l'aperçu reste muet à la télécommande et au
     * doigt, où rien ne signale qu'on est là pour l'entendre.
     *
     * **Inactif par défaut**, contrairement à l'aperçu lui-même. Une image qui
     * s'anime dans un fond se remarque à peine ; du son qui part tout seul
     * s'entend dans toute la pièce, et se subit — d'autant qu'on peut être en
     * train d'écouter autre chose. Qui le veut l'active ; l'inverse imposait la
     * surprise à tout le monde une fois.
     */
    val trailerSound: Flow<Boolean> =
        setting { it[TRAILER_SOUND] ?: false }

    suspend fun setTrailerSound(value: Boolean) =
        store.edit { it[TRAILER_SOUND] = value }

    /**
     * Vidéo du lecteur rendue dans une `TextureView` plutôt que dans une
     * `SurfaceView`. **Inactive par défaut**, et réservée à Android.
     *
     * Sur certaines box (Amlogic, Realtek), le décodeur matériel envoie l'image
     * sur un plan vidéo que le compositeur ne voit pas : une ambiance lumineuse
     * qui capture l'écran reçoit alors du noir. La `TextureView` passe la vidéo
     * par une copie GPU, capturable, au prix de la HDR et du mode tunnel. D'où
     * un réglage coupé par défaut, qui ne coûte rien à qui n'en a pas besoin.
     */
    val ambientCompatibleVideo: Flow<Boolean> =
        setting { it[AMBIENT_COMPATIBLE_VIDEO] ?: false }

    suspend fun setAmbientCompatibleVideo(value: Boolean) =
        store.edit { it[AMBIENT_COMPATIBLE_VIDEO] = value }

    suspend fun setDohEnabled(value: Boolean) =
        store.edit { it[DOH_ENABLED] = value }

    suspend fun setDohProvider(value: DohProvider) =
        store.edit { it[DOH_PROVIDER] = value.name }

    /**
     * Clé TheIntroDB, propre à **l'utilisateur**.
     *
     * Elle identifie un contributeur : ses signalements comptent dix fois plus
     * dans la moyenne qui lui est servie. Elle se saisit donc ici, comme celle
     * de TMDB. Facultative — sans elle la lecture des
     * segments fonctionne, seul le signalement est fermé.
     */
    val introDbApiKey: Flow<String> = setting { it[INTRODB_API_KEY].orEmpty() }

    suspend fun setIntroDbApiKey(value: String) =
        store.edit { it[INTRODB_API_KEY] = value }

    /**
     * Efface les identifiants OpenSubtitles d'une version précédente.
     *
     * Le compte et la connexion ont disparu : plus rien ne les lit. Mais le
     * magasin les garde tant qu'on ne les retire pas, mot de passe en clair
     * compris si « rester connecté » était coché. Appelé au démarrage ; sans
     * effet quand il n'y a rien à effacer.
     */
    suspend fun purgeLegacyOsAccount() = store.edit {
        listOf("os_username", "os_password", "os_remember", "os_token", "os_token_at")
            .forEach { name ->
                it.remove(stringPreferencesKey(name))
                it.remove(booleanPreferencesKey(name))
                it.remove(longPreferencesKey(name))
            }
    }

    /**
     * Langues de sous-titres recherchées, **dans l'ordre de préférence**.
     *
     * L'ordre n'est pas décoratif : c'est lui que le classement des candidats
     * suit en premier critère. La première langue de la liste passe donc avant
     * toutes les autres, quelle que soit la popularité du sous-titre.
     */
    val subtitleLanguages: Flow<List<String>> = setting { prefs ->
        prefs[SUBTITLE_LANGUAGES]?.split(',')?.filter { it.isNotBlank() }
            ?: listOf("fr", "en")
    }

    suspend fun setSubtitleLanguages(value: List<String>) =
        store.edit { it[SUBTITLE_LANGUAGES] = value.joinToString(",") }

    /**
     * Apparence des sous-titres, recomposée depuis trois clés indépendantes.
     *
     * Trois clés plutôt qu'une chaîne sérialisée : chacune se relit seule, et
     * une valeur devenue inconnue (un enum renommé, une sauvegarde d'une version
     * ultérieure) retombe sur son défaut **sans emporter les deux autres**.
     */
    val subtitleStyle: Flow<SubtitleStyle> = setting { prefs ->
        SubtitleStyle(
            size = prefs[SUBTITLE_SIZE].toEnum(SubtitleSize.entries, SubtitleStyle.Default.size),
            color = prefs[SUBTITLE_COLOR].toEnum(SubtitleColor.entries, SubtitleStyle.Default.color),
            backdrop = prefs[SUBTITLE_BACKDROP]
                .toEnum(SubtitleBackdrop.entries, SubtitleStyle.Default.backdrop),
        )
    }

    suspend fun setSubtitleSize(value: SubtitleSize) =
        store.edit { it[SUBTITLE_SIZE] = value.name }

    suspend fun setSubtitleColor(value: SubtitleColor) =
        store.edit { it[SUBTITLE_COLOR] = value.name }

    suspend fun setSubtitleBackdrop(value: SubtitleBackdrop) =
        store.edit { it[SUBTITLE_BACKDROP] = value.name }

    suspend fun setTmdbApiKey(value: String) =
        store.edit { it[TMDB_API_KEY] = value.trim() }

    suspend fun setStreamLanguage(value: StreamLanguage) =
        store.edit { it[STREAM_LANGUAGE] = value.name }

    suspend fun setProviderEnabled(name: String, enabled: Boolean) =
        store.edit { prefs ->
            val current = prefs[DISABLED_PROVIDERS]?.split(',')?.filter { it.isNotBlank() }?.toMutableSet()
                ?: mutableSetOf()
            if (enabled) current.remove(name) else current.add(name)
            prefs[DISABLED_PROVIDERS] = current.joinToString(",")
        }

    suspend fun setProviderOrder(order: List<String>) =
        store.edit { it[PROVIDER_ORDER] = order.joinToString(",") }

    private companion object {
        val TMDB_API_KEY = stringPreferencesKey("tmdb_api_key")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val STREAM_LANGUAGE = stringPreferencesKey("stream_language")
        val DISABLED_PROVIDERS = stringPreferencesKey("disabled_providers")
        val PROVIDER_ORDER = stringPreferencesKey("provider_order")
        val DOH_ENABLED = booleanPreferencesKey("doh_enabled")
        val DOH_PROVIDER = stringPreferencesKey("doh_provider")
        val SKIP_INTRO_OUTRO = booleanPreferencesKey("skip_intro_outro")
        val HIDE_HISTORY_WIDGETS = booleanPreferencesKey("hide_history_widgets")
        val SPLASH_ANIMATION = booleanPreferencesKey("splash_animation")
        val AUTO_PLAY_NEXT = booleanPreferencesKey("auto_play_next")
        val PLAYER_CLOCK = booleanPreferencesKey("player_clock")
        val TRAILER_AUTOPLAY = booleanPreferencesKey("trailer_autoplay")
        val TRAILER_SOUND = booleanPreferencesKey("trailer_sound")
        val AMBIENT_COMPATIBLE_VIDEO = booleanPreferencesKey("ambient_compatible_video")
        val UPDATE_PRERELEASES = booleanPreferencesKey("update_prereleases")
        val UPDATE_INTERVAL = stringPreferencesKey("update_interval")
        val SCREENSAVER_DELAY = stringPreferencesKey("screensaver_delay")
        val INTRODB_API_KEY = stringPreferencesKey("introdb_api_key")
        val SUBTITLE_LANGUAGES = stringPreferencesKey("subtitle_languages")
        val SUBTITLE_SIZE = stringPreferencesKey("subtitle_size")
        val SUBTITLE_COLOR = stringPreferencesKey("subtitle_color")
        val SUBTITLE_BACKDROP = stringPreferencesKey("subtitle_backdrop")
    }
}

/**
 * Relit un enum enregistré par son nom, et retombe sur [fallback] si ce nom ne
 * désigne plus rien.
 *
 * `valueOf` lève sur une valeur inconnue, et une exception ici se produirait
 * *dans le flux des réglages* : tout ce qui les collecte tomberait avec. Le cas
 * n'est pas théorique — une sauvegarde importée depuis une version plus récente
 * porte des noms que celle-ci ne connaît pas encore.
 */
private fun <T : Enum<T>> String?.toEnum(values: List<T>, fallback: T): T =
    values.firstOrNull { it.name == this } ?: fallback
