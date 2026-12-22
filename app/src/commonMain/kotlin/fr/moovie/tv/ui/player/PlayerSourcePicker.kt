package fr.moovie.tv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.usecase.orderedLinksFor
import fr.moovie.tv.core.sources.usecase.qualityLabel
import fr.moovie.tv.data.sources.ExtractorRegistry
import fr.moovie.tv.data.sources.hosterLabel
import fr.moovie.tv.data.sources.isStreamPlayable
import fr.moovie.tv.resources.Res
import fr.moovie.tv.resources.player_source_change
import fr.moovie.tv.resources.player_source_dead
import fr.moovie.tv.resources.player_source_failed
import fr.moovie.tv.resources.player_source_hint
import fr.moovie.tv.resources.player_source_switching
import fr.moovie.tv.resources.player_source_title
import fr.moovie.tv.ui.components.MoovieButton
import fr.moovie.tv.ui.theme.MOOVIE_ACCENT
import fr.moovie.tv.ui.theme.MOOVIE_ERROR
import fr.moovie.tv.ui.theme.MoovieShape
import org.jetbrains.compose.resources.stringResource

// ── Modèle pur (testé en JVM, sans Compose) ─────────────────────────────────

/** Une source telle qu'elle figure dans la modale « Source » du lecteur. */
data class SourcePickerEntry(
    val link: EmbedLink,
    /** Hauteur mesurée, 0 si inconnue. */
    val height: Int,
    /** La sonde a conclu que la source ne répond pas. Elle reste choisissable. */
    val dead: Boolean,
    /** C'est la source en cours de lecture. */
    val current: Boolean,
    /** Rang quand deux liens ne se distinguent ni par hébergeur ni par variante. */
    val rank: Int?,
)

/** Les sources d'une même langue, dans l'ordre où la cascade les essaierait. */
data class SourcePickerSection(val language: String, val entries: List<SourcePickerEntry>)

/** Clé des liens sans langue déclarée : on ne l'invente pas, on la range à part. */
private const val SANS_LANGUE = "?"

/**
 * Regroupe **toutes** les sources du titre par langue, pour la modale du lecteur.
 *
 * Même ordre que le panneau de la fiche, puisque c'est la même fonction qui
 * classe : langue préférée (celle qui joue) en tête, puis les autres dans l'ordre
 * où les catalogues les ont livrées ; à l'intérieur d'une langue, le classement
 * de la cascade. Les sources que la sonde a vues mortes descendent en fin de
 * groupe, sans disparaître : la sonde a des faux négatifs.
 */
fun sourcePickerSections(
    links: List<EmbedLink>,
    heights: Map<String, Int>,
    dead: Set<String>,
    currentUrl: String,
    preferred: String?,
): List<SourcePickerSection> {
    val parLangue = links.distinctBy { it.url }.groupBy { it.language ?: SANS_LANGUE }
    val ordre = (listOfNotNull(preferred?.takeIf { parLangue.containsKey(it) }) + parLangue.keys).distinct()

    return ordre.map { langue ->
        val groupe = parLangue.getValue(langue)
        val classees = if (langue == SANS_LANGUE) {
            groupe.sortedByDescending { heights[it.url] ?: 0 }
        } else {
            orderedLinksFor(groupe, preferred = langue, heights = heights)
        }
        // `sortedBy` est stable : les mortes descendent sans changer l'ordre des autres.
        val ordonnees = classees.sortedBy { it.url in dead }

        val compte = ordonnees.groupingBy { it.hoster to it.variant }.eachCount()
        val vus = mutableMapOf<Pair<String, String?>, Int>()
        SourcePickerSection(
            language = langue,
            entries = ordonnees.map { link ->
                val id = link.hoster to link.variant
                val rang = (vus[id] ?: 0) + 1
                vus[id] = rang
                SourcePickerEntry(
                    link = link,
                    height = heights[link.url] ?: 0,
                    dead = link.url in dead,
                    current = link.url == currentUrl,
                    rank = rang.takeIf { (compte[id] ?: 1) > 1 },
                )
            },
        )
    }
}

/** Marge gardée avant la fin : reprendre à la dernière seconde éteint le film aussitôt. */
private const val FIN_MARGE_MS = 1_000L

