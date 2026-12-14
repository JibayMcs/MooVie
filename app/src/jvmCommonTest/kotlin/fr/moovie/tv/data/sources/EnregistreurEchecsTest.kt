package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Passerelle factice : répond selon une table, et garde les requêtes reçues. */
private class PasserelleFactice(private val route: (HttpRequest) -> HttpResponse?) : HttpGateway {
    val recues = mutableListOf<HttpRequest>()

    override suspend fun fetch(request: HttpRequest): HttpResponse? {
        recues += request
        return route(request)
    }
}

private fun reponse(
    code: Int,
    corps: String? = null,
    entetes: Map<String, String> = emptyMap(),
) = HttpResponse(status = code, url = "https://exemple-a.test/", headers = entetes, body = corps)

private fun requete(url: String) = HttpRequest(url = url)

class EnregistreurEchecsTest {

    @Test
    fun `la reponse part telle quelle, et la requete n'est ni ajoutee ni modifiee`() = runBlocking {
        val attendue = reponse(429)
        val factice = PasserelleFactice { attendue }
        val enregistreur = EnregistreurHttp(factice)
        val demandee = HttpRequest(
            url = "https://exemple-a.test/recherche",
            headers = mapOf("Referer" to "https://exemple-a.test/"),
            form = mapOf("q" to "x"),
        )

        val rendue = enregistreur.fetch(demandee)

        assertSame(attendue, rendue, "la réponse rendue doit être l'objet de la passerelle réelle")
        assertEquals(listOf(demandee), factice.recues, "une seule requête, identique à celle reçue")
        assertSame(demandee, factice.recues.single(), "même instance de requête, aucune copie modifiée")
    }

    @Test
    fun `chaque reponse non reussie est comptee par hote et par statut`() = runBlocking {
        val reponses = mapOf(
            "https://a.test/1" to reponse(429),
            "https://a.test/2" to reponse(429),
            "https://a.test/3" to reponse(403),
            "https://a.test/4" to reponse(404),
            "https://a.test/5" to reponse(500),
            "https://a.test/6" to reponse(418),
            "https://b.test/1" to reponse(503, corps = "<title>Just a moment...</title>"),
            "https://b.test/2" to reponse(403, entetes = mapOf("cf-mitigated" to "challenge")),
            "https://b.test/3" to null,
        )
        val enregistreur = EnregistreurHttp(PasserelleFactice { reponses[it.url] })

        reponses.keys.forEach { enregistreur.fetch(requete(it)) }

        assertEquals(
            mapOf(
                "a.test" to mapOf("403" to 1, "404" to 1, "429" to 2, "5xx" to 1, "autre" to 1),
                "b.test" to mapOf("defi" to 2, "reseau" to 1),
            ),
            enregistreur.resume(),
        )
    }

    @Test
    fun `les succes et les redirections ne sont jamais comptes`() = runBlocking {
        val enregistreur = EnregistreurHttp(
            PasserelleFactice { reponse(if (it.url.endsWith("ok")) 200 else 302) },
        )

        enregistreur.fetch(requete("https://a.test/ok"))
        enregistreur.fetch(requete("https://a.test/redirige"))

        assertEquals(emptyMap(), enregistreur.resume())
    }

    @Test
    fun `un defi se voit avant le code - un 503 de defi n'est pas une panne`() {
        assertEquals("defi", classeEchec(reponse(503, entetes = mapOf("cf-mitigated" to "challenge"))))
        assertEquals("defi", classeEchec(reponse(403, corps = "cf-chl-bypass")))
        assertEquals("5xx", classeEchec(reponse(503)))
        assertNull(classeEchec(reponse(200)))
        assertNull(classeEchec(reponse(301)))
    }

    @Test
    fun `le json du resume est trie, et vide quand rien n'a echoue`() {
        assertEquals("{}", echecsVersJson(emptyMap()))
        assertEquals(
            """{"a.test":{"403":1,"429":2},"b.test":{"reseau":1}}""",
            echecsVersJson(
                mapOf(
                    "a.test" to mapOf("403" to 1, "429" to 2),
                    "b.test" to mapOf("reseau" to 1),
                ),
            ),
        )
    }

    @Test
    fun `la table de constructeurs couvre exactement le registre`() {
        val registre = ProviderRegistry.all.map { it.name }.sorted()
        val table = constructeursParNom().keys.sorted()

        assertEquals(registre, table, "un catalogue ajouté au registre doit aussi être listé dans CONSTRUCTEURS_CATALOGUES")
        assertTrue(registre.isNotEmpty())
    }

    @Test
    fun `la table de constructeurs rebâtit les catalogues du registre, dans le même ordre et du même type`() {
        val factice = object : HttpGateway {
            override suspend fun fetch(request: HttpRequest): HttpResponse? = null
        }
        val registre = ProviderRegistry.all.map { it::class }
        val table = CONSTRUCTEURS_CATALOGUES.map { it(factice)::class }

        assertEquals(registre, table, "CONSTRUCTEURS_CATALOGUES doit suivre ProviderRegistry.all, catalogue par catalogue")
    }
}
