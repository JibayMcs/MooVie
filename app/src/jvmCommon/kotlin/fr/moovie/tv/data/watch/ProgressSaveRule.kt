package fr.moovie.tv.data.watch

/**
 * Quand écrire la position de reprise.
 *
 * Écrire toutes les 5 s réveillait DataStore (sérialisation + fsync) douze
 * fois par minute pour une résolution dont personne n'a besoin : reprendre
 * 30 s en arrière est invisible, une écriture sur le stockage d'une box ne
 * l'est pas.
 *
 * Deux conditions, dans cet ordre :
 * - **Rien de neuf** : si la position n'a pas bougé d'au moins
 *   [SAVE_MIN_MOVE_MS] depuis la dernière écriture, on n'écrit pas (pause
 *   prolongée, seek de quelques secondes).
 * - **Cadence** : au fil de la lecture, au plus une écriture par
 *   [SAVE_INTERVAL_MS]. Les événements ponctuels (pause, seek) passent par
 *   [urgent] et s'affranchissent de la cadence, pas de la première règle.
 *
 * Pure, pour être testée sans lecteur. La sortie du lecteur n'y passe pas :
 * elle écrit toujours.
 */
const val SAVE_INTERVAL_MS = 30_000L
const val SAVE_MIN_MOVE_MS = 10_000L

fun shouldSaveProgress(
    positionMs: Long,
    lastSavedPositionMs: Long?,
    lastSavedAtMs: Long?,
    nowMs: Long,
    urgent: Boolean = false,
): Boolean {
    if (positionMs <= 0) return false
    if (lastSavedPositionMs == null || lastSavedAtMs == null) return true
    if (kotlin.math.abs(positionMs - lastSavedPositionMs) < SAVE_MIN_MOVE_MS) return false
    return urgent || nowMs - lastSavedAtMs >= SAVE_INTERVAL_MS
}
