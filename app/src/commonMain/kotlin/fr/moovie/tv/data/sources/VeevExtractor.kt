package fr.moovie.tv.data.sources

import fr.moovie.tv.core.sources.model.EmbedLink
import fr.moovie.tv.core.sources.model.PlayableStream
import fr.moovie.tv.core.sources.model.StreamFormat
import fr.moovie.tv.core.sources.port.HttpGateway
import fr.moovie.tv.core.sources.port.HttpRequest
import fr.moovie.tv.core.sources.port.SourceExtractor
import fr.moovie.tv.shared.dispatcherEs
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.withContext

/**
 * Extracteur veev (veev.to, poophq, doods.to) - port de extractVeev (Movix).
 *
 * La page ne porte pas l'URL : elle porte un défi (`ch`, compressé en LZW) qu'il
 * faut décompresser et renvoyer à `/dl?op=player_api&cmd=gi`. La réponse
 * (`file.dv[0].s`) est elle-même encodée : LZW, puis des passes d'hexadécimal
 * (avec inversion préalable pour les chiffres `1`) dont **l'ordre vient du
 * même défi** (`buildArray`). Le résultat commence par `http`, sinon on rend null.
 *
 * `doods.to` appartient à la nébuleuse DoodStream mais parle ce protocole :
 * DoodStreamExtractor l'exclut et celui-ci doit passer **avant** lui.
 */
class VeevExtractor(private val http: HttpGateway) : SourceExtractor {

    override val hoster = "veev"

    override fun canHandle(url: String): Boolean = HOST.containsMatchIn(url)

    override suspend fun extract(link: EmbedLink): PlayableStream? = withContext(dispatcherEs) {
        runCatching {
            val origin = originOf(link.url, "")
            var mediaId = link.url.substringBefore('?').substringBefore('#')
                .trimEnd('/').substringAfterLast('/')
            if (origin.isBlank() || !CODE.matches(mediaId)) return@runCatching null

            val embedUrl = "$origin/e/$mediaId"
            val headers = mapOf(
                "Accept" to "text/html,*/*",
                "Accept-Language" to ACCEPT_LANGUAGE,
                "Referer" to embedUrl,
                "User-Agent" to Ua.BROWSER,
            )
            val page = http.fetch(HttpRequest(embedUrl, headers = headers))
                ?.takeIf { it.isSuccessful } ?: return@runCatching null
            val html = page.body ?: return@runCatching null

            // Une redirection change le code de fichier : repartir de celui servi.
            page.url.substringBefore('?').trimEnd('/').substringAfterLast('/')
                .takeIf { CODE.matches(it) }?.let { mediaId = it }

            for (challenge in challenges(html)) {
                val query = listOf(
                    "op" to "player_api", "cmd" to "gi", "file_code" to mediaId,
                    "ch" to challenge, "ie" to "1",
                ).joinToString("&") { (k, v) -> "$k=${v.encodeURLParameter()}" }
                val body = http.fetch(HttpRequest("$origin/dl?$query", headers = headers))
                    ?.takeIf { it.isSuccessful }?.body ?: continue

                if (STATUS_OK !in body) continue
                val encoded = DV_S.find(body)?.groupValues?.get(1)
                    ?.let(::unescapeJson) ?: continue
                val ops = buildArray(challenge).firstOrNull() ?: continue
                val url = decodeUrl(lzwDecode(encoded), ops) ?: continue

                return@runCatching PlayableStream(
                    url = url,
                    format = if (url.substringBefore('?').endsWith(".m3u8")) StreamFormat.HLS else StreamFormat.MP4,
                    headers = playbackHeaders(),
                    language = link.language,
                )
            }
            null
        }.getOrNull()
    }

