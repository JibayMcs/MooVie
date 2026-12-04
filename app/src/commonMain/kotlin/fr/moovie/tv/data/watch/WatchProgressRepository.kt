package fr.moovie.tv.data.watch

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.moovie.tv.data.store.ActiveProfile
import fr.moovie.tv.data.sync.MoovieClock
import fr.moovie.tv.data.store.STORE_WATCH
import fr.moovie.tv.data.store.preferencesStore
import fr.moovie.tv.data.store.profileStoreName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val RESUME_PREFIX = "resume:"
private const val SEEN_PREFIX = "seen:"

/**
 * Horodatage de la dernière décision sur un « vu », **retrait compris**.
 *
 * C'est la pierre tombale : démarquer efface `seen:` mais écrit ici, si bien que
 * l'absence devient datable. Sans elle, une fusion ne peut pas distinguer
 * « démarqué hier » de « jamais connu », et doit choisir l'union — l'épisode
 * qu'on vient de démarquer ressuscite au premier import.
 *
 * Aucune migration : une donnée d'avant n'a pas de clé ici, se lit donc à 0, et
 * n'importe quelle décision explicite l'emporte.
 */
private const val SEEN_AT_PREFIX = "seenat:"
private const val LATER_PREFIX = "later:"

/**
 * Pierres tombales de la reprise et de la liste.
 *
 * Ces deux-là portent déjà leur date de *présence* — `ResumeEntry.updatedAt`,
 * `WatchlistEntry.addedAt` — il ne manquait que celle du retrait. On n'écrit
 * donc ici qu'en enterrant, et on efface la pierre en cas de retour : une clé
 * n'est jamais à la fois présente et enterrée.
 */
private const val RESUME_AT_PREFIX = "resumeat:"

/** Voir [RESUME_AT_PREFIX]. */
private const val LATER_AT_PREFIX = "laterat:"
private const val HIST_PREFIX = "hist:"

/**
 * Date de retrait d'une ligne d'historique — la pierre tombale qui manquait.
 *
 * `seen:`, `resume:` et `later:` en avaient une ; l'historique, non. Sa fusion
 * faisait donc l'**union pure** de deux listes, si bien qu'une ligne supprimée
 * ici revenait au premier import depuis un appareil qui l'avait encore. Le
 * symptôme désignait la synchro — Backblaze, le chiffrement, l'horloge — alors
 * que le fichier arrivait parfaitement : c'est la règle de fusion qui n'avait
 * aucun moyen de distinguer « supprimé » de « pas encore vu ».
 */
private const val HIST_AT_PREFIX = "histat:"
private const val META_PREFIX = "meta:"
private const val AUDIO_PREFIX = "audio:"

/**
 * Part du média au-delà de laquelle on le tient pour terminé.
 *
 * Le seuil était de **10 secondes** restantes, et c'est trop tard pour à peu
 * près tout le monde : un film qu'on arrête au générique de fin, un épisode
 * qu'on quitte pendant le résumé de la semaine prochaine, un flux d'hébergeur
 * qui s'arrête deux secondes avant la fin — aucun n'atteignait ces dix
 * secondes, et aucun n'était donc marqué vu. Le seul chemin qui fonctionnait
 * était la fin de lecture atteinte pour de bon, ou le bouton « Suivant ».
 *
 * 8 % restants, c'est-à-dire les quatre dernières minutes d'un épisode de
 * cinquante, ou les dix dernières d'un film de deux heures : la durée d'un
 * générique de fin, précisément ce qu'on ne regarde pas.
 */
private const val FINISHED_AT = 0.92

/** Plancher du seuil : sur un média court, 8 % ne font que quelques secondes. */
private const val FINISHED_MARGIN_MS = 10_000

private val EPISODE_SUFFIX = Regex("""s(\d+)e(\d+)""")

/**
 * En dessous de cette durée, ce qui a joué n'était pas le média.
 *
 * Une source peut répondre par une courte vidéo de remplacement (un message
 * d'erreur, un logo d'hébergeur, quelques dizaines de secondes). Jouée jusqu'au
 * bout, elle passait ici pour un épisode terminé : l'épisode était marqué vu
 * sans que personne ne l'ait regardé, et disparaissait de « Reprendre ».
 *
 * Deux minutes : aucune de ces vidéos n'y arrive, aucun épisode n'est en dessous.
 */
internal const val FINISHED_MIN_DURATION_MS = 2 * 60_000L

