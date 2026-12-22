package fr.moovie.tv.data.sources

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Dé-obfuscation des players fsvid / vidzy. Trois couches, essayées dans l'ordre :
 *
 * 1. Packer JavaScript `eval(function(p,a,c,k,e,d)…)`, dé-empaqueté par [unpack].
 * 2. Base64 + XOR à **clé fixe** (tableau d'octets répété), format de 07/2026.
 * 3. Base64 + XOR à **clé glissante**, format de 08/2026, voir [extractRolling].
 *
 * ⚠️ **La page contient une URL leurre.** Le décodeur du site se termine par
 * `return /^https?:/.test(r) ? r : "https://s1.fsvid.lol/troll/master.m3u8"`, et
 * cette chaîne est présente en clair dans le script. Le motif hérité fourre-tout
 * (`"…m3u8"` n'importe où) la ramassait donc dès que le vrai décodage échouait :
 * on ne renvoyait pas « pas de source », on renvoyait **une source valide qui
 * n'est pas le film**. Elle répond 200 en `application/vnd.apple.mpegurl` et
 * dure une vingtaine de secondes : seul le contrôle de durée de `isStreamPlayable`
 * l'attrapait. D'où [isDecoy], appliqué à toutes les couches par [normalize].
 *
 * Une page ment aussi par ce qu'elle laisse traîner : lecteur désactivé dans un
 * commentaire, gabarit d'URL jamais servi. Le HTML brut n'est donc lu que
 * commentaires retirés, et seulement par les motifs **structurés** (`src:`,
 * `file:`, `sources:`, `SRC=`). Le motif fourre-tout (« n'importe quelle chaîne en
 * `.m3u8` ») est réservé au script dé-empaqueté, seul endroit où une URL en
 * clair est forcément celle que le lecteur va charger.
 *
 * Toutes les Regex de ce fichier doivent rester lisibles par chaque moteur
 * (JVM, ICU d'Android, Kotlin/Native) : pas de drapeau en ligne, pas de
 * `DOT_MATCHES_ALL`, pas de lookbehind, `]` et `}` littéraux échappés.
 */
@OptIn(ExperimentalEncodingApi::class)
object PackedJs {

    // `[\s\S]` plutôt que `.` sous RegexOption.DOT_MATCHES_ALL, qui n'existe
    // que sur la JVM : la classe de caractères dit la même chose à tous les
    // moteurs. Le script empaqueté tient sur plusieurs lignes, ces `.` doivent
    // donc bien franchir les retours à la ligne.
    private val PACKED = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{[\s\S]*?\}\('([\s\S]+?)',(\d+),(\d+),'([\s\S]+?)'\.""",
    )

    // Nouveau format : (function(s){var k=[12,34,...], b=atob(s), ... XOR ...})("payload")
    // NB : les littéraux `]` et `}` sont échappés : le moteur regex ICU d'Android
    // (contrairement au JVM desktop) rejette un `]`/`}` isolé (PatternSyntaxException).
    private val XOR = Regex(
        """var\s+[A-Za-z_$][\w$]*\s*=\s*\[([0-9,\s]+)\]\s*,""" +
            """\s*[A-Za-z_$][\w$]*\s*=\s*atob\(\s*[A-Za-z_$][\w$]*\s*\)""" +
            """[\s\S]{0,2000}?\}\)\s*\(\s*["']([A-Za-z0-9+/_=-]+)["']\s*\)""",
    )

    /**
     * Littéraux Base64 candidats. Le seuil écarte le bruit du script (jetons de
     * licence, identifiants) : une URL HLS signée fait dans les 150 caractères
     * une fois encodée, jamais moins de 32.
     */
    private val B64_LITERAL = Regex("""["']([A-Za-z0-9+/=_-]{32,})["']""")
    private val BLOC_COMMENTAIRE = Regex("""/\*(?:(?!</?script)[\s\S])*?\*/""", RegexOption.IGNORE_CASE)

    /**
     * Commentaire HTML. Il peut contenir des balises script (un lecteur entier
     * mis en commentaire), donc il n'est pas borné comme les blocs JavaScript.
     */
    private val COMMENTAIRE_HTML = Regex("""<!--[\s\S]*?-->""")

    /**
     * Vieil habillage `<script><!-- … //--></script>` : le navigateur exécute ce
     * code. Le `<!--` d'ouverture est retiré avant [COMMENTAIRE_HTML], sans quoi
     * le script réel serait effacé avec lui.
     */
    private val HABILLAGE_SCRIPT = Regex("""(<script[^>]*>)\s*<!--""", RegexOption.IGNORE_CASE)

    /**
     * Commentaire de ligne JavaScript : `//` en début de ligne ou après un blanc,
     * `;`, `{` ou `}`. Le caractère qui précède est capturé et rendu (pas de
     * lookbehind). Un `https://` (précédé de `:`) ou un `"//cdn…"` (précédé
     * d'un guillemet) ne correspond donc jamais.
     */
    private val COMMENTAIRE_LIGNE = Regex("""(^|[\s;{\}])//[^\r\n]*""", RegexOption.MULTILINE)

    private const val CHIFFRES = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val MIN_PAYLOAD = 24

    /** Masques plausibles, du plus courant au plus rare (255 observé sur fsvid/vidzy). */
    private val MASKS = listOf(255, 127, 63, 31)

    /** Le décodeur du site garantit lui-même un schéma HTTP (`/^https?:/`). */
    private val KNOWN_PREFIXES = listOf("https://", "http://")

    /** Motifs structurés : une URL attachée à une clé de lecteur. Sûrs sur le HTML brut. */
    private val M3U8_STRUCTURED = listOf(
        Regex("""src:\s*["']([^"']+\.m3u8[^"']*)["']"""),
        Regex("""file:\s*["']([^"']+\.m3u8[^"']*)["']"""),
        Regex("""sources:\s*\[\s*\{[^\}]*?["']([^"']+\.m3u8[^"']*)["']"""),
        // Format relevé le 20/12/2026 sur vidzy : plus d'obfuscation du tout, la
        // page n'est même pas empaquetée. Le script déclare l'URL dans une variable,
        // `var C="…",SRC="https:\/\/…\/master.m3u8",ST="…\/stat";`, puis la passe
        // par référence au lecteur : `p.src({src:SRC,type:"application/x-mpegURL"})`.
        // `src:SRC` n'est pas une chaîne et l'affectation n'a pas de deux-points :
        // aucun des motifs ci-dessus ne la voyait. On lit donc l'affectation de la
        // variable `SRC` elle-même, introduite par `var`/`let`/`const` ou par la
        // virgule d'une liste de déclarations, ce qui écarte un attribut HTML
        // `src="…"` ou un `videoSrc=`. Le dé-échappement de `\/` et le rejet du
        // leurre restent ceux de [normalize].
        // Sensible à la casse : le format relevé n'écrit que `SRC`.
        Regex("""(?:\b(?:var|let|const)\s+|,\s*)SRC\s*=\s*["']([^"']+\.m3u8[^"']*)["']"""),
    )

    /**
     * Motif fourre-tout : n'importe quelle chaîne en `.m3u8`. Réservé au script
     * dé-empaqueté (voir l'en-tête) : sur le HTML brut il ramasse leurres et gabarits.
     */
    private val M3U8_ANY = Regex("""["']([^"']*\.m3u8[^"']*)["']""")

    // fsvid/vidzy encodent en base64 standard (+/) ; on garde l'URL-safe (-_) en
    // secours. On n'utilise PAS Base64.withPadding()/PaddingOption (API Kotlin 2.0
    // absente du runtime Android bundlé → ExceptionInInitializerError) : on pade
    // le payload manuellement à un multiple de 4 avant decode().
    private val stdB64 = Base64.Default
    private val urlB64 = Base64.UrlSafe

    /**
     * Dé-obfusque le HTML d'un embed et en extrait l'URL m3u8, ou null.
     * @param embedUrl URL de la page d'embed, pour résoudre une URL relative.
     */
    fun findM3u8(html: String, embedUrl: String): String? =
        // Le script dé-packé **puis** le HTML brut, et non l'un *ou* l'autre.
        //
        // Une page peut très bien porter les deux, et `unpack(html) ?: html` se
        // condamnait alors au mauvais : dès qu'un `eval(function(p,a,c,k,e,d)`
        // traînait quelque part, le HTML n'était plus jamais regardé. Mesuré sur
        // vidmoly le 11/09/2026 : la page empaquette une régie publicitaire
        // (1 006 caractères une fois dé-packée, aucune URL de média) et laisse
        // son `sources: [{ file: '…/master.m3u8?…' }]` **en clair** juste à côté.
        // Résultat : null sur une page dont l'URL se lit à l'œil nu.
        //
        // L'ordre compte et ne change rien aux cas qui marchaient : tant que le
        // script dé-packé répond, il répond le premier, exactement comme avant.
        // Le HTML brut n'est qu'un second essai, soumis aux mêmes garde-fous :
        // `normalize` et [isDecoy] s'appliquent aux deux passes. Il est en plus
        // privé de ses commentaires et du motif fourre-tout (voir l'en-tête).
        sequenceOf(
            unpack(html)?.let { Passe(it, depaquete = true) },
            Passe(sansCommentaires(html), depaquete = false),
        )
            .filterNotNull()
            .firstNotNullOfOrNull { passe ->
                val script = passe.texte.replace("""\'""", "'").replace("""\"""", "\"")
                extractXor(script, embedUrl)
                    ?: extractRolling(script, embedUrl)
                    ?: extractLegacy(script, embedUrl, fourreTout = passe.depaquete)
            }

    private class Passe(val texte: String, val depaquete: Boolean)

    /**
     * Retire les blocs de commentaire (entre barre-étoile et étoile-barre) avant
     * la recherche sur le HTML brut.
     *
     * Une page peut laisser un lecteur **désactivé** dans un commentaire : younetu
     * garde son `olplayer.src({ src: 'https://…m3u8' })` dans un bloc commenté, avec
     * un jeton daté de 2020 et un hôte qui ne résout plus. Les motifs `src:` la
     * ramassaient comme la source du film, et l'extracteur rendait une URL morte
     * (« résolu mais refusé »). Ce qui est commenté n'est pas joué : on le retire.
     *
     * Un bloc ne franchit jamais une balise `<script>` ou `</script>` : une barre-étoile
     * perdue dans du CSS ou une chaîne ne peut pas effacer le script réel qui suit,
     * même si une étoile-barre traîne plus loin.
     *
     * Seuls les blocs sont retirés ici. [sansCommentaires] y ajoute les
     * commentaires HTML et de ligne, avec un motif qui épargne `https://`.
     */
    internal fun sansCommentairesBloc(html: String): String = BLOC_COMMENTAIRE.replace(html, " ")

    /**
     * Tous les commentaires que le navigateur n'exécute pas : blocs JavaScript,
     * commentaires HTML (`<!-- -->`, où waaw garde un gabarit de lecteur de 2018)
     * et commentaires de ligne JavaScript. Ce qui est commenté n'est pas joué.
     */
    internal fun sansCommentaires(html: String): String {
        // « $1 » et non une lambda : la forme à lambda recrée un `Matcher` par
        // occurrence, donc une copie native de la page à chaque fois (voir [unpack]).
        val sansHabillage = HABILLAGE_SCRIPT.replace(sansCommentairesBloc(html), "$1")
        val sansHtml = COMMENTAIRE_HTML.replace(sansHabillage, " ")
        return COMMENTAIRE_LIGNE.replace(sansHtml, "$1")
    }

    /** Décode le format Base64/XOR. */
    private fun extractXor(script: String, embedUrl: String): String? {
        for (m in XOR.findAll(script)) {
            val key = m.groupValues[1].split(",").mapNotNull { it.trim().toIntOrNull() }
            if (key.isEmpty() || key.size > 64 || key.any { it < 0 || it > 255 }) continue

            val bytes = decodeB64(m.groupValues[2]) ?: continue

            val decoded = ByteArray(bytes.size) { i ->
                (bytes[i].toInt() xor key[i % key.size]).toByte()
            }.decodeToString()

            normalize(decoded, embedUrl)?.let { return it }
        }
        return null
    }

    /**
     * Décode le format à **clé glissante** (fsvid / vidzy, 08/2026).
     *
     * Le player embarque son propre déchiffreur :
     *
     * ```js
     * (function(s){
     *   var h=(location&&location.hostname)||"",H=0;
     *   for(var j=0;j<h.length;j++){H=(H+h.charCodeAt(j))&255}
     *   var b=atob(s),a=b.split("").reverse().join(""),r="";
     *   for(var i=0;i<a.length;i++){var kk=(0x3d+i*89+H)&255;r+=String.fromCharCode(a.charCodeAt(i)^kk)}
     *   return/^https?:/.test(r)?r:"…/troll/master.m3u8"
     * })("shSgBDj1QiOHCC6…")
     * ```
     *
     * La clé n'est plus constante : elle avance d'un pas à chaque octet, et sa
     * graine dépend du **nom d'hôte de la page**.
     *
     * **On ne lit ni la graine, ni le pas, ni le masque dans la page : on les
     * retrouve.** Le clair commence forcément par `https://` (le décodeur du site
     * teste `/^https?:/` avant de rendre la main), ce qui donne autant d'équations
     * que d'octets connus. Deux suffisent à résoudre une clé affine ; les six
     * suivants la vérifient.
     *
     * C'est plus court que rejouer l'expression JavaScript, et surtout plus
     * robuste sur les deux points où elle casse : le renommage des variables à
     * chaque rotation, et le nom d'hôte. Ce dernier est un vrai piège : la graine
     * est celle du domaine pour lequel la page a été *servie*, que rien ne garantit
     * égal à celui par lequel on est arrivé (alias, redirection : le catalogue
     * nous donne `vidzy.cc` pendant que la page se présente comme `vidzy.org`).
     * Ne pas en dépendre, c'est ne pas avoir à le deviner.
     *
     * Les quatre variantes du site (inversion de la chaîne avant le XOR, après,
     * les deux, aucune) se ramènent à deux essais : quel que soit le sens de
     * parcours, la clé reste affine en l'indice, seuls les octets changent d'ordre.
     */
    private fun extractRolling(script: String, embedUrl: String): String? {
        for (m in B64_LITERAL.findAll(script)) {
            val bytes = decodeB64(m.groupValues[1]) ?: continue
            if (bytes.size < MIN_PAYLOAD) continue
            for (ordered in listOf(bytes, bytes.reversedArray())) {
                for (mask in MASKS) {
                    for (known in KNOWN_PREFIXES) {
                        solveRolling(ordered, mask, known)
                            ?.let { plain -> normalize(plain, embedUrl)?.let { return it } }
                    }
                }
            }
        }
        return null
    }

    /**
     * Retrouve `(graine, pas)` à partir des deux premiers octets connus, puis
     * déchiffre. Rend null dès que l'hypothèse ne tient pas.
     */
    private fun solveRolling(cipher: ByteArray, mask: Int, known: String): String? {
        val seed = (cipher[0].toInt() and 0xFF) xor known[0].code
        val next = (cipher[1].toInt() and 0xFF) xor known[1].code
        // Une clé masquée ne peut pas dépasser son masque : au-delà, c'est le
        // masque supposé qui est faux, inutile de déchiffrer 100 octets pour
        // s'en apercevoir.
        if (seed > mask || next > mask) return null
        val step = (next - seed) and mask

        val plain = ByteArray(cipher.size) { i ->
            ((cipher[i].toInt() and 0xFF) xor ((seed + i * step) and mask)).toByte()
        }.decodeToString()
        // Les octets connus non consommés par la résolution valident le tout.
        return plain.takeIf { it.startsWith(known) }
    }

    /** Base64 standard, puis URL-safe en secours. Padding ajouté à la main (cf. plus haut). */
    private fun decodeB64(raw: String): ByteArray? {
        val payload = raw + "=".repeat((4 - raw.length % 4) % 4)
        return runCatching { stdB64.decode(payload) }.getOrNull()
            ?: runCatching { urlB64.decode(payload) }.getOrNull()
    }

    /**
     * Motifs hérités : URL m3u8 directe dans le script. Chaque motif essaie
     * **toutes** ses occurrences : un leurre placé avant la vraie URL ne doit pas
     * masquer celle-ci. [fourreTout] n'est vrai que pour le script dé-empaqueté.
     */
    private fun extractLegacy(script: String, embedUrl: String, fourreTout: Boolean): String? {
        val motifs = if (fourreTout) M3U8_STRUCTURED + M3U8_ANY else M3U8_STRUCTURED
        return motifs.firstNotNullOfOrNull { p ->
            p.findAll(script).firstNotNullOfOrNull { normalize(it.groupValues[1], embedUrl) }
        }
    }

    /**
     * L'URL leurre plantée dans la page (`…/troll/master.m3u8`).
     *
     * Le site l'annonce lui-même comme sa valeur de repli : la reconnaître au
     * segment `troll` suffit. Une URL
     * légitime qui contiendrait ce mot serait écartée à tort : on préfère perdre
     * ce cas improbable que servir un leurre, qui se lit à l'écran comme une
     * source qui marche jusqu'à ce qu'elle s'arrête au bout de vingt secondes.
     */
    internal fun isDecoy(url: String) = url.contains("troll", ignoreCase = true)

    /** Nettoie une URL candidate ; ne retourne que si elle contient bien `.m3u8`. */
    private fun normalize(candidate: String, embedUrl: String): String? {
        val c = candidate.replace("""\/""", "/").replace("&amp;", "&").trim().trimEnd('\\')
        if (!c.contains(".m3u8", ignoreCase = true) || isDecoy(c)) return null
        if (c.startsWith("http://") || c.startsWith("https://")) return c
        if (c.startsWith("/") || c.startsWith("./") || c.startsWith("../")) {
            return resoudreRelatif(embedUrl, c)
        }
        return null
    }

    /** Dé-packe un script `eval(function(p,a,c,k,e,d)…)` présent dans le HTML, ou null (réutilisé par uqload). */
    fun unpackHtml(html: String): String? = unpack(html)

    /**
     * Une seule passe sur les jetons du script, avec le dictionnaire en table :
     * compiler une Regex et réécrire tout le texte par mot du dictionnaire
     * coûtait des centaines de passes sur les gros lecteurs.
     *
     * Les jetons (l'ancien motif `\b\w+\b`) sont découpés à la main :
     * `Regex.replace` avec une lambda crée un `Matcher` par occurrence, et sur
     * Android chacun recopie tout le script en mémoire native. Mesuré le
     * 22/12/2026 sur l'émulateur mibox : 130 Mo de pic pour un script de 15 Kc
     * et 4 000 jetons.
     */
    private fun unpack(html: String): String? {
        val m = PACKED.find(html) ?: return null
        val payload = m.groupValues[1]
        val base = m.groupValues[2].toIntOrNull()?.takeIf { it in 2..CHIFFRES.length } ?: return null
        val count = m.groupValues[3].toIntOrNull() ?: return null
        val dict = m.groupValues[4].split("|")

        return buildString(payload.length * 2) {
            var i = 0
            while (i < payload.length) {
                val debut = i
                while (i < payload.length && estCaractereDeMot(payload[i])) i++
                if (i == debut) {
                    append(payload[i++])
                    continue
                }
                val jeton = payload.substring(debut, i)
                val index = fromBase(jeton, base)
                val word = index?.takeIf { it < count }?.let { dict.getOrNull(it) }
                append(if (word.isNullOrEmpty()) jeton else word)
            }
        }
    }

    /** Le `\w` du moteur d'Android : lettres et chiffres de toute écriture, et `_`. */
    private fun estCaractereDeMot(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    /**
     * Index d'un jeton écrit en base [base], ou null s'il n'en est pas un. Le
     * packer n'émet jamais de zéro de tête : « 01 » n'est pas le mot 1, et le
     * laisser tel quel est ce que faisait la recherche mot par mot.
     */
    private fun fromBase(token: String, base: Int): Int? {
        if (token.length > 1 && token[0] == '0') return null
        var n = 0
        for (c in token) {
            val d = CHIFFRES.indexOf(c)
            if (d < 0 || d >= base) return null
            n = n * base + d
            if (n < 0) return null
        }
        return n
    }
}
