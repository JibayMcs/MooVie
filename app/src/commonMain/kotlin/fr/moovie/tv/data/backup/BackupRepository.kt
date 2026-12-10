package fr.moovie.tv.data.backup

import fr.moovie.tv.data.home.HomeLayoutRepository
import fr.moovie.tv.data.home.HomeLayoutState
import fr.moovie.tv.data.home.mergeHomeLayouts
import fr.moovie.tv.data.net.DohProvider
import fr.moovie.tv.data.profile.Profile
import fr.moovie.tv.data.profile.ProfileRepository
import fr.moovie.tv.data.settings.ScreensaverDelay
import fr.moovie.tv.data.settings.SettingsRepository
import fr.moovie.tv.data.settings.StreamLanguage
import fr.moovie.tv.data.settings.UpdateInterval
import fr.moovie.tv.data.sync.MoovieClock
import fr.moovie.tv.data.watch.TitleMeta
import fr.moovie.tv.data.watch.WatchProgressRepository
import fr.moovie.tv.shared.appVersionName
import fr.moovie.tv.shared.platformName
import kotlinx.coroutines.flow.first

/**
 * Fabrique et applique les sauvegardes.
 *
 * Le calcul de la fusion vit à part, dans [mergeBackup] : c'est une fonction
 * pure et testée, la seule partie du dispositif qui puisse détruire des
 * données. Ce dépôt ne fait que la brancher aux magasins.
 */
