package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Wiflix - **sans réseau**. Aucun chemin direct vers l'origine : le provider rend une
 * liste vide, sans jamais interroger le réseau, pour tout titre (voir [WiflixProvider]).
 */
class WiflixProviderTest {

    private class Enregistreur : HttpGateway {
        val demandes = mutableListOf<HttpRequest>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            demandes += request
            return HttpResponse(status = 200, url = request.url, body = "let allSources = [];")
        }
    }

    @Test
    fun `un film rend une liste vide sans aucune requete`() = runTest {
        val gw = Enregistreur()

        assertTrue(WiflixProvider(gw).sourcesFor(MediaRef.Movie(693134, "Dune : Deuxième partie", "2024")).isEmpty())
        assertTrue(gw.demandes.isEmpty())
    }

    @Test
    fun `un episode rend une liste vide sans aucune requete`() = runTest {
        val gw = Enregistreur()

        assertTrue(
            WiflixProvider(gw)
                .sourcesFor(MediaRef.Episode(1429, "L'Attaque des Titans", null, 1, 5))
                .isEmpty(),
        )
        assertTrue(gw.demandes.isEmpty())
    }
}
