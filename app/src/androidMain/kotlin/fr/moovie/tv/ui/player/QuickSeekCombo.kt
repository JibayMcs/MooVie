package fr.moovie.tv.ui.player

/**
 * Fenêtre du mode « seek » : durée pendant laquelle, après le dernier appui
 * sur une flèche horizontale barre masquée, on reste dans ce mode - retour
 * visuel affiché, combo armable.
 */
const val QUICK_SEEK_WINDOW_MS = 2_000L

/** Nombre d'appuis Droite consécutifs qui arment le combo « épisode suivant ». */
const val QUICK_SEEK_COMBO_PRESSES = 3

/**
 * Mode « seek » de la télécommande, et son combo « 3× Droite puis OK ».
 *
 * Barre masquée, ←/→ sautent directement de quelques secondes sans réveiller
 * les boutons. Ce mode dure [windowMs] après le dernier appui ; pendant ce
 * temps, au moins [comboPresses] appuis Droite **consécutifs** suivis d'OK
 * veulent dire « passe à l'épisode suivant » plutôt que « mets en pause » :
 * c'est le geste de celui qui avance dans un générique et décide d'en finir.
 *
 * Classe pure, horloge injectée : toute la logique se teste sans lecteur ni
 * télécommande. Le gestionnaire de touches ne fait que lui rapporter ce qu'il
 * voit et lui demander quoi faire d'OK.
 *
 * Les répétitions automatiques d'un appui maintenu prolongent le mode mais ne
 * comptent pas comme des appuis : maintenir Droite pour avancer puis valider
 * veut dire « pause ici », pas « épisode suivant ».
 */
class QuickSeekCombo(
    private val now: () -> Long,
    private val windowMs: Long = QUICK_SEEK_WINDOW_MS,
    private val comboPresses: Int = QUICK_SEEK_COMBO_PRESSES,
) {
    private var lastSeekAt: Long? = null
    private var rightStreak = 0

    /** Vrai tant que le dernier appui en mode seek date de moins de [windowMs]. */
    val isActive: Boolean
        get() = lastSeekAt?.let { now() - it <= windowMs } == true

    /** Vrai si OK, maintenant, déclencherait l'épisode suivant. */
    val isArmed: Boolean
        get() = isActive && rightStreak >= comboPresses

    /**
     * Une flèche horizontale a sauté. [repeat] = répétition automatique d'un
     * appui maintenu : elle garde le mode vivant sans toucher au compte.
     */
    fun onSeek(forward: Boolean, repeat: Boolean = false) {
        // Mode expiré : on repart de zéro, un Droite d'il y a dix secondes
        // n'a rien à voir avec celui-ci.
        if (!isActive) rightStreak = 0
        lastSeekAt = now()
        if (repeat) return
        rightStreak = if (forward) rightStreak + 1 else 0
    }

    /**
     * OK vient d'arriver : rend vrai s'il faut passer à l'épisode suivant. Le
     * mode est clos dans tous les cas - OK le termine, qu'il serve au combo ou
     * à la pause.
     */
    fun onConfirm(): Boolean {
        val armed = isArmed
        reset()
        return armed
    }

    /** Toute autre touche rompt la série et quitte le mode. */
    fun reset() {
        lastSeekAt = null
        rightStreak = 0
    }
}
