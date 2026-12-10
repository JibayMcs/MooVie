package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.HttpResponse
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Lot A (waaw / hqq / netu, younetu, uptostream, vidhide, upvid) - **sans réseau**, sur
 * des pages figées et assainies le 09/12/2026 (jetons, sitekey et hôtes remplacés).
 *
 * Ce qui est verrouillé : le lot ne revendique **aucun** hébergeur. Un verdict non
 * prouvé (younetu, uptostream, vidhide, upvid, « non tranché au 09/12/2026 ») ne doit
 * jamais bloquer un lien ; waaw / hqq / netu restent sans extracteur par choix.
 */
class HostersLotATest {

    /** Aucune requête autorisée : tout appel au réseau est une régression. */
    private object Interdit : HttpGateway {
        override suspend fun fetch(request: HttpRequest): HttpResponse? =
            error("Lot A ne doit faire aucune requête, demandée : ${request.url}")
    }

    private fun fixture(chemin: String): String = File("src/jvmCommonTest/resources/$chemin").readText()

    private val gate = fixture("waaw/gate_hcaptcha.html")
    private val loader = fixture("younetu/loader_atob.html")

    @Test
    fun `les fixtures tiennent ce qu'on dit d'elles`() {
        // waaw : défi hCaptcha avant le lecteur, et l'unique .m3u8 est dans un commentaire.
        assertTrue("hcaptcha_submit" in gate && "player_init" in gate)
        val m3u8 = gate.indexOf(".m3u8")
        assertTrue(m3u8 > 0, "le leurre .m3u8 doit être présent dans la fixture")
        assertTrue(gate.lastIndexOf("/*", m3u8) > gate.lastIndexOf("*/", m3u8), "le .m3u8 doit être commenté")
        assertEquals(1, Regex("""\.m3u8""").findAll(gate).count(), "un seul .m3u8, et c'est le leurre")

        // younetu : la chaîne de scripts distants est masquée en base64.
        assertTrue("atob(x[v])" in loader)
        assertFalse(Regex("""sources\s*:""").containsMatchIn(loader), "aucune config de source en clair")
    }

    @Test
    fun `le lot A ne revendique aucun hebergeur, et ne fait aucune requete`() {
        assertTrue(hostersLotA(Interdit).isEmpty())
    }

    @Test
    fun `waaw, hqq, netu, younetu, uptostream et upvid ne sont revendiques par aucun extracteur`() {
        val urls = mapOf(
            "waaw" to "https://waaw.to/e/abc123",
            "hqq" to "https://hqq.tv/e/abc123",
            "netu" to "https://netu.tv/e/abc123",
            "younetu" to "https://younetu.com/e/abc123",
            "uptostream" to "https://uptostream.com/iframe/abc123",
            "upvid" to "https://upvid.co/e/abc123",
        )
        for ((nom, url) in urls) {
            val revendique = ExtractorRegistry.extractorFor(url)?.hoster
            assertNull(revendique, "$nom ne doit être revendiqué par aucun extracteur (trouvé : $revendique)")
            assertFalse(ExtractorRegistry.canResolve(url), "$nom ne doit pas être proposé à l'utilisateur")
        }
    }
}
