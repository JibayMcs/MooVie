package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.MediaRef
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import fr.moovie.tv.data.store.useFileStores
import fr.moovie.tv.data.store.useInMemoryStores
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * fstream - reprise sur panne passagère, bascule de domaine, et lecteurs, sans
 * réseau ni attente.
 *
 * - Un 429 se reprend **une fois sur le même domaine** ; s'il revient, la liste
 *   est vide et le secours n'est jamais essayé (une limitation de débit ne se
 *   contourne pas en changeant de domaine).
 * - Un 500/502/504 ou une panne réseau qui persiste ouvre le secours de l'annuaire,
 *   en une seule requête. Un 503 se reprend une fois sur le même domaine mais
 *   n'ouvre jamais le secours (il peut être un défi anti-bot). Il n'est retenu que s'il répond ; sinon rien ne change.
 * - Un 403 ne se reprend jamais et n'ouvre jamais le secours.
 *
 * Le délai est injecté : sur la JVM, `dispatcherEs` est `Dispatchers.IO` et le
 * temps virtuel de `runTest` ne le couvre pas. Les tests notent les délais
 * demandés au lieu de les subir.
 */
class FstreamRetryTest {

    @BeforeTest
    fun avant() {
        // Même discipline que les autres tests de l'annuaire : objet de processus,
        // remis à zéro, et magasins en mémoire pour ne pas toucher à la vraie copie.
        useInMemoryStores()
        DomainBook.oublie()
    }

    @AfterTest
    fun apres() {
        DomainBook.oublie()
        useFileStores()
    }

    private val film = MediaRef.Movie(550, "Fight Club", "1999")
    private val episode = MediaRef.Episode(550, "Fight Club", "1999", 1, 1)

    private val principal = "https://principal.example"
    private val secours = "https://secours.example"

    private val annuaire = """
        {"version":1,"providers":{"fstream":["$principal","$secours"]}}
    """.trimIndent()

    private val recherche = """
        <div class="search-item"><div class="search-title">Fight Club (1999)</div>
        <div onclick="location.href='/550-fight-club.html'"></div></div>
    """.trimIndent()

    private val lecteurs = """{"players":{"vidzy":{"default":"https://cdn.example/fc.m3u8"}}}"""

    private val episodes = """{"vf":{"1":{"premium":"https://cdn.example/ep.m3u8"}}}"""

    private fun reponse(
        statut: Int,
        url: String,
        corps: String? = null,
        entetes: Map<String, String> = emptyMap(),
    ) = HttpResponse(status = statut, url = url, headers = entetes, body = corps)

    /** Statuts successifs d'un même point d'accès ; le dernier se répète. */
    private class Statuts(vararg valeurs: Int) {
        private val file = valeurs.toList()
        private var i = 0
        fun suivant(): Int = file[minOf(i++, file.lastIndex)]
    }

    /**
     * Passerelle scriptée par l'appelant. L'annuaire ([annuaire] non nul) répond
     * à `domains.json` ; sans lui, la requête reste sans réponse, comme une
     * annuaire injoignable. Les requêtes vers l'annuaire ne sont pas comptées.
     */
    private class Passerelle(
        private val annuaire: String? = null,
        private val repond: (HttpRequest) -> HttpResponse?,
    ) : HttpGateway {
        val requetes = mutableListOf<HttpRequest>()

        override suspend fun fetch(request: HttpRequest): HttpResponse? {
            if (request.url.endsWith("domains.json")) {
                return annuaire?.let { HttpResponse(status = 200, url = request.url, headers = emptyMap(), body = it) }
            }
            requetes += request
            return repond(request)
        }

        fun vers(prefixe: String) = requetes.count { it.url.startsWith(prefixe) }
    }

    private fun provider(gateway: HttpGateway, attentes: MutableList<Long>) =
        FstreamProvider(gateway, attente = { attentes += it })

    private fun recherchePrincipale() = "$principal/engine/ajax/search.php"
    private fun rechercheSecours() = "$secours/engine/ajax/search.php"

    @Test
    fun `un 429 suivi d'un 200 trouve les sources apres une seule reprise`() = runTest {
        val statuts = Statuts(429, 200)
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(statuts.suivant(), r.url, recherche)
                "film_api.php" in r.url -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertEquals("https://cdn.example/fc.m3u8", sources.single().url)
        assertEquals(2, gw.vers("$principal/engine/ajax/search.php"))
        assertEquals(listOf(1_500L), attentes)
    }

    @Test
    fun `deux 429 sur le principal rendent une liste vide, sans jamais basculer sur le secours`() = runTest {
        val gw = Passerelle(annuaire) { r -> reponse(429, r.url) }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertTrue(sources.isEmpty())
        assertEquals(2, gw.vers(recherchePrincipale()))
        assertEquals(0, gw.vers(rechercheSecours()))
        assertEquals(1, attentes.size)
    }

