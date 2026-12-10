package fr.moovie.tv.ui.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes

/**
 * Règles du lecteur Android sorties de l'écran pour être testées sans lui :
 * l'épisode qui vient après celui-ci, et les sous-titres à remonter avec un média.
 */

/**
 * L'épisode à ouvrir après [courant], ou null s'il n'y en a pas (film, dernier
 * épisode de la série, suite inconnue).
 *
 * [prochaineSaison] et [prochainEpisode] viennent de la fiche, qui connaît le
 * découpage de la série. « Épisode + 1 » tomberait dans le vide en fin de saison
 * et ouvrirait une fiche sans épisode après le dernier : c'est pourquoi tous les
 * chemins vers la suite (bouton, générique passé, commande système, fin de
 * lecture) passent par ici.
 */
internal fun episodeSuivant(courant: PlaybackId?, prochaineSaison: Int, prochainEpisode: Int): PlaybackId? =
    courant
        ?.takeIf { it.isTv && prochaineSaison > 0 && prochainEpisode > 0 }
        ?.copy(season = prochaineSaison, episode = prochainEpisode)

/**
 * Un sous-titre annexe, monté à côté du flux. [source] est une URL pour ceux du
 * flux, un chemin de fichier pour le fichier externe ([local]).
 */
internal data class SousTitreAnnexe(
    val source: String,
    val mimeType: String,
    val langue: String?,
    val local: Boolean,
)

/**
 * Les sous-titres à monter avec un média : ceux que la source fournit
 * ([duFlux], langue vers URL), puis le fichier externe en cours s'il y en a un.
 *
 * C'est la liste complète, et non une retouche de l'existant : remonter un média
 * (changement de qualité, bascule de source, retour au flux précédent) repart
 * d'un `MediaItem` neuf. Oublier le fichier externe à ce moment laissait le
 * souhait du contrôleur sur « externe » alors qu'aucune piste ne pouvait plus le
 * réaliser : les sous-titres disparaissaient sans que le menu le dise.
 */
internal fun sousTitresAnnexes(duFlux: Map<String, String>, fichierExterne: String?): List<SousTitreAnnexe> =
    duFlux.mapNotNull { (langue, url) ->
        if (url.isBlank()) return@mapNotNull null
        SousTitreAnnexe(
            source = url,
            mimeType = if (url.endsWith(".srt", true)) MimeTypes.APPLICATION_SUBRIP else MimeTypes.TEXT_VTT,
            langue = langue,
            local = false,
        )
    } + listOfNotNull(
        fichierExterne?.takeIf { it.isNotBlank() }?.let {
            SousTitreAnnexe(source = it, mimeType = MimeTypes.APPLICATION_SUBRIP, langue = null, local = true)
        },
    )

/** La configuration Media3 d'un sous-titre annexe. */
internal fun SousTitreAnnexe.versConfiguration(): MediaItem.SubtitleConfiguration =
    if (local) {
        sousTitreExterneConfiguration(source)
    } else {
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(source))
            .setMimeType(mimeType)
            .setLanguage(langue)
            .build()
    }

/**
 * Le fichier externe (SRT recalé, dans le cache), tel que le contrôleur le
 * reconnaît parmi les pistes du flux : par [EXTERNAL_SUBTITLE_ID].
 */
internal fun sousTitreExterneConfiguration(chemin: String): MediaItem.SubtitleConfiguration =
    MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(java.io.File(chemin)))
        .setMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        // Marqueur pour retrouver *notre* piste parmi celles du flux : le
        // drapeau « par défaut » ne suffit pas, ExoPlayer lui préfère volontiers
        // une piste intégrée (du CEA-608, ici).
        .setId(EXTERNAL_SUBTITLE_ID)
        .build()

/** Le média complet d'un flux : son URL et tous ses sous-titres annexes. */
internal fun mediaItemPour(url: String, duFlux: Map<String, String>, fichierExterne: String?): MediaItem =
    MediaItem.Builder()
        .setUri(url)
        .setSubtitleConfigurations(sousTitresAnnexes(duFlux, fichierExterne).map { it.versConfiguration() })
        .build()

/**
 * Les sous-titres d'un média déjà monté, avec [externe] à la place du fichier
 * externe précédent (ou sans fichier externe si [externe] est null).
 *
 * Ceux du flux restent, et devant : même liste, même ordre que [mediaItemPour].
 * Charger un SRT ne retirait sinon que les pistes annexes du flux, que le menu
 * proposait encore et qu'un remontage ([mediaItemPour]) aurait rendues.
 * Générique pour se tester sans Media3 (dont `Uri` n'existe pas hors appareil).
 */
internal fun <T> avecFichierExterne(existantes: List<T>, estExterne: (T) -> Boolean, externe: T?): List<T> =
    existantes.filterNot(estExterne) + listOfNotNull(externe)

/** [avecFichierExterne] sur les configurations Media3 d'un `MediaItem` monté. */
internal fun configurationsAvecExterne(
    existantes: List<MediaItem.SubtitleConfiguration>,
    chemin: String?,
): List<MediaItem.SubtitleConfiguration> =
    avecFichierExterne(
        existantes,
        estExterne = { it.id == EXTERNAL_SUBTITLE_ID },
        externe = chemin?.takeIf { it.isNotBlank() }?.let(::sousTitreExterneConfiguration),
    )
