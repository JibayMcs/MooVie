package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * fstream - choix du résultat de recherche (`searchBestMatch`), **sans réseau**.
 *
 * Le moteur de recherche renvoie la liste des titres ; le provider n'en retient
 * qu'un, ou aucun. Une série sans année et sans titre exact ne doit pas prendre
 * une **autre** série : son épisode homonyme serait joué à la place du bon
 * (relevé du 01/12/2026, « Pretty Little Liars » servie par « The Perfectionists »).
 * Le comportement voulu est donc null, et aucune page d'épisodes n'est demandée.
 */
class FstreamSearchTest {

    private class Fake(private val recherche: String) : HttpGateway {
        val requetes = mutableListOf<HttpRequest>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requetes += request
            return if ("search.php" in request.url) {
                HttpResponse(200, request.url, body = recherche)
            } else {
                null
            }
        }
    }

    private fun resultat(titre: String, lien: String) =
        """<div class="search-item"><div class="search-title">$titre</div>""" +
            """<div onclick="location.href='$lien'"></div></div>"""

    /** Sans titre exact ni année, seul un titre de même nom de base est admis : aucun ici. */
    @Test
    fun `une serie sans annee et sans titre exact ne prend pas une autre serie`() = runTest {
        val gw = Fake(resultat("The Perfectionists - Saison 1", "/12-the-perfectionists.html"))

        val sources = FstreamProvider(gw).sourcesFor(MediaRef.Episode(1, "Pretty Little Liars", null, 1, 5))

        assertTrue(sources.isEmpty())
        assertTrue(gw.requetes.none { "episodes_p.php" in it.url || "film_api.php" in it.url })
    }

    /** Témoin : avec le titre exact, la même recherche ouvre bien la page de la bonne série. */
    @Test
    fun `une serie sans annee au titre exact est retrouvee`() = runTest {
        val gw = Fake(
            resultat("The Perfectionists - Saison 1", "/13-the-perfectionists.html") +
                resultat("Pretty Little Liars - Saison 1", "/12-pretty-little-liars.html"),
        )

        FstreamProvider(gw).sourcesFor(MediaRef.Episode(1, "Pretty Little Liars", null, 1, 5))

        assertTrue(gw.requetes.any { "episodes_p.php?id=12" in it.url })
        assertTrue(gw.requetes.none { "episodes_p.php?id=13" in it.url })
    }
}