    @Test
    fun `un 503 puis un 429 sur le principal ne bascule pas non plus sur le secours`() = runTest {
        val statuts = Statuts(503, 429)
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> reponse(statuts.suivant(), r.url)
                else -> reponse(200, r.url, recherche)
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertTrue(sources.isEmpty())
        assertEquals(0, gw.vers(rechercheSecours()))
    }

    @Test
    fun `un 403 ne declenche aucune nouvelle tentative ni le secours`() = runTest {
        val gw = Passerelle(annuaire) { r -> reponse(403, r.url) }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertTrue(sources.isEmpty())
        assertEquals(1, gw.vers(recherchePrincipale()))
        assertEquals(0, gw.vers(rechercheSecours()))
        assertTrue(attentes.isEmpty())
    }

    @Test
    fun `une reponse directe 200 ne fait qu'une requete, recherche comme lecteurs`() = runTest {
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "film_api.php" in r.url -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertEquals(1, sources.size)
        assertEquals(1, gw.vers("$principal/engine/ajax/search.php"))
        assertEquals(1, gw.vers("$principal/engine/ajax/film_api.php"))
        assertTrue(attentes.isEmpty())
    }

    @Test
    fun `un episode en 200 direct ne fait qu'une requete sur episodes_p`() = runTest {
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "episodes_p.php" in r.url -> reponse(200, r.url, episodes)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(episode)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(1, gw.vers("$principal/engine/ajax/episodes_p.php"))
        assertTrue(attentes.isEmpty())
    }

    @Test
    fun `un Retry-After numerique est respecte mais plafonne a cinq secondes`() = runTest {
        var appels = 0
        val gw = Passerelle(annuaire) { r ->
            appels++
            if (appels == 1) reponse(429, r.url, entetes = mapOf("Retry-After" to "60"))
            else reponse(200, r.url, recherche)
        }
        val attentes = mutableListOf<Long>()

        provider(gw, attentes).sourcesFor(film)

        assertEquals(listOf(5_000L), attentes)
    }

    @Test
    fun `deux 502 sur le principal ouvrent le secours, qui repond et sert les lecteurs`() = runTest {
        val statuts = Statuts(502, 502)
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> reponse(statuts.suivant(), r.url)
                r.url == rechercheSecours() -> reponse(200, r.url, recherche)
                r.url.startsWith("$secours/engine/ajax/film_api.php") -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertEquals("https://cdn.example/fc.m3u8", sources.single().url)
        assertEquals(2, gw.vers(recherchePrincipale()))
        assertEquals(1, gw.vers(rechercheSecours()))
        // Une fois le secours retenu, les lecteurs viennent de lui, pas du principal.
        assertEquals(1, gw.vers("$secours/engine/ajax/film_api.php"))
        assertEquals(0, gw.vers("$principal/engine/ajax/film_api.php"))
    }

    @Test
    fun `secours en 502 rend une liste vide, sans promotion au prochain appel`() = runTest {
        // Le principal est en 502 deux fois, puis répond : au second appel, c'est
        // bien lui qui doit être interrogé en premier, et le secours ne revient pas.
        val statuts = Statuts(502, 502, 200)
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> reponse(statuts.suivant(), r.url, recherche)
                r.url == rechercheSecours() -> reponse(502, r.url)
                r.url.startsWith("$principal/engine/ajax/film_api.php") -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()
        val fournisseur = provider(gw, attentes)

        val premier = fournisseur.sourcesFor(film)
        assertTrue(premier.isEmpty())
        assertEquals(1, gw.vers(rechercheSecours()))
        assertEquals(0, gw.vers("$secours/engine/ajax/film_api.php"))

        val second = fournisseur.sourcesFor(film)
        assertEquals("https://cdn.example/fc.m3u8", second.single().url)
        assertEquals(1, gw.vers(rechercheSecours()))
        assertEquals(0, gw.vers("$secours/engine/ajax/film_api.php"))
    }

    @Test
    fun `secours en panne reseau rend une liste vide sans lecteurs`() = runTest {
        val statuts = Statuts(502, 502)
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> reponse(statuts.suivant(), r.url)
                else -> null // le secours ne répond pas du tout
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertTrue(sources.isEmpty())
        assertEquals(1, gw.vers(rechercheSecours()))
        assertEquals(0, gw.vers("$secours/engine/ajax/film_api.php"))
    }