/**
 * Position à reprendre après une bascule de source.
 *
 * Une durée inconnue (zéro ou négative, ce que rend le moteur avant la première
 * image) laisse la position telle quelle ; une position négative ne veut rien dire.
 */
fun positionApresBascule(positionMs: Long, dureeMs: Long): Long {
    val position = positionMs.coerceAtLeast(0L)
    return if (dureeMs > FIN_MARGE_MS) position.coerceAtMost(dureeMs - FIN_MARGE_MS) else position
}

/**
 * Garde de génération des bascules.
 *
 * Chaque choix ouvre une résolution ; seule la plus récente a le droit de toucher
 * au lecteur. Un choix précédent qui finit après un nouveau, ou après la fermeture
 * de la modale, serait sinon remonté par-dessus le flux qu'on regarde.
 */
class BasculeGarde {
    private var generation = 0

    /** Ouvre une résolution et rend son jeton. */
    fun ouvre(): Int = ++generation

    /** Vrai si le jeton est celui de la résolution la plus récente. */
    fun estCourant(jeton: Int): Boolean = jeton == generation

    /** Invalide toute résolution en vol (fermeture de la modale, changement d'épisode). */
    fun annule() {
        generation++
    }
}

/**
 * Fenêtre après une bascule pendant laquelle une erreur du lecteur est imputée au
 * nouveau flux : on revient alors à l'ancien, plutôt que de sortir vers la cascade.
 */
const val BASCULE_FENETRE_ECHEC_MS = 15_000L

/** Durée pendant laquelle le lecteur affiche le repli après une bascule ratée. */
const val BASCULE_REPLI_AFFICHAGE_MS = 4_000L

/** Vrai si une erreur à [maintenantMs] tombe dans la fenêtre qui suit la bascule débutée à [debutMs]. */
fun dansFenetreBascule(debutMs: Long, maintenantMs: Long): Boolean =
    maintenantMs - debutMs in 0L..BASCULE_FENETRE_ECHEC_MS

/** Ce qui joue : le flux résolu et la source d'où il vient, de quoi le remonter tel quel. */
data class FluxEnCours(val stream: PlayableStream, val source: EmbedLink)

/**
 * Une bascule dont le nouveau flux n'a pas encore prouvé qu'il joue. [precedent]
 * est le flux à remonter si l'erreur arrive dans la fenêtre, [positionMs] la
 * position à reprendre, [debutMs] l'instant de la bascule.
 */
data class BasculeEnVerif(val precedent: FluxEnCours, val positionMs: Long, val debutMs: Long)

/**
 * Résout une source choisie dans le lecteur, avec le même verdict que la fiche :
 * le flux doit être servi **et** jouable, durée annoncée comprise. Rend null
 * sinon, et l'appelant garde alors le flux en cours.
 */
suspend fun resoudreBascule(link: EmbedLink, dureeMinutes: Int?): PlayableStream? =
    runCatching { ExtractorRegistry.resolve(link) }.getOrNull()
        ?.takeIf { it.url.isNotBlank() }
        ?.takeIf { runCatching { isStreamPlayable(it, dureeMinutes) }.getOrDefault(false) }

// ── Entrée de menu ──────────────────────────────────────────────────────────

/**
 * Entrée « Changer de source » du menu Paramètres. Vide, donc absente du menu,
 * quand il n'y a rien d'autre à choisir.
 */
@Composable
fun sourceSection(enabled: Boolean, onOpen: () -> Unit): PlayerOptionSection =
    PlayerOptionSection(
        stringResource(Res.string.player_source_title),
        if (enabled) {
            listOf(PlayerOption(stringResource(Res.string.player_source_change), false, onOpen))
        } else {
            emptyList()
        },
    )

// ── Modale ──────────────────────────────────────────────────────────────────

private sealed interface PickerRow {
    data class Header(val title: String) : PickerRow
    data class Item(val entry: SourcePickerEntry) : PickerRow
}

/**
 * La liste des sources du titre, groupée par langue, au D-pad.
 *
 * Le focus va sur la source en cours (ou la première). Retour et clic hors de la
 * modale la ferment ; le lecteur reste en place, en lecture, pendant tout le temps
 * où l'on choisit.
 *
 * @param switchingUrl lien en cours de résolution, pour l'indicateur.
 * @param failed le dernier choix n'a pas donné de flux jouable.
 */
