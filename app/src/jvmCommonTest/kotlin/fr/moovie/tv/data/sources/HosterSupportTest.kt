package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.usecase.UNSUPPORTED_HOSTERS
import fr.moovie.tv.core.sources.usecase.isHosterSupported
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Cohérence de `UNSUPPORTED_HOSTERS` avec les extracteurs réellement câblés.
 *
 * La liste est écrite à la main d'après une sonde, et elle vieillit : un
 * hébergeur réparé depuis (alias VOE, vidzy) y restait, et `keepSupportedHosters`
 * écartait ses liens **avant** la cascade. L'extracteur existait, marchait, et ne
 * servait jamais. Aucun test ne le voyait, puisque chaque moitié était juste prise
 * isolément.
 *
 * Ce test relie les deux moitiés, sans réseau : un nom de la liste ne doit être
 * revendiqué par aucun extracteur actif ([ExtractorRegistry.canResolve]). Les
 * contrôles d'accès ([AccessGatedExtractor]) restent revendiqués pour la sonde mais
 * ne sont pas actifs : ils peuvent, et doivent, rester dans la liste.
 */
class HosterSupportTest {

    /**
     * Un lien tel qu'un catalogue l'émettrait pour cet hébergeur : le nom vient de
     * [hosterOf], donc du premier label du domaine. Deux TLD, parce que certains
     * extracteurs n'en reconnaissent qu'une partie.
     */
    private fun liensPour(hoster: String) = listOf(
        "https://$hoster.com/e/abc123",
        "https://$hoster.to/e/abc123",
    )

    @Test
    fun `aucun hebergeur ecarte n est revendique par un extracteur actif`() {
        val enTrop = UNSUPPORTED_HOSTERS.filter { hoster ->
            liensPour(hoster).any { ExtractorRegistry.canResolve(it) }
        }

        assertTrue(
            enTrop.isEmpty(),
            "Revendiqués par un extracteur actif, donc à retirer de UNSUPPORTED_HOSTERS " +
                "(après une sonde HosterHealthProbeTest) : $enTrop",
        )
    }

    /**
     * Le sens inverse, sur les cas qui ont motivé ce test : des liens qu'un
     * extracteur actif sait lire ne doivent pas être écartés à l'agrégation.
     */
    @Test
    fun `les hebergeurs repares ne sont plus ecartes`() {
        listOf("vidzy", "jefferycontrolmodel", "jessicayeahcatch", "bryantenunder").forEach { hoster ->
            assertTrue(
                liensPour(hoster).any { ExtractorRegistry.canResolve(it) },
                "$hoster n'est plus revendiqué : vérifier l'extracteur avant de toucher la liste",
            )
            assertTrue(isHosterSupported(hoster), "$hoster est encore écarté à tort")
        }
    }

    /** Les contrôles d'accès restent exclus : les proposer, c'est afficher un échec certain. */
    @Test
    fun `les hebergeurs a acces controle restent ecartes`() {
        listOf("filemoon", "wishonly", "listeamed", "kaydendown", "bysebuho").forEach { hoster ->
            val extracteur = ExtractorRegistry.extractorFor(liensPour(hoster).first())
            assertTrue(extracteur is AccessGatedExtractor, "$hoster n'est plus un contrôle d'accès")
            assertTrue(!isHosterSupported(hoster), "$hoster ne doit pas être proposé")
        }
    }
}
