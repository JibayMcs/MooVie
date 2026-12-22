package fr.moovie.tv.ui.details

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import fr.moovie.tv.core.sources.usecase.qualityLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Ce que les sondes ont appris des liens de la fiche, par URL d'embed.
 *
 * Sorti de [DetailsViewModel] pour être vérifiable seul. Chaque ajout passe par
 * `update` : `flow.value = flow.value + x` lit puis écrit en deux temps, et deux
 * mesures qui aboutissent ensemble depuis deux fils en perdraient une, sans rien
 * d'autre à l'écran qu'une ligne restée sur « mesure… ». Aujourd'hui les appelants
 * sont tous sur le fil principal ; la garantie ne doit pas en dépendre.
 */
internal class MesuresLiens {

    private val _statuts = MutableStateFlow<Map<String, LinkStatus>>(emptyMap())
    val statuts: StateFlow<Map<String, LinkStatus>> = _statuts

    private val _hauteurs = MutableStateFlow<Map<String, Int>>(emptyMap())
    val hauteurs: StateFlow<Map<String, Int>> = _hauteurs

    private val _libelles = MutableStateFlow<Map<String, String>>(emptyMap())
    val libelles: StateFlow<Map<String, String>> = _libelles

    private val _variantes = MutableStateFlow<Map<String, List<Int>>>(emptyMap())
    val variantes: StateFlow<Map<String, List<Int>>> = _variantes

    /** La sonde de ce lien vient de partir. */
    fun enCours(url: String) {
        _statuts.update { it + (url to LinkStatus.CHECKING) }
    }

    /**
     * Publie une mesure, qu'elle vienne du réseau ou du magasin.
     *
     * Un seul chemin pour les deux : c'est ce qui garantit qu'une source relue
     * du disque s'affiche et se classe exactement comme une source sondée à
     * l'instant. Deux chemins auraient divergé au premier champ ajouté, et le
     * symptôme aurait été un classement qui change après un redémarrage.
     */
    fun publie(url: String, definitions: List<Int>, jouable: Boolean) {
        if (!jouable) {
            _statuts.update { it + (url to LinkStatus.DEAD) }
            return
        }
        _statuts.update { it + (url to LinkStatus.OK) }
        // La hauteur **et** le libellé : la première sert au classement des
        // sources et au menu du lecteur, le second à l'affichage. Déduire
        // l'une de l'autre après coup, c'est trier « 1080p » et « 720p »
        // comme des chaînes de caractères.
        definitions.firstOrNull()?.let { haut ->
            _hauteurs.update { it + (url to haut) }
            qualityLabel(haut)?.let { libelle -> _libelles.update { it + (url to libelle) } }
        }
        if (definitions.isNotEmpty()) {
            _variantes.update { it + (url to definitions) }
        }
    }
}

/**
 * L'entrée d'**un** lien dans une carte de mesures, observée seule.
 *
 * Chaque sonde remplace la carte entière. La lire directement abonne la ligne à
 * toutes les autres : 28 sources, c'était 28 fois toutes les lignes recomposées.
 * L'état dérivé n'avertit son lecteur que si **sa** valeur a changé.
 *
 * Ne vaut que si [mesures] traverse l'écran sans être lu en route : d'où un
 * `State` passé tel quel depuis la plateforme, et non la carte qu'il contient.
 */
@Composable
internal fun <T> rememberMesure(mesures: State<Map<String, T>>, url: String): State<T?> =
    remember(mesures, url) { derivedStateOf { mesures.value[url] } }
