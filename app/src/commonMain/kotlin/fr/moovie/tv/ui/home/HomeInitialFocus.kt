package fr.moovie.tv.ui.home

/**
 * Indice, dans [slots], du premier créneau qui a **quelque chose à montrer**,
 * ou null s'il n'y en a aucun.
 *
 * « Reprendre » et « Ma liste » vivent de flux à part : leur créneau peut être
 * présent dans la disposition alors que la liste est vide. Une rangée du
 * catalogue peut aussi arriver sans affiche. Aucune de ces rangées n'a de
 * carte à focaliser : viser la première d'entre elles, c'était viser un
 * `FocusRequester` attaché à rien.
 */
internal fun indexPremiereRangeeNonVide(
    slots: List<HomeSlot>,
    resumeVide: Boolean,
    watchlistVide: Boolean,
): Int? {
    val index = slots.indexOfFirst { slot ->
        when (slot) {
            HomeSlot.Resume -> !resumeVide
            HomeSlot.Watchlist -> !watchlistVide
            is HomeSlot.Catalog -> slot.row.items.isNotEmpty()
        }
    }
    return index.takeIf { it >= 0 }
}

/**
 * Focus initial de l'accueil sur téléviseur : **une seule fois par arrivée**.
 *
 * Au lancement, rien n'avait le focus : il fallait appuyer sur une flèche
 * avant de voir la moindre sélection, et ce premier appui partait dans la
 * barre du haut plutôt que sur les affiches. On pose donc le focus sur la
 * première carte de la première rangée non vide, dès qu'elle existe.
 *
 * Les règles, isolées ici pour être testées sans Compose :
 * - jamais hors téléviseur (pas de focus au doigt, et à la souris le focus
 *   n'a pas à se montrer sans qu'on le demande) ;
 * - jamais si l'accueil a **déjà** le focus : l'utilisateur a bougé avant que
 *   les données n'arrivent, ou une carte a été rendue par
 *   `MoovieFocusMemory`. Dans ce cas c'est terminé pour de bon, on ne le
 *   reprendra pas à la rangée suivante qui arrive ;
 * - jamais pendant une restauration de `MoovieFocusMemory` : on attend
 *   qu'elle se termine, elle passe avant nous ;
 * - une fois posé, plus rien : les rangées qui arrivent ensuite ne déplacent
 *   pas le focus.
 *
 * L'instance vit le temps d'une composition de l'accueil : une nouvelle
 * arrivée (retour d'une fiche, choix d'un profil) en crée une neuve.
 */
internal class FocusInitialAccueil {

    /** Vrai une fois le focus posé, ou abandonné parce que l'utilisateur a bougé. */
    var termine: Boolean = false
        private set

    /**
     * Faut-il demander le focus maintenant ?
     *
     * [cibleDisponible] : une rangée non vide est affichée. [accueilALeFocus] :
     * un élément de l'accueil a déjà le focus. [restaurationEnCours] : voir
     * `MoovieFocusMemory.isRestoring`.
     */
    fun doitDemander(
        estTv: Boolean,
        cibleDisponible: Boolean,
        accueilALeFocus: Boolean,
        restaurationEnCours: Boolean,
    ): Boolean {
        if (termine || !estTv) return false
        if (accueilALeFocus) {
            // Quelqu'un est passé avant nous : on ne vole pas le focus.
            termine = true
            return false
        }
        return cibleDisponible && !restaurationEnCours
    }

    /** À appeler quand la demande de focus a abouti. */
    fun marquerPose() {
        termine = true
    }
}
