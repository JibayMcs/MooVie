package fr.moovie.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.unit.Dp
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.size.Precision

/**
 * Côté le plus court, en pixels, de l'image décodée pour un fond flou.
 *
 * Agrandie sur tout l'écran, une image de cette taille n'a plus de détail à
 * montrer : le filtrage bilinéaire de l'agrandissement fait le flou à lui seul.
 * Plus petit, les aplats deviennent des carreaux ; plus grand, des visages
 * redeviennent lisibles sur la box.
 */
private const val COTE_FLOU_PX = 40

/**
 * Modèle Coil d'une image destinée à un fond flou : la même URL, décodée en
 * miniature.
 *
 * **Pourquoi pas `Modifier.blur` seul.** Il repose sur `RenderEffect`, qui
 * n'existe qu'à partir d'Android 12 (API 31). En dessous il ne fait *rien* :
 * sur la Mi Box (API 28) le fond « flou » s'affichait net, et l'affiche de
 * repli du hero apparaissait étirée sur tout le cadre. La miniature agrandie
 * floute partout, sans effet de rendu ni passe supplémentaire, et coûte moins
 * qu'un décodage pleine taille : quelques kilo-octets de bitmap au lieu de
 * plusieurs mégas.
 *
 * L'URL ne change pas, si bien que le cache disque de Coil sert le fichier
 * déjà téléchargé pour l'affiche ou le fond net. Seule la clé mémoire diffère,
 * puisqu'elle porte la taille.
 *
 * `Precision.EXACT` : sans lui, Android s'arrête au sous-échantillonnage par
 * puissance de deux le plus proche et peut rendre une image bien plus grande
 * que demandé, donc trop nette.
 */
@Composable
fun rememberModeleFlou(url: String?): Any? {
    if (url == null) return null
    val context = LocalPlatformContext.current
    return remember(url, context) {
        ImageRequest.Builder(context)
            .data(url)
            .size(COTE_FLOU_PX)
            .precision(Precision.EXACT)
            .build()
    }
}

/**
 * Flou complémentaire, appliqué par-dessus la miniature de [rememberModeleFlou].
 *
 * Effectif à partir de l'API 31 et sur desktop, sans effet en dessous : il
 * adoucit seulement les arêtes de l'agrandissement là où il existe. Le rendu
 * reste correct sans lui, c'est la miniature qui porte le flou.
 */
fun Modifier.flouComplementaire(rayon: Dp): Modifier = blur(rayon)