/**
 * Le média est-il terminé ? Voir [FINISHED_AT] et [FINISHED_MIN_DURATION_MS].
 *
 * `internal` pour que le seuil soit vérifiable sans passer par un magasin.
 */
internal fun isFinished(positionMs: Long, durationMs: Long): Boolean =
    durationMs >= FINISHED_MIN_DURATION_MS &&
        (positionMs >= durationMs - FINISHED_MARGIN_MS || positionMs >= durationMs * FINISHED_AT)

/**
 * Suivi de lecture : reprise (position + métadonnées) et statut vu/non vu.
 * Un contenu terminé (voir [isFinished]) quitte la reprise et passe
 * automatiquement en « vu ».
 */
class WatchProgressRepository(
    /**
     * Profil servi. Le défaut couvre tous les appels de l'UI ; seul l'export le
     * précise, pour lire un profil qui n'est pas l'actif sans avoir à basculer
     * dessus — basculer aurait fait clignoter l'écran de tout le monde.
     */
    profileId: String = ActiveProfile.id,
) {

    private val store = preferencesStore(profileStoreName(STORE_WATCH, profileId))
    private val json = Json { ignoreUnknownKeys = true }

    /** Contenus en cours, du plus récent au plus ancien. */
    val continueWatching: Flow<List<ResumeEntry>> = store.data.map { prefs ->
        prefs.asMap().mapNotNull { (k, v) ->
            if (!k.name.startsWith(RESUME_PREFIX)) return@mapNotNull null
            runCatching { json.decodeFromString<ResumeEntry>(v as String) }.getOrNull()
        }
            // `queued` : un épisode jamais commencé, posé là parce qu'on vient
            // de finir le précédent. Sans lui, la série quittait le rail au
            // moment même où l'on venait d'avancer dedans.
            .filter { it.positionMs > 0 || it.queued }
            .sortedByDescending { it.updatedAt }
    }.flowOn(Dispatchers.Default).distinctUntilChanged()

    /** Clés marquées comme vues ("movie:<id>", "tv:<id>:s<S>e<E>"). */
    val watched: Flow<Set<String>> = store.data.map { prefs ->
        prefs.asMap().keys
            .filter { it.name.startsWith(SEEN_PREFIX) }
            .map { it.name.removePrefix(SEEN_PREFIX) }
            .toSet()
    }.flowOn(Dispatchers.Default).distinctUntilChanged()

    /** Titres mis de côté, de l'ajout le plus récent au plus ancien. */
    /**
     * Horodatage par clé, y compris pour ce qui a été démarqué : c'est ce qui
     * voyage dans la sauvegarde et permet à la fusion de trancher.
     */
    suspend fun watchedAt(): Map<String, Long> = store.data.first().asMap()
        .mapNotNull { (k, v) ->
            if (!k.name.startsWith(SEEN_AT_PREFIX)) return@mapNotNull null
            (v as? Long)?.let { k.name.removePrefix(SEEN_AT_PREFIX) to it }
        }.toMap()

    /** Dates de retrait des reprises — voir [RESUME_AT_PREFIX]. */
    suspend fun resumeRemovedAt(): Map<String, Long> = stamps(RESUME_AT_PREFIX)

    /** Dates de retrait de la liste « à voir ». */
    suspend fun watchlistRemovedAt(): Map<String, Long> = stamps(LATER_AT_PREFIX)

    /** Dates de retrait de l'historique. */
    suspend fun historyRemovedAt(): Map<String, Long> = stamps(HIST_AT_PREFIX)

    private suspend fun stamps(prefix: String): Map<String, Long> = store.data.first().asMap()
        .mapNotNull { (k, v) ->
            if (!k.name.startsWith(prefix)) return@mapNotNull null
            (v as? Long)?.let { k.name.removePrefix(prefix) to it }
        }.toMap()

    val watchlist: Flow<List<WatchlistEntry>> = store.data.map { prefs ->
        prefs.asMap().mapNotNull { (k, v) ->
            if (!k.name.startsWith(LATER_PREFIX)) return@mapNotNull null
            runCatching { json.decodeFromString<WatchlistEntry>(v as String) }.getOrNull()
        }.sortedByDescending { it.addedAt }
    }.flowOn(Dispatchers.Default).distinctUntilChanged()

    /** Historique de visionnage, du plus récent au plus ancien. */
    val history: Flow<List<HistoryEntry>> = store.data.map { prefs ->
        prefs.asMap().mapNotNull { (k, v) ->
            if (!k.name.startsWith(HIST_PREFIX)) return@mapNotNull null
            runCatching { json.decodeFromString<HistoryEntry>(v as String) }.getOrNull()
        }.sortedByDescending { it.watchedAt }
    }.flowOn(Dispatchers.Default).distinctUntilChanged()

    /**
     * Mémorise le nom, l'image et les genres d'un titre, relevés à l'ouverture
     * de sa fiche. Voir [TitleMeta] pour le pourquoi de cette table à part.
     */
    suspend fun rememberTitle(titleKey: String, meta: TitleMeta) {
        store.edit { it[stringPreferencesKey(META_PREFIX + titleKey)] = json.encodeToString(meta) }
    }

    /**
     * Retire une ligne de l'historique (sans toucher au statut vu).
     *
     * Le retrait est **daté** : voir [HIST_AT_PREFIX]. Sans cette date, la
     * fusion ne peut pas savoir que l'absence est une décision, et l'entrée
     * revient à la synchro suivante.
     */
    suspend fun removeFromHistory(key: String, now: Long = MoovieClock.now()) {
        store.edit {
            it.remove(stringPreferencesKey(HIST_PREFIX + key))
            it[longPreferencesKey(HIST_AT_PREFIX + key)] = now
        }
    }

    /** Fiches mémorisées, pour l'export. */
    suspend fun titles(): Map<String, TitleMeta> = store.data.first().asMap()
        .mapNotNull { (k, v) ->
            if (!k.name.startsWith(META_PREFIX)) return@mapNotNull null
            val meta = runCatching { json.decodeFromString<TitleMeta>(v as String) }.getOrNull()
            meta?.let { k.name.removePrefix(META_PREFIX) to it }
        }
        .toMap()

    /** Pistes audio retenues, par titre, pour l'export. */
    suspend fun audioTracks(): Map<String, String> = store.data.first().asMap()
        .mapNotNull { (k, v) ->
            if (!k.name.startsWith(AUDIO_PREFIX)) return@mapNotNull null
            (v as? String)?.takeIf { it.isNotBlank() }?.let { k.name.removePrefix(AUDIO_PREFIX) to it }
        }
        .toMap()

    /**
     * Réécrit tout le suivi d'un coup, à l'import.
     *
     * On efface avant d'écrire : `mergeBackup` rend l'**état final voulu**, que
     * l'utilisateur ait choisi de fusionner ou de remplacer. Repartir de zéro
     * évite qu'une entrée que la fusion a écartée survive faute d'être écrasée.
     * Les fiches ([TitleMeta]) échappent au ménage : elles ne coûtent rien et
     * portent les affiches de l'historique.
     */
    suspend fun replaceAll(
        resume: List<ResumeEntry>,
        watchlist: List<WatchlistEntry>,
        watched: Set<String>,
        history: List<HistoryEntry>,
        audioTracks: Map<String, String>,
        titles: Map<String, TitleMeta> = emptyMap(),
        /** Horodatages fusionnés, retraits compris — voir [SEEN_AT_PREFIX]. */
        watchedAt: Map<String, Long> = emptyMap(),
        /** Dates de retrait fusionnées — voir [RESUME_AT_PREFIX]. */
        resumeRemovedAt: Map<String, Long> = emptyMap(),
        watchlistRemovedAt: Map<String, Long> = emptyMap(),
        historyRemovedAt: Map<String, Long> = emptyMap(),
    ) {
        store.edit { prefs ->
            prefs.asMap().keys
                .filter { key ->
                    listOf(
                        RESUME_PREFIX, RESUME_AT_PREFIX, SEEN_PREFIX, SEEN_AT_PREFIX,
                        LATER_PREFIX, LATER_AT_PREFIX, HIST_PREFIX, HIST_AT_PREFIX,
                        AUDIO_PREFIX,
                    )
                        .any { key.name.startsWith(it) }
                }
                .forEach { prefs.remove(it) }

            resume.forEach { prefs[stringPreferencesKey(RESUME_PREFIX + it.key)] = json.encodeToString(it) }
            watchlist.forEach { prefs[stringPreferencesKey(LATER_PREFIX + it.key)] = json.encodeToString(it) }
            watched.forEach { prefs[booleanPreferencesKey(SEEN_PREFIX + it)] = true }
            // Les pierres tombales survivent au ménage : une clé démarquée n'a
            // plus de `seen:` mais garde sa date, sans quoi la fusion suivante
            // la ressusciterait.
            watchedAt.forEach { (k, at) -> prefs[longPreferencesKey(SEEN_AT_PREFIX + k)] = at }
            resumeRemovedAt.forEach { (k, at) -> prefs[longPreferencesKey(RESUME_AT_PREFIX + k)] = at }
            watchlistRemovedAt.forEach { (k, at) -> prefs[longPreferencesKey(LATER_AT_PREFIX + k)] = at }
            historyRemovedAt.forEach { (k, at) -> prefs[longPreferencesKey(HIST_AT_PREFIX + k)] = at }
            history.forEach { prefs[stringPreferencesKey(HIST_PREFIX + it.key)] = json.encodeToString(it) }
            audioTracks.forEach { (k, v) -> prefs[stringPreferencesKey(AUDIO_PREFIX + k)] = v }
            titles.forEach { (k, v) -> prefs[stringPreferencesKey(META_PREFIX + k)] = json.encodeToString(v) }
        }
    }

    /** Position sauvegardée en ms (0 si aucune / terminé). */
    suspend fun position(key: String): Long = entry(key)?.positionMs ?: 0L

    /** Ajoute un titre à « À regarder plus tard » (ou rafraîchit ses métadonnées). */
    suspend fun addToWatchlist(entry: WatchlistEntry) {
        store.edit { prefs ->
            prefs.unbury(LATER_AT_PREFIX, entry.key)
            prefs[stringPreferencesKey(LATER_PREFIX + entry.key)] =
                json.encodeToString(entry.copy(addedAt = MoovieClock.now()))
        }
    }

    /** Retire un titre de « À regarder plus tard ». */
    suspend fun removeFromWatchlist(key: String) {
        store.edit { it.buryWatchlist(key, MoovieClock.now()) }
    }

    /**
     * Enregistre les métadonnées du contenu qu'on s'apprête à lire (appelé au
     * lancement de la lecture). Conserve la progression déjà sauvegardée.
     */
    suspend fun register(meta: ResumeEntry) {
        store.edit { prefs ->
            val k = stringPreferencesKey(RESUME_PREFIX + meta.key)
            val existing = prefs[k]?.let { decode(it) }
            prefs.unbury(RESUME_AT_PREFIX, meta.key)
            prefs[k] = json.encodeToString(
                meta.copy(
                    positionMs = existing?.positionMs ?: 0,
                    durationMs = existing?.durationMs ?: 0,
                    updatedAt = MoovieClock.now(),
                ),
            )
        }
    }

    /**
     * Pose l'épisode suivant en « à suivre », pour que la série reste dans
     * « Reprendre la lecture » une fois le précédent terminé.
     *
     * Deux refus, et ils comptent autant que l'écriture :
     *
     * - **déjà vu** : on ne remet pas en attente un épisode que l'utilisateur a
     *   regardé — typiquement quand il revoit une saison ;
     * - **déjà entamé** : sa position réelle vaut mieux que ce simple repère, et
     *   l'écraser reculerait la lecture à zéro.
     */
    suspend fun queueNext(meta: ResumeEntry) {
        store.edit { prefs ->
            if (prefs[booleanPreferencesKey(SEEN_PREFIX + meta.key)] == true) return@edit
            val k = stringPreferencesKey(RESUME_PREFIX + meta.key)
            val existing = prefs[k]?.let { decode(it) }
            if (existing != null && existing.positionMs > 0) return@edit
            prefs.unbury(RESUME_AT_PREFIX, meta.key)
            prefs[k] = json.encodeToString(
                meta.copy(
                    queued = true,
                    positionMs = 0,
                    durationMs = 0,
                    updatedAt = MoovieClock.now(),
                ),
            )
        }
    }

    /**
     * Met à jour la position de lecture. Un contenu [terminé][isFinished] sort
     * de la reprise et passe en vu. Les positions < 5 s sont ignorées
     * (générique de début, zapping).
     *
     * **L'entrée de reprise n'est exigée que pour la position.** Marquer vu s'en
     * passe, et c'est le point : c'est `save` elle-même qui enterre l'entrée en
     * marquant vu, si bien que tout « terminé » arrivant ensuite — la fin de
     * lecture après un passage dans les derniers pourcents, un second appel de
     * `markFinished` — tombait dans le vide. L'historique sait se passer de cette
     * entrée (voir [recordHistory]), il ne manquait que la permission.
     */
    suspend fun save(key: String, positionMs: Long, durationMs: Long) {
        store.edit { prefs ->
            val k = stringPreferencesKey(RESUME_PREFIX + key)
            val existing = prefs[k]?.let { decode(it) }
            when {
                isFinished(positionMs, durationMs) -> {
                    // Avant le remove : c'est l'entrée de reprise qui porte le
                    // titre et l'affiche de la ligne d'historique.
                    val now = MoovieClock.now()
                    prefs.recordHistory(key, now)
                    prefs.buryResume(key, now)
                    prefs[booleanPreferencesKey(SEEN_PREFIX + key)] = true
                    prefs[longPreferencesKey(SEEN_AT_PREFIX + key)] = now
                    prefs.pruneWatchlist(key, now)
                }
                existing != null && positionMs > 5_000 -> prefs[k] = json.encodeToString(
                    existing.copy(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        updatedAt = MoovieClock.now(),
                    ),
                )
            }
        }
    }

    /** Retire un contenu du rail « Reprendre » (sans toucher au statut vu). */
    /**
     * Piste audio retenue pour un titre, sous forme de **libellé** et non
     * d'identifiant : celui-ci est propre au flux, et le rejouer d'un épisode à
     * l'autre désignerait une piste au hasard (voir `matchAudioTrack`).
     *
     * Clé au niveau du titre (`tv:<id>`) : on choisit une langue pour une série,
     * pas pour un épisode.
     */
    suspend fun audioTrack(titleKey: String): String? =
        store.data.first()[stringPreferencesKey(AUDIO_PREFIX + titleKey)]?.takeIf { it.isNotBlank() }

    suspend fun setAudioTrack(titleKey: String, label: String) {
        if (titleKey.isBlank() || label.isBlank()) return
        store.edit { it[stringPreferencesKey(AUDIO_PREFIX + titleKey)] = label }
    }

    suspend fun remove(key: String) {
        store.edit { it.buryResume(key, MoovieClock.now()) }
    }

    /** Marque vu/non vu. Marquer vu retire aussi le contenu de la reprise. */
    suspend fun setWatched(key: String, watched: Boolean) {
        store.edit { prefs ->
            val now = MoovieClock.now()
            prefs[longPreferencesKey(SEEN_AT_PREFIX + key)] = now
            if (watched) {
                prefs[booleanPreferencesKey(SEEN_PREFIX + key)] = true
                prefs.recordHistory(key, now)
                prefs.buryResume(key, now)
                prefs.pruneWatchlist(key, now)
            } else {
                prefs.remove(booleanPreferencesKey(SEEN_PREFIX + key))
            }
        }
    }

    /** Marque vu/non vu en lot (une saison entière, par exemple). */
    suspend fun setAllWatched(keys: List<String>, watched: Boolean) {
        store.edit { prefs ->
            val now = MoovieClock.now()
            keys.forEach { key ->
                prefs[longPreferencesKey(SEEN_AT_PREFIX + key)] = now
                if (watched) {
                    prefs[booleanPreferencesKey(SEEN_PREFIX + key)] = true
                    prefs.recordHistory(key, now)
                    prefs.buryResume(key, now)
                } else {
                    prefs.remove(booleanPreferencesKey(SEEN_PREFIX + key))
                }
            }
            // Après le lot : le total d'épisodes vus n'est atteint qu'une fois
            // toutes les clés posées.
            if (watched) keys.firstOrNull()?.let { prefs.pruneWatchlist(it, now) }
        }
    }

    /**
     * Consigne un visionnage.
     *
     * Les métadonnées viennent de l'entrée de reprise, présente dès que la
     * lecture a démarré. Un contenu marqué vu à la main sans avoir jamais été lu
     * n'en a pas : on retombe alors sur la [TitleMeta] posée par sa fiche —
     * sans quoi la ligne d'historique serait une vignette vide et sans nom.
     */
    private fun MutablePreferences.recordHistory(key: String, now: Long) {
        val histKey = stringPreferencesKey(HIST_PREFIX + key)
        // Déjà présent : on ne réécrit pas, la première date de visionnage fait foi.
        if (this[histKey] != null) return
        val resume = this[stringPreferencesKey(RESUME_PREFIX + key)]
            ?.let { runCatching { json.decodeFromString<ResumeEntry>(it) }.getOrNull() }
        val parts = key.split(":")
        val isTv = parts.firstOrNull() == "tv"
        val tmdbId = parts.getOrNull(1)?.toIntOrNull() ?: resume?.tmdbId ?: return
        val titleKey = if (isTv) "tv:$tmdbId" else "movie:$tmdbId"
        val meta = this[stringPreferencesKey(META_PREFIX + titleKey)]
            ?.let { runCatching { json.decodeFromString<TitleMeta>(it) }.getOrNull() }
        // "tv:<id>:s1e2" → saison 1, épisode 2 quand la reprise fait défaut.
        val (season, episode) = resume?.let { it.season to it.episode }
            ?: parseEpisode(parts.getOrNull(2))
        val entry = HistoryEntry(
            key = key,
            tmdbId = tmdbId,
            isTv = isTv,
            season = season,
            episode = episode,
            title = resume?.title?.takeIf { it.isNotBlank() } ?: meta?.title.orEmpty(),
            imageUrl = resume?.imageUrl ?: meta?.imageUrl,
            genres = meta?.genres.orEmpty(),
            watchedAt = now,
        )
        this[histKey] = json.encodeToString(entry)
    }

    /** "s1e2" → 1 à 2. (0, 0) si le suffixe manque ou ne suit pas la forme. */
    private fun parseEpisode(suffix: String?): Pair<Int, Int> {
        val match = suffix?.let { EPISODE_SUFFIX.matchEntire(it) } ?: return 0 to 0
        return (match.groupValues[1].toIntOrNull() ?: 0) to (match.groupValues[2].toIntOrNull() ?: 0)
    }

    /**
     * Sort un titre de « À regarder plus tard » dès qu'il est terminé : un film
     * marqué vu, une série dont tous les épisodes le sont. Sans ça, la liste se
     * remplissait de contenus déjà regardés et demandait un ménage manuel.
     *
     * Appelé depuis les trois endroits qui posent un « vu » — marquage manuel,
     * marquage en lot d'une saison, et fin de lecture détectée par [save] —
     * pour que la règle vaille aussi quand le titre est terminé depuis le
     * lecteur, sans repasser par la fiche.
     */
    private fun MutablePreferences.pruneWatchlist(watchedKey: String, now: Long) {
        val titleKey = when {
            watchedKey.startsWith("movie:") -> watchedKey
            // "tv:<id>:s1e2" → "tv:<id>" : la liste est au niveau du titre.
            watchedKey.startsWith("tv:") -> watchedKey.split(":").take(2).joinToString(":")
            else -> return
        }
        val laterKey = stringPreferencesKey(LATER_PREFIX + titleKey)
        val entry = this[laterKey]?.let {
            runCatching { json.decodeFromString<WatchlistEntry>(it) }.getOrNull()
        } ?: return

        if (!entry.isTv) {
            if (this[booleanPreferencesKey(SEEN_PREFIX + titleKey)] == true) {
                buryWatchlist(titleKey, now)
            }
            return
        }
        // Sans total connu, on ne peut pas conclure : on garde la série plutôt
        // que de la faire disparaître au premier épisode vu.
        if (entry.totalEpisodes <= 0) return
        val seen = asMap().keys.count {
            it.name.startsWith("$SEEN_PREFIX$titleKey:")
        }
        if (seen >= entry.totalEpisodes) buryWatchlist(titleKey, now)
    }

    /** Retire une reprise **en datant le retrait**, pour que la fusion le respecte. */
    private fun MutablePreferences.buryResume(key: String, now: Long) {
        remove(stringPreferencesKey(RESUME_PREFIX + key))
        this[longPreferencesKey(RESUME_AT_PREFIX + key)] = now
    }

    /** Voir [buryResume] : même mécanique pour la liste « à voir ». */
    private fun MutablePreferences.buryWatchlist(key: String, now: Long) {
        remove(stringPreferencesKey(LATER_PREFIX + key))
        this[longPreferencesKey(LATER_AT_PREFIX + key)] = now
    }

    /** Un retour annule la pierre : une clé n'est jamais présente *et* enterrée. */
    private fun MutablePreferences.unbury(prefix: String, key: String) {
        remove(longPreferencesKey(prefix + key))
    }

    private suspend fun entry(key: String): ResumeEntry? =
        store.data.first()[stringPreferencesKey(RESUME_PREFIX + key)]?.let { decode(it) }

    private fun decode(raw: String): ResumeEntry? =
        runCatching { json.decodeFromString<ResumeEntry>(raw) }.getOrNull()
}