class BackupRepository(
    private val watchRepo: WatchProgressRepository,
    private val settingsRepo: SettingsRepository,
    private val layoutRepo: HomeLayoutRepository = HomeLayoutRepository(),
    private val profileRepo: ProfileRepository = ProfileRepository(),
) {

    /**
     * Assemble l'état de l'appareil.
     *
     * @param includeApiKey la clé TMDB est écrite **en clair** dans le fichier.
     *   Le dépôt étant public, tout chiffrement embarqué serait réversible par
     *   quiconque lit le code : plutôt qu'une fausse sécurité, l'utilisateur
     *   décide en connaissance de cause, prévenu par l'écran d'export.
     */
    suspend fun export(includeApiKey: Boolean, now: Long): MoovieBackup = MoovieBackup(
        exportedAt = now,
        appVersion = appVersionName,
        platform = platformName,
        // Tous les profils, pas seulement celui qu'on regarde. Sauvegarder
        // l'appareil et n'en emporter qu'un tiers serait la pire des demi-mesures :
        // l'utilisateur croit ses données à l'abri, et découvre le manque le jour
        // où il restaure.
        profiles = allProfiles(),
        profilesRemovedAt = profileRepo.deletedAt.first(),
        tmdbApiKey = settingsRepo.tmdbApiKey.first().takeIf { includeApiKey && it.isNotBlank() },
        introDbApiKey = settingsRepo.introDbApiKey.first().takeIf { includeApiKey && it.isNotBlank() },
        settings = currentSettings(),
    )

    private suspend fun allProfiles(): List<BackupProfile> =
        profileRepo.profiles.first().map { profile ->
            // Dépôts visant explicitement ce profil : basculer dessus pour le
            // lire aurait fait clignoter l'écran de l'utilisateur à chaque export.
            val watch = WatchProgressRepository(profile.id)
            val layout = HomeLayoutRepository(profile.id).state()
            BackupProfile(
                id = profile.id,
                createdAt = profile.createdAt,
                name = profile.name,
                colorIndex = profile.colorIndex,
                resume = watch.continueWatching.first(),
                watchlist = watch.watchlist.first(),
                watched = watch.watched.first().toList(),
                watchedAt = watch.watchedAt(),
                resumeRemovedAt = watch.resumeRemovedAt(),
                watchlistRemovedAt = watch.watchlistRemovedAt(),
                historyRemovedAt = watch.historyRemovedAt(),
                history = watch.history.first(),
                audioTracks = watch.audioTracks(),
                titles = watch.titles(),
                homeLayout = layout.entries,
                homeLayoutUpdatedAt = layout.updatedAt,
                homeGenresRemovedAt = layout.genresRemovedAt,
            )
        }

    /**
     * Écrit la sauvegarde et rend le chemin obtenu, ou null si le support a
     * refusé l'écriture.
     */
    fun write(target: BackupTarget, backup: MoovieBackup, fileName: String): String? =
        writeBackup(target.id, fileName, BackupJson.encode(backup))

    /** Relit une sauvegarde depuis un support. Null si illisible ou étrangère. */
    fun read(path: String): MoovieBackup? = readBackup(path)?.let { BackupJson.decode(it) }

    /**
     * Applique une sauvegarde et rend le bilan à afficher.
     *
     * Deux formats à servir : un fichier d'avant les profils n'en désigne aucun
     * et part donc dans le profil actif — c'est la seule lecture possible, il ne
     * dit pas de qui il vient. Un fichier v2 s'applique profil par profil.
     */
    suspend fun import(backup: MoovieBackup, mode: ImportMode): ImportReport {
        val report =
            if (backup.profiles.isEmpty()) importLegacy(backup, mode) else importProfiles(backup, mode)
        backup.settings?.let { applySettings(it) }
        backup.tmdbApiKey?.takeIf { it.isNotBlank() }?.let { settingsRepo.setTmdbApiKey(it) }
        backup.introDbApiKey?.takeIf { it.isNotBlank() }?.let { settingsRepo.setIntroDbApiKey(it) }
        return report
    }

    /**
     * Un profil par entrée du fichier, recréé au besoin **à son identifiant
     * d'origine** pour qu'un second import retombe dessus au lieu d'en faire un
     * jumeau.
     *
     * Le bilan est la somme des profils : l'écran d'après annonce ce qui a bougé
     * sur l'appareil, pas un détail par personne que personne n'a demandé.
     */
    private suspend fun importProfiles(backup: MoovieBackup, mode: ImportMode): ImportReport {
        var total = ImportReport(0, 0, 0, 0, 0, 0)

        // Les retraits **avant** les profils. Ils décident lesquels ont encore
        // le droit d'exister : le fichier distant contient toujours les profils
        // supprimés depuis, et les recréer sans poser la question est ce qui les
        // faisait ressusciter au lancement suivant.
        profileRepo.mergeDeletions(backup.profilesRemovedAt)
        val tombstones = profileRepo.deletedAt.first()

        for (entry in backup.profiles) {
            val profile = Profile(
                id = entry.id,
                name = entry.name,
                colorIndex = entry.colorIndex,
                createdAt = entry.createdAt,
            )
            // Retrait postérieur à la création : la suppression est la décision
            // la plus récente, on ne réécrit rien — ni le profil, ni ses données.
            if (profileRepo.isDeleted(profile, tombstones)) continue
            profileRepo.upsert(profile)
            val watch = WatchProgressRepository(entry.id)
            val layout = HomeLayoutRepository(entry.id)
            val current = WatchState(
                resume = watch.continueWatching.first(),
                watchlist = watch.watchlist.first(),
                watched = watch.watched.first(),
                watchedAt = watch.watchedAt(),
                resumeRemovedAt = watch.resumeRemovedAt(),
                watchlistRemovedAt = watch.watchlistRemovedAt(),
                historyRemovedAt = watch.historyRemovedAt(),
                history = watch.history.first(),
                audioTracks = watch.audioTracks(),
            )
            val incoming = WatchState(
                resume = entry.resume,
                watchlist = entry.watchlist,
                watched = entry.watched.toSet(),
                watchedAt = entry.watchedAt,
                resumeRemovedAt = entry.resumeRemovedAt,
                watchlistRemovedAt = entry.watchlistRemovedAt,
                historyRemovedAt = entry.historyRemovedAt,
                history = entry.history,
                audioTracks = entry.audioTracks,
            )
            val (merged, report) = mergeWatchState(current, incoming, mode)
            applyWatch(watch, current, merged, entry.titles)
            applyLayout(
                layout,
                HomeLayoutState(entry.homeLayout, entry.homeLayoutUpdatedAt, entry.homeGenresRemovedAt),
                mode,
            )
            total = total.plus(report)
        }
        return total
    }

    /** Chemin des sauvegardes d'avant les profils : tout va dans le profil actif. */
    private suspend fun importLegacy(backup: MoovieBackup, mode: ImportMode): ImportReport {
        val current = WatchState(
            resume = watchRepo.continueWatching.first(),
            watchlist = watchRepo.watchlist.first(),
            watched = watchRepo.watched.first(),
            watchedAt = watchRepo.watchedAt(),
            resumeRemovedAt = watchRepo.resumeRemovedAt(),
            watchlistRemovedAt = watchRepo.watchlistRemovedAt(),
            historyRemovedAt = watchRepo.historyRemovedAt(),
            history = watchRepo.history.first(),
            audioTracks = watchRepo.audioTracks(),
        )
        val (merged, report) = mergeBackup(current, backup, mode)

        applyWatch(watchRepo, current, merged, backup.titles)
        // Un fichier d'avant les profils ne date pas sa disposition : en fusion,
        // l'ordre de l'appareil est donc gardé et seuls ses genres s'ajoutent.
        applyLayout(layoutRepo, HomeLayoutState(backup.homeLayout), mode)
        return report
    }

    /**
     * Écrit l'état fusionné, **sauf s'il ne change rien**. Une synchro fusionne
     * chaque appareil distant dans chaque profil : réécrire le magasin entier à
     * chaque fois, pour un résultat identique, c'était N × P écritures et autant
     * de flux réveillés pour rien.
     */
    private suspend fun applyWatch(
        watch: WatchProgressRepository,
        current: WatchState,
        merged: WatchState,
        titles: Map<String, TitleMeta>,
    ) {
        if (sameWatchState(current, merged)) {
            val known = watch.titles()
            if (titles.all { (key, meta) -> known[key] == meta }) return
        }
        watch.replaceAll(
            resume = merged.resume,
            watchlist = merged.watchlist,
            watched = merged.watched,
            history = merged.history,
            audioTracks = merged.audioTracks,
            // Les fiches de l'appareil ne sont pas effacées par `replaceAll` :
            // celles du fichier viennent les compléter.
            titles = titles,
            watchedAt = merged.watchedAt,
            resumeRemovedAt = merged.resumeRemovedAt,
            watchlistRemovedAt = merged.watchlistRemovedAt,
            historyRemovedAt = merged.historyRemovedAt,
        )
    }

    /**
     * Applique la disposition du fichier.
     *
     * En [ImportMode.MERGE], la plus récente gagne et les genres se fusionnent
     * avec leurs retraits (voir [mergeHomeLayouts]) ; l'ancienne règle, « l'ordre
     * du fichier l'emporte », imposait la disposition distante à chaque synchro.
     * Un fichier muet sur l'accueil (ni entrée ni retrait) laisse celui de
     * l'appareil intact.
     */
    private suspend fun applyLayout(repo: HomeLayoutRepository, incoming: HomeLayoutState, mode: ImportMode) {
        if (incoming.entries.isEmpty() && incoming.genresRemovedAt.isEmpty()) return
        // Même raison que pour les autres horodatages distants (voir
        // `BackupSyncSubject.merge`) : notre prochain geste doit dater après eux.
        MoovieClock.observe(incoming.updatedAt)
        incoming.genresRemovedAt.values.forEach(MoovieClock::observe)
        incoming.entries.forEach { MoovieClock.observe(it.pinnedAt) }
        repo.replaceAll(
            when (mode) {
                ImportMode.REPLACE -> restoredLayout(incoming, MoovieClock.now())
                ImportMode.MERGE -> mergeHomeLayouts(repo.state(), incoming)
            },
        )
    }

    /** Comparaison au contenu : l'ordre des listes dépend de qui les a produites. */
    private fun sameWatchState(a: WatchState, b: WatchState): Boolean =
        a.resume.toSet() == b.resume.toSet() &&
            a.watchlist.toSet() == b.watchlist.toSet() &&
            a.history.toSet() == b.history.toSet() &&
            a.watched == b.watched &&
            a.watchedAt == b.watchedAt &&
            a.audioTracks == b.audioTracks &&
            a.resumeRemovedAt == b.resumeRemovedAt &&
            a.watchlistRemovedAt == b.watchlistRemovedAt &&
            a.historyRemovedAt == b.historyRemovedAt

    private suspend fun currentSettings() = BackupSettings(
        streamLanguage = settingsRepo.streamLanguage.first().name,
        disabledProviders = settingsRepo.disabledProviders.first().toList(),
        providerOrder = settingsRepo.providerOrder.first(),
        dohEnabled = settingsRepo.dohEnabled.first(),
        dohProvider = settingsRepo.dohProvider.first().name,
        skipIntroOutro = settingsRepo.skipIntroOutro.first(),
        autoPlayNext = settingsRepo.autoPlayNext.first(),
        playerClock = settingsRepo.playerClock.first(),
        trailerAutoplay = settingsRepo.trailerAutoplay.first(),
        trailerSound = settingsRepo.trailerSound.first(),
        ambientCompatibleVideo = settingsRepo.ambientCompatibleVideo.first(),
        updatePrereleases = settingsRepo.updatePrereleases.first(),
        hideHistoryWidgets = settingsRepo.hideHistoryWidgets.first(),
        updateInterval = settingsRepo.updateInterval.first().name,
        screensaverDelay = settingsRepo.screensaverDelay.first().name,
        splashAnimation = settingsRepo.splashAnimation.first(),
        subtitleLanguages = settingsRepo.subtitleLanguages.first(),
    )

    /**
     * Les réglages ne se fusionnent pas : ils sont repris tels quels, champ par
     * champ, et un champ absent laisse celui de l'appareil intact. Les valeurs
     * d'énumération passent par `runCatching` — un export d'une version plus
     * ancienne peut nommer un résolveur DoH qui n'existe plus.
     */
    private suspend fun applySettings(s: BackupSettings) {
        s.streamLanguage?.let { name ->
            runCatching { StreamLanguage.valueOf(name) }.getOrNull()
                ?.let { settingsRepo.setStreamLanguage(it) }
        }
        s.dohProvider?.let { name ->
            runCatching { DohProvider.valueOf(name) }.getOrNull()
                ?.let { settingsRepo.setDohProvider(it) }
        }
        s.updateInterval?.let { name ->
            runCatching { UpdateInterval.valueOf(name) }.getOrNull()
                ?.let { settingsRepo.setUpdateInterval(it) }
        }
        s.screensaverDelay?.let { name ->
            runCatching { ScreensaverDelay.valueOf(name) }.getOrNull()
                ?.let { settingsRepo.setScreensaverDelay(it) }
        }
        s.dohEnabled?.let { settingsRepo.setDohEnabled(it) }
        s.skipIntroOutro?.let { settingsRepo.setSkipIntroOutro(it) }
        s.autoPlayNext?.let { settingsRepo.setAutoPlayNext(it) }
        s.playerClock?.let { settingsRepo.setPlayerClock(it) }
        s.trailerAutoplay?.let { settingsRepo.setTrailerAutoplay(it) }
        s.trailerSound?.let { settingsRepo.setTrailerSound(it) }
        s.ambientCompatibleVideo?.let { settingsRepo.setAmbientCompatibleVideo(it) }
        s.updatePrereleases?.let { settingsRepo.setUpdatePrereleases(it) }
        s.hideHistoryWidgets?.let { settingsRepo.setHideHistoryWidgets(it) }
        s.splashAnimation?.let { settingsRepo.setSplashAnimation(it) }
        // Vide = le fichier n'en parle pas. Écraser les langues de l'appareil par
        // une liste vide le laisserait sans aucun sous-titre à chercher.
        if (s.subtitleLanguages.isNotEmpty()) settingsRepo.setSubtitleLanguages(s.subtitleLanguages)
        if (s.providerOrder.isNotEmpty()) settingsRepo.setProviderOrder(s.providerOrder)
        s.disabledProviders.forEach { settingsRepo.setProviderEnabled(it, enabled = false) }
    }
}

/**
 * La disposition qu'écrit une restauration en [ImportMode.REPLACE], **datée de
 * maintenant**.
 *
 * Restaurer est une décision locale, prise après tout ce que porte le fichier.
 * Gardée à sa date d'origine, la disposition restaurée perdait contre celle,
 * plus récente, d'un autre appareil dès la synchro suivante, qui la défaisait
 * en silence. Les genres épinglés reçoivent la même date, sans quoi un retrait
 * distant postérieur à leur épinglage d'origine les décrocherait encore.
 *
 * [now] doit venir de [MoovieClock.now], appelé **après** avoir observé les
 * dates du fichier : il les dépasse alors toutes.
 */
internal fun restoredLayout(incoming: HomeLayoutState, now: Long): HomeLayoutState =
    incoming.copy(
        entries = incoming.entries.map { if (it.genre != null) it.copy(pinnedAt = now) else it },
        updatedAt = now,
    )