    companion object {
        /**
         * Le CDN lie le jeton du lien signé à l'`Accept-Language` de la requête qui
         * l'a obtenu, et répond 403 à toute requête dont la valeur diverge. Même
         * valeur que Movix (`CLUSTER_ACCEPT_LANGUAGE`) et que les extracteurs fsvid/vidzy,
         * épinglée ici sur les requêtes d'extraction **et** sur celles de lecture :
         * sans elle, le flux rendu était refusé alors que l'URL était bonne.
         */
        private const val ACCEPT_LANGUAGE = "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7"

        /** Origine de la lecture, fixe comme chez Movix : les hôtes doods/poophq partagent le CDN de veev. */
        private const val PLAYBACK_ORIGIN = "https://veev.to"

        /** En-têtes du flux rendu : Referer et Origin de veev, langue épinglée, UA du navigateur. */
        internal fun playbackHeaders(): Map<String, String> = mapOf(
            "Referer" to "$PLAYBACK_ORIGIN/",
            "Origin" to PLAYBACK_ORIGIN,
            "Accept-Language" to ACCEPT_LANGUAGE,
            "User-Agent" to Ua.BROWSER,
        )

        private val HOST =Regex("""^https?://(?:[^/]*\.)?(?:veev|poophq|doods)\.(?:to|com|pro)\b""", RegexOption.IGNORE_CASE)
        private val CODE = Regex("""[0-9a-zA-Z]+""")
        private val CHALLENGE = Regex("""[.\s'](?:fc|_vvto\[[^\]]*)(?:['\]]*)?\s*[:=]\s*['"]([^'"]+)['"]""")
        private val STATUS_OK = "\"file_status\":\"OK\""
        private val DV_S = Regex(""""dv"\s*:\s*\[\s*\{[\s\S]*?"s"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        private const val UTF8_PADDING = "dXRmOA=="
        private const val MAX_PAYLOAD = 200_000

        /** Décode les échappements `\uXXXX` et `\/` d'une chaîne JSON. */
        internal fun unescapeJson(s: String): String {
            if ('\\' !in s) return s
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (val n = s[i + 1]) {
                        'u' -> if (i + 6 <= s.length) {
                            sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue
                        }
                        'n' -> { sb.append('\n'); i += 2; continue }
                        else -> { sb.append(n); i += 2; continue }
                    }
                }
                sb.append(c); i++
            }
            return sb.toString()
        }

        /** Décompression LZW telle que l'implémente le lecteur Veev. */
        internal fun lzwDecode(text: String): String {
            if (text.isEmpty()) return ""
            val result = StringBuilder().append(text[0])
            val lut = HashMap<Int, String>()
            var next = 256
            var current = text[0].toString()
            for (i in 1 until text.length) {
                val ch = text[i]
                val code = ch.code
                val entry = if (code < 256) ch.toString() else lut[code] ?: (current + current[0])
                result.append(entry)
                lut[next++] = current + entry[0]
                current = entry
            }
            return result.toString()
        }

        /** `parseInt` à la JS : un non-chiffre vaut 0. */
        private fun jsInt(c: Char): Int = if (c in '0'..'9') c - '0' else 0

        /** Suites d'opérations à rejouer, décodées depuis le défi. */
        internal fun buildArray(challenge: String): List<List<Int>> {
            val groups = mutableListOf<List<Int>>()
            val chars = challenge.toMutableList()
            if (chars.isEmpty()) return groups
            var count = jsInt(chars.removeAt(0))
            while (count != 0) {
                val current = ArrayDeque<Int>()
                repeat(count) {
                    if (chars.isEmpty()) return groups
                    current.addFirst(jsInt(chars.removeAt(0)))
                }
                groups += current.toList()
                if (chars.isEmpty()) break
                count = jsInt(chars.removeAt(0))
            }
            return groups
        }

        /** Rejoue les passes hexadécimales (et l'inversion) sur l'URL encodée. */
        internal fun decodeUrl(encoded: String, operations: List<Int>): String? {
            var decoded = encoded
            if (decoded.isEmpty() || decoded.length > MAX_PAYLOAD) return null
            for (op in operations) {
                if (op == 1) decoded = decoded.reversed()
                if (decoded.length % 2 != 0) return null
                val bytes = ByteArray(decoded.length / 2)
                for (i in bytes.indices) {
                    bytes[i] = (decoded.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null).toByte()
                }
                decoded = try {
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } catch (_: Exception) {
                    return null
                }.replace(UTF8_PADDING, "")
            }
            return decoded.takeIf { it.startsWith("http") }
        }

        /** Défis candidats d'une page, du plus récent au plus ancien. */
        internal fun challenges(html: String): List<String> =
            CHALLENGE.findAll(html).map { it.groupValues[1] }.toList().asReversed()
                .filter { it.length <= MAX_PAYLOAD }
                .mapNotNull { raw -> lzwDecode(raw).takeIf { it.isNotEmpty() && it != raw } }
    }
}