@Composable
fun PlayerSourcesDialog(
    sections: List<SourcePickerSection>,
    switchingUrl: String?,
    failed: Boolean,
    onPick: (EmbedLink) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val rows = remember(sections) {
        buildList {
            sections.forEach { section ->
                add(PickerRow.Header(section.language))
                section.entries.forEach { add(PickerRow.Item(it)) }
            }
        }
    }
    val focusIndex = rows.indexOfFirst { it is PickerRow.Item && it.entry.current }
        .takeIf { it >= 0 }
        ?: rows.indexOfFirst { it is PickerRow.Item }
    // La liste est bornée à 420 dp : sur un long catalogue, la source en cours peut
    // tomber hors de l'écran, donc non composée, et un `requestFocus` sur une ligne
    // absente échoue en silence (la télécommande reste sans focus). On ouvre la liste
    // directement sur elle, en gardant l'en-tête de sa langue au-dessus quand il précède.
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = when {
            focusIndex <= 0 -> 0
            rows[focusIndex - 1] is PickerRow.Header -> focusIndex - 1
            else -> focusIndex
        },
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                // Plafond, pas largeur fixe : même raison que les autres menus du lecteur.
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(MoovieShape)
                .background(Color(0xF5161616))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.player_source_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                stringResource(Res.string.player_source_hint),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.6f),
            )
            when {
                switchingUrl != null -> Text(
                    stringResource(Res.string.player_source_switching),
                    style = MaterialTheme.typography.labelMedium,
                    color = MOOVIE_ACCENT,
                )
                failed -> Text(
                    stringResource(Res.string.player_source_failed),
                    style = MaterialTheme.typography.labelMedium,
                    color = MOOVIE_ERROR,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                itemsIndexed(rows) { index, row ->
                    when (row) {
                        is PickerRow.Header -> Text(
                            row.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MOOVIE_ACCENT,
                            modifier = Modifier.padding(top = if (index == 0) 0.dp else 6.dp),
                        )
                        is PickerRow.Item -> SourcePickerRow(
                            entry = row.entry,
                            onClick = { onPick(row.entry.link) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (index == focusIndex) {
                                        Modifier.focusRequester(firstFocus)
                                    } else {
                                        Modifier
                                    },
                                ),
                        )
                    }
                }
            }
        }
        // Dans le contenu du Dialog : sa fenêtre se compose après l'appelant, et un
        // effet lancé dehors pouvait demander le focus avant que la ligne existe.
        LaunchedEffect(Unit) {
            if (focusIndex < 0) return@LaunchedEffect
            // Après la première mise en page, filet si la ligne visée n'est pas
            // affichée (liste déjà déplacée) : la ramener à l'écran.
            withFrameNanos { }
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == focusIndex }) {
                listState.scrollToItem(focusIndex)
            }
            // La ligne n'est attachée qu'après une passe de mise en page : quelques
            // images de tolérance plutôt qu'un essai unique dont l'échec est avalé.
            repeat(FOCUS_ESSAIS) {
                withFrameNanos { }
                if (runCatching { firstFocus.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }
    }
}

/** Nombre d'images pendant lesquelles on retente de poser le focus à l'ouverture. */
private const val FOCUS_ESSAIS = 5

/**
 * Une source : hébergeur (et rang), puis la ligne de détail. La source en cours
 * est marquée par `selected` (contour vert), jamais par une puce dans le libellé.
 */
@Composable
private fun SourcePickerRow(
    entry: SourcePickerEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val detail = listOfNotNull(
        entry.link.provider?.takeIf { it.isNotBlank() },
        qualityLabel(entry.height.takeIf { it > 0 }),
        stringResource(Res.string.player_source_dead).takeIf { entry.dead },
    ).joinToString(" · ")

    // Interroge tous les extracteurs du registre : une fois par lien suffit.
    val nom = remember(entry.link) { hosterLabel(entry.link) }

    MoovieButton(onClick = onClick, selected = entry.current, modifier = modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                buildString {
                    append(nom)
                    entry.rank?.let { append(" · $it") }
                },
                style = MaterialTheme.typography.titleSmall,
                color = if (entry.dead) Color.White.copy(alpha = 0.45f) else Color.Unspecified,
            )
            if (detail.isNotEmpty()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.55f),
                )
            }
        }
    }
}
