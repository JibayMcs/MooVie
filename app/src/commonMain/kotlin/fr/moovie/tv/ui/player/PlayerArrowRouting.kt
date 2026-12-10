package fr.moovie.tv.ui.player

/** Ce que doit faire une flèche du D-pad dans le lecteur. */
enum class PlayerArrowAction {
    /** Barre masquée, ←/→ : saut direct dans le film, sans réveiller la barre. */
    QUICK_SEEK,

    /** Barre masquée, autre flèche : la touche ne fait que réveiller la barre. */
    WAKE,

    /**
     * Barre affichée mais **rien n'a le focus** : la touche ramène le focus sur
     * Lecture/Pause et s'arrête là.
     *
     * Sans ce cas, la recherche de focus de Compose partait de la racine et
     * choisissait elle-même une cible : pour Droite, c'était la barre de
     * progression, qui prend ←/→ pour elle. En pause, Droite avançait donc de
     * dix secondes au lieu de passer au bouton suivant, sans qu'aucun bouton
     * n'ait jamais paru focalisé.
     */
    FOCUS_PLAY,

    /** Barre affichée et focalisée : la flèche va au nœud focalisé (navigation ou réglage de la barre). */
    NAVIGATE,
}

/**
 * Aiguillage d'une flèche du D-pad.
 *
 * [horizontal] : ←/→ plutôt que ↑/↓. [anyFocused] : un élément de la chrome
 * (bouton, barre de progression, « Passer »…) détient le focus — la couche de
 * réveil, elle, n'est plus focalisable quand la barre est affichée.
 *
 * Au doigt rien ne change : les flèches viennent d'un clavier, et le geste
 * reste celui d'avant (réveil barre masquée, navigation sinon).
 */
fun playerArrowAction(
    horizontal: Boolean,
    controlsVisible: Boolean,
    anyFocused: Boolean,
    touchUi: Boolean,
): PlayerArrowAction = when {
    !controlsVisible && horizontal && !touchUi -> PlayerArrowAction.QUICK_SEEK
    !controlsVisible -> PlayerArrowAction.WAKE
    !anyFocused && !touchUi -> PlayerArrowAction.FOCUS_PLAY
    else -> PlayerArrowAction.NAVIGATE
}