    @Test
    fun `secours en 403 rend une liste vide et n'est jamais retenu`() = runTest {
        val statuts = Statuts(502, 502, 200)
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> reponse(statuts.suivant(), r.url, recherche)
                r.url == rechercheSecours() -> reponse(403, r.url)
                r.url.startsWith("$principal/engine/ajax/film_api.php") -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()
        val fournisseur = provider(gw, attentes)

        assertTrue(fournisseur.sourcesFor(film).isEmpty())
        assertEquals(1, gw.vers(rechercheSecours()))
        // Pas de promotion : le prochain appel repart du principal, qui répond.
        assertEquals("https://cdn.example/fc.m3u8", fournisseur.sourcesFor(film).single().url)
        assertEquals(1, gw.vers(rechercheSecours()))
        assertEquals(0, gw.vers("$secours/engine/ajax/film_api.php"))
    }

    @Test
    fun `film_api en 503 puis 200 donne les lecteurs apres une seule reprise`() = runTest {
        val statuts = Statuts(503, 200)
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "film_api.php" in r.url -> reponse(statuts.suivant(), r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertEquals("https://cdn.example/fc.m3u8", sources.single().url)
        assertEquals(2, gw.vers("$principal/engine/ajax/film_api.php"))
        assertEquals(listOf(1_500L), attentes)
    }

    @Test
    fun `episodes_p en 503 puis 200 donne les lecteurs apres une seule reprise`() = runTest {
        val statuts = Statuts(503, 200)
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "episodes_p.php" in r.url -> reponse(statuts.suivant(), r.url, episodes)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(episode)

        assertEquals("https://cdn.example/ep.m3u8", sources.single().url)
        assertEquals(2, gw.vers("$principal/engine/ajax/episodes_p.php"))
        assertEquals(listOf(1_500L), attentes)
    }

    @Test
    fun `deux 503 sur le principal ne basculent jamais sur le secours`() = runTest {
        val gw = Passerelle(annuaire) { r -> reponse(503, r.url) }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertTrue(sources.isEmpty())
        assertEquals(2, gw.vers(recherchePrincipale()))
        assertEquals(0, gw.vers(rechercheSecours()))
    }

    @Test
    fun `un echec reseau puis un succes sur le principal ne fait qu'une reprise`() = runTest {
        var appels = 0
        val gw = Passerelle(annuaire) { r ->
            when {
                r.url == recherchePrincipale() -> if (++appels == 1) null else reponse(200, r.url, recherche)
                r.url.startsWith("$principal/engine/ajax/film_api.php") -> reponse(200, r.url, lecteurs)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        val sources = provider(gw, attentes).sourcesFor(film)

        assertEquals(1, sources.size)
        assertEquals(2, gw.vers(recherchePrincipale()))
        assertEquals(0, gw.vers(rechercheSecours()))
        assertEquals(listOf(1_500L), attentes)
    }

    private fun attenteApresRetryAfter(valeur: String?): Long {
        var appels = 0
        val gw = Passerelle(annuaire) { r ->
            appels++
            if (appels == 1) {
                reponse(429, r.url, entetes = valeur?.let { mapOf("Retry-After" to it) } ?: emptyMap())
            } else {
                reponse(200, r.url, recherche)
            }
        }
        val attentes = mutableListOf<Long>()
        kotlinx.coroutines.runBlocking { provider(gw, attentes).sourcesFor(film) }
        return attentes.single()
    }

    @Test
    fun `Retry-After absent ou non numerique retombe sur 1,5 s`() {
        assertEquals(1_500L, attenteApresRetryAfter(null))
        assertEquals(1_500L, attenteApresRetryAfter("demain"))
    }

    @Test
    fun `Retry-After a zero ou negatif est releve a une seconde`() {
        assertEquals(1_000L, attenteApresRetryAfter("0"))
        assertEquals(1_000L, attenteApresRetryAfter("-3"))
    }

    @Test
    fun `film_api en 503 deux fois ne fait qu'une reprise`() = runTest {
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "film_api.php" in r.url -> reponse(503, r.url)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        assertTrue(provider(gw, attentes).sourcesFor(film).isEmpty())
        assertEquals(2, gw.vers("$principal/engine/ajax/film_api.php"))
        assertEquals(1, attentes.size)
    }

    @Test
    fun `episodes_p en 503 deux fois ne fait qu'une reprise`() = runTest {
        val gw = Passerelle(annuaire) { r ->
            when {
                "search.php" in r.url -> reponse(200, r.url, recherche)
                "episodes_p.php" in r.url -> reponse(503, r.url)
                else -> null
            }
        }
        val attentes = mutableListOf<Long>()

        assertTrue(provider(gw, attentes).sourcesFor(episode).isEmpty())
        assertEquals(2, gw.vers("$principal/engine/ajax/episodes_p.php"))
        assertEquals(1, attentes.size)
    }
}
