package fr.moovie.tv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import fr.moovie.tv.ui.theme.MOOVIE_ACCENT
import fr.moovie.tv.ui.theme.MOOVIE_TEXT_MUTED

/**
 * Retour visuel du mode « seek » barre masquée : une progression fine et le
 * temps visé, rien d'autre.
 *
 * Pas la barre de contrôles : elle donnerait le focus à ses boutons, et c'est
 * précisément ce qui faisait de la deuxième flèche un déplacement vers
 * « Reculer » au lieu d'un second saut. Ici aucun élément n'est focalisable :
 * on montre où l'on va, la main reste à la couche de réveil.
 */
@Composable
fun PlayerQuickSeekFeedback(
    positionMs: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
) {
    val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            formatPlayerTime(positionMs),
            style = MaterialTheme.typography.labelLarge,
            color = MOOVIE_ACCENT,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color.White.copy(alpha = 0.25f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction)
                    .background(MOOVIE_ACCENT),
            )
        }
        Text(
            formatPlayerTime(durationMs),
            style = MaterialTheme.typography.labelLarge,
            color = MOOVIE_TEXT_MUTED,
        )
    }
}
