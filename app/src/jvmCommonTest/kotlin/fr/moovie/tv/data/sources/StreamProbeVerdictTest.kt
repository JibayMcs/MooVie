package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * La sonde de lecture doit répondre comme le lecteur, et dire la différence entre
 * « l'hébergeur n'a rien répondu » et « l'hébergeur a refusé ».
 *
 * Constat à l'origine : veev était noté « résolu mais refusé » alors que la
 * passerelle ne recevait **aucune réponse** du CDN (timeout, pas de 403).
 */
class StreamProbeVerdictTest {

    /** Enregistre chaque requête ; [repondre] décide de la réponse (null = aucune réponse). */
    private class Enregistreur(
        private val repondre: (HttpRequest) -> HttpResponse?,
    ) : HttpGateway {
        val requetes = mutableListOf<HttpRequest>()
        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            requetes += request
            return repondre(request)
        }
    }

    private fun reponse(url: String, statut: Int, type: String? = "video/mp4") = HttpResponse(
        status = statut,
        url = url,
        headers = if (type == null) emptyMap() else mapOf("Content-Type" to type),
    )

    /** Les en-têtes exacts du flux rendu par veev (Referer, Origin, Accept-Language, UA). */
    private val veev = PlayableStream(
        url = "https://s-gb-102760.veevcdn.co/FhQB/film.mp4",
        format = StreamFormat.MP4,
        headers = VeevExtractor.playbackHeaders(),
    )

    @Test
    fun `aucune reponse ni au HEAD ni au GET est injoignable, pas refuse`() = runTest {
        val gw = Enregistreur { null }

        val verdict = verifierFlux(veev, gw)

        assertIs<VerdictFlux.Injoignable>(verdict)
        assertFalse(isStreamPlayable(veev, http = gw))
    }

    @Test
    fun `un 403 sur le GET est un refus avec son statut`() = runTest {
        val gw = Enregistreur { r -> reponse(r.url, 403, type = "text/html") }

        val verdict = verifierFlux(veev, gw)

        assertEquals(VerdictFlux.Refuse(403, "text/html"), verdict)
    }

    @Test
    fun `une page html servie en 200 est un refus, pas un flux`() = runTest {
        val gw = Enregistreur { r -> reponse(r.url, 200, type = "text/html; charset=utf-8") }

        assertIs<VerdictFlux.Refuse>(verifierFlux(veev, gw))
    }

    @Test
    fun `un HEAD sans reponse laisse sa chance au GET qui repond`() = runTest {
        val gw = Enregistreur { r ->
            if (r.method == HttpMethod.HEAD) null else reponse(r.url, 206)
        }

        assertEquals(VerdictFlux.Jouable, verifierFlux(veev, gw))
    }

    @Test
    fun `un HEAD 200 video suffit sans GET`() = runTest {
        val gw = Enregistreur { r -> reponse(r.url, 200) }

        assertEquals(VerdictFlux.Jouable, verifierFlux(veev, gw))
        assertEquals(1, gw.requetes.size)
    }

    @Test
    fun `une url vide n'est pas envoyee`() = runTest {
        val gw = Enregistreur { r -> reponse(r.url, 200) }

        assertEquals(VerdictFlux.SansUrl, verifierFlux(veev.copy(url = " "), gw))
        assertTrue(gw.requetes.isEmpty())
    }

    /**
     * Le lecteur envoie les en-têtes du flux rendu à chaque requête, la sonde aussi :
     * sans Origin ni Accept-Language, le CDN veev répond 403 (jeton lié à la langue).
     */
    @Test
    fun `chaque requete de la sonde porte les en-tetes du flux rendu`() = runTest {
        val gw = Enregistreur { r ->
            if (r.method == HttpMethod.HEAD) reponse(r.url, 403) else reponse(r.url, 206)
        }

        verifierFlux(veev, gw)

        assertEquals(2, gw.requetes.size, "HEAD refusé puis GET de repli")
        for (requete in gw.requetes) {
            for ((nom, valeur) in veev.headers) {
                assertEquals(valeur, requete.headers[nom], "$nom absent de ${requete.method}")
            }
        }
        assertEquals("fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7", gw.requetes.last().headers["Accept-Language"])
        assertEquals("https://veev.to", gw.requetes.last().headers["Origin"])
    }

    @Test
    fun `le GET de repli est borne a deux octets`() = runTest {
        val gw = Enregistreur { r -> if (r.method == HttpMethod.HEAD) reponse(r.url, 403) else reponse(r.url, 206) }

        verifierFlux(veev, gw)

        val get = gw.requetes.single { it.method == HttpMethod.GET }
        assertEquals("bytes=0-1", get.headers["Range"])
        assertTrue(get.binary)
    }
}
