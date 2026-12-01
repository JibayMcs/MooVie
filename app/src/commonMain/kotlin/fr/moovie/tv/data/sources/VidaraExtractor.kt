package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpMethod
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import kotlinx.coroutines.withContext

/**
 * Extracteur vidara.to (wiflix) - port de extractVidara (Movix).
 *
 * Aucune page à lire : `POST /api/stream` avec `{filecode, device}` rend le
 * master HLS dans `streaming_url`. Son jeton encode l'IP appelante, donc
 * l'extraction et la lecture doivent sortir par la même adresse - ce qui est
 * le cas ici, les deux tournent sur l'appareil.
 */
class VidaraExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "vidara"

    override fun canHandle(url: String): Boolean = HOST.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        runCatching {
            val origin = originOf(link.url, "")
            val filecode = link.url.substringBefore('?').substringBefore('#')
                .trimEnd('/').substringAfterLast('/')
            if (origin.isBlank() || !CODE.matches(filecode)) return@runCatching null

            val resp = http.fetch(
                HttpRequest(
                    url = "$origin/api/stream",
                    method = HttpMethod.POST,
                    headers = mapOf(
                        "Accept" to "application/json, */*",
                        "Referer" to "$origin/e/$filecode",
                        "User-Agent" to Ua.BROWSER,
                    ),
                    json = """{"filecode":"$filecode","device":"web"}""",
                ),
            )?.takeIf { it.isSuccessful } ?: return@runCatching null

            // Fichier supprimé : la clé est absente ou nulle, on ne devine rien.
            val url = STREAMING_URL.find(resp.body.orEmpty())?.groupValues?.get(1)
                ?.replace("\\/", "/")
                ?.takeIf { it.startsWith("http") } ?: return@runCatching null

            PlayableStream(
                url = url,
                format = StreamFormat.HLS,
                headers = mapOf("Referer" to "$origin/", "User-Agent" to Ua.BROWSER),
                language = link.language,
            )
        }.getOrNull()
    }

    companion object {
        private val HOST = Regex("""^https?://(?:[^/]*\.)?vidara\.""", RegexOption.IGNORE_CASE)
        private val CODE = Regex("""[0-9a-zA-Z]+""")
        private val STREAMING_URL = Regex(""""streaming_url"\s*:\s*"([^"]+)"""")
    }
}
