package fr.moovie.tv.data.sources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verrouille la dé-obfuscation fsvid / vidzy sur des pages réelles.
 *
 * Ces hébergeurs font tourner leur obfuscation : ce sont les seules sources dont
 * le format a déjà changé trois fois. Les échantillons ci-dessous sont capturés
 * tels quels sur les pages servies, sans réseau à l'exécution : un test qui
 * irait les chercher échouerait le jour où le lien expire, ce qui n'apprendrait
 * rien sur le décodeur.
 */
class PackedJsTest {

    /**
     * Charge utile relevée sur `https://vidzy.cc/embed-8xx0mtz9p5vy.html`
     * (Dune, VF).
     */
    private val payload =
        "shSgBDj1QiOHCC6aYc2QfM//Zte+De60G+wdOfZaIIlROIZvyZRxgLwAxeBBkulYsD5DoB1Q6jF/8xyc8gKj1zjR" +
            "yUOJxGWXPGukDGL/K33HCnSRc4Gje5+iVfH0SKAIQ6RfeeEceoYqONI7m608k6oW1LYe5UwM+0E3jRVh3HRh" +
            "yn6O5CGF5RTVuVr5Uh64Am20Dw=="

    /** Paquet de régie publicitaire : se dé-empaquette, ne contient aucun média. */
    private val pub = """eval(function(p,a,c,k,e,d){while(c--)if(k[c])""" +
        """p=p.replace(new RegExp('\b'+c.toString(a)+'\b','g'),k[c]);return p}""" +
        """('0.1("2")',3,3,'console|log|pub'.split('|'),0,{}))"""

    /** Emballe [payload] dans un script empaqueté, base [base], dictionnaire [dict]. */
    private fun packed(payload: String, base: Int, dict: List<String>) =
        """<script>eval(function(p,a,c,k,e,d){while(c--)if(k[c])""" +
            """p=p.replace(new RegExp('\b'+c.toString(a)+'\b','g'),k[c]);return p}""" +
            """('$payload',$base,${dict.size},'${dict.joinToString("|")}'.split('|'),0,{}))</script>"""

    private fun rollingPage(payload: String) = """
        <script>var _fsvHls="https://s1.fsvid.lol/troll/master.m3u8";
        player=videojs('vjsplayer',{sources:[{src:(function(s){
        var h=(location&&location.hostname)||"",H=0;for(var j=0;j<h.length;j++){H=(H+h.charCodeAt(j))&255}
        var b=atob(s),a=b.split("").reverse().join(""),r="";
        for(var i=0;i<a.length;i++){var kk=(0x3d+i*89+H)&255;r+=String.fromCharCode(a.charCodeAt(i)^kk)}
        return/^https?:/.test(r)?r:"https://s1.fsvid.lol/troll/master.m3u8"})("$payload"),
        type:"application/x-mpegURL"}]});</script>
    """.trimIndent()

    /** Le cas nominal : clé glissante, octets inversés, graine dépendant du nom d'hôte. */
    @Test
    fun `decode la cle glissante de vidzy`() {
        val url = PackedJs.findM3u8(rollingPage(payload), "https://vidzy.cc/embed-8xx0mtz9p5vy.html")
        assertEquals(
            "https://u14.vidzy.cc/hls2/01/00014/8xx0mtz9p5vy_n/master.m3u8" +
                "?t=6tSuvOBtclJFDIAWtY8zLWOTcDBuRVEsgcGbsmOwo-A&s=1786132470&e=172800&f=74075&i=0.0&sp=0",
            url,
        )
    }

    /**
     * Le nom d'hôte sert de graine côté site, mais nous ne le lisons pas : la clé
     * est retrouvée depuis le clair connu. Décoder la même page servie sous un
     * autre alias doit donner le même résultat, c'est tout l'intérêt.
     */
    @Test
    fun `ne depend pas du nom d hote de la page`() {
        val url = PackedJs.findM3u8(rollingPage(payload), "https://vidzy.org/embed-8xx0mtz9p5vy.html")
        assertTrue(url!!.startsWith("https://u14.vidzy.cc/hls2/"), url)
    }

    /**
     * Le piège qui a coûté le plus cher : sans ce rejet, l'échec du décodage ne
     * rend pas « pas de source » mais l'URL leurre de la page, qui répond 200 et
     * lit vingt secondes de vidéo à la place du film.
     */
    @Test
    fun `ne renvoie jamais l URL leurre`() {
        val html = """<script>var _fsvHls="https://s1.fsvid.lol/troll/master.m3u8";</script>"""
        assertNull(PackedJs.findM3u8(html, "https://vidzy.cc/embed-x.html"))
    }

    /** Une charge utile tronquée ne doit rien produire plutôt que du bruit. */
    @Test
    fun `rejette une charge utile illisible`() {
        assertNull(PackedJs.findM3u8(rollingPage(payload.take(40)), "https://vidzy.cc/embed-x.html"))
    }

    /** Le format hérité (URL en clair dans le script) reste pris en charge. */
    @Test
    fun `decode encore une URL en clair`() {
        val html = """<script>jwplayer("v").setup({sources:[{file:"https://cdn.example.com/a/master.m3u8"}]});</script>"""
        assertEquals(
            "https://cdn.example.com/a/master.m3u8",
            PackedJs.findM3u8(html, "https://vidzy.cc/embed-x.html"),
        )
    }

    /** Le XOR à clé fixe (format 07/2026) ne doit pas régresser. */
    @Test
    fun `decode encore le XOR a cle fixe`() {
        val target = "https://cdn.example.com/hls/master.m3u8"
        val key = listOf(37, 91, 12, 200)
        val cipher = target.encodeToByteArray()
            .mapIndexed { i, b -> (b.toInt() xor key[i % key.size]).toByte() }
            .toByteArray()
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        val b64 = kotlin.io.encoding.Base64.Default.encode(cipher)
        val html = """
            <script>(function(s){var k=[${key.joinToString(",")}],b=atob(s),r="";
            for(var i=0;i<b.length;i++){r+=String.fromCharCode(b.charCodeAt(i)^k[i%k.length])}
            return r})("$b64")</script>
        """.trimIndent()
        assertEquals(target, PackedJs.findM3u8(html, "https://vidzy.cc/embed-x.html"))
    }

    /**
     * Un script empaqueté **qui n'est pas le lecteur** ne doit pas masquer le
     * HTML autour de lui.
     *
     * C'est la forme exacte de vidmoly, relevée le 11/09/2026 : la page
     * empaquette sa régie publicitaire (un `eval(function(p,a,c,k,e,d)` qui
     * dé-packe en un millier de caractères sans la moindre URL de média) et
     * laisse son `sources: [{ file: '…' }]` en clair juste à côté. Le décodeur
     * ne regardait que le premier paquet trouvé et rendait null sur une page
     * dont l'URL se lisait à l'œil nu, ce qui a fait passer tout l'hébergeur
     * pour « extracteur manquant ».
     */
    @Test
    fun `un paquet sans media ne masque pas l URL en clair de la page`() {
        val html = """
            <script>$pub</script>
            <script>sources: [{ file: 'https://box.vmcld.space/hls2/02/master.m3u8?t=abc&s=1' }]</script>
        """.trimIndent()

        assertEquals(
            "https://box.vmcld.space/hls2/02/master.m3u8?t=abc&s=1",
            PackedJs.findM3u8(html, "https://vidmoly.biz/embed-x.html"),
        )
    }

    /**
     * La seconde passe hérite des mêmes garde-fous : élargir la recherche au
     * HTML brut ne doit pas rouvrir la porte au leurre que [isDecoy] ferme.
     */
    @Test
    fun `la passe sur le HTML brut rejette toujours le leurre`() {
        val html = """
            <script>$pub</script>
            <script>var _fsvHls="https://s1.fsvid.lol/troll/master.m3u8";</script>
        """.trimIndent()

        assertNull(PackedJs.findM3u8(html, "https://vidzy.cc/embed-x.html"))
    }

    /**
     * Le gabarit de lecteur figé d'une page gardée par un défi : son seul
     * `.m3u8` est commenté. Le renifleur passe sur tout lien en échec, il ne
     * doit rien en tirer.
     */
    @Test
    fun `la page gardee par un defi ne fournit aucune source`() {
        val page = File("src/jvmCommonTest/resources/waaw/gate_hcaptcha.html").readText()
        assertTrue(".m3u8" in page)
        assertNull(PackedJs.findM3u8(page, "https://waaw.to/e/x"))
    }

    @Test
    fun `un lecteur dans un commentaire HTML ne fournit aucune source`() {
        val page = """
            <!-- <script>player.setup({ file: 'https://vieux.example/a/master.m3u8' })</script> -->
            <div id="v"></div>
        """.trimIndent()
        assertNull(PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    /** L'habillage `<script><!-- … //-->` est du code exécuté, pas un commentaire. */
    @Test
    fun `un script habille d un commentaire HTML reste lu`() {
        val page = """
            <script type="text/javascript"><!--
            player.setup({ file: 'https://cdn.example.com/hls/master.m3u8' });
            //--></script>
        """.trimIndent()
        assertEquals("https://cdn.example.com/hls/master.m3u8", PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    @Test
    fun `un lecteur en commentaire de ligne ne fournit aucune source`() {
        val page = """
            <script>
            // player.src({ src: 'https://vieux.example/a/master.m3u8' });
            var x = 1; // sources: [{ file: 'https://vieux.example/b.m3u8' }]
            </script>
        """.trimIndent()
        assertNull(PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    @Test
    fun `le retrait des commentaires epargne https et les URL sans schema`() {
        val texte = """var s = "//cdn.example/a.js"; src: 'https://cdn.example/a.m3u8'"""
        assertEquals(texte, PackedJs.sansCommentaires(texte))
    }

    /**
     * Format relevé le 20/12/2026 : page non empaquetée, URL en clair affectée à
     * une variable `SRC` (avec `\/` échappés), passée au lecteur par référence.
     */
    @Test
    fun `lit l URL affectee en clair a la variable SRC`() {
        val page = File("src/jvmCommonTest/resources/fsvid/vidzy_embed_src_clair_20261220.html").readText()
        assertEquals(
            "https://u14.vidzy.org/px/8xx0mtz9p5vy/master.m3u8",
            PackedJs.findM3u8(page, "https://vidzy.org/embed-8xx0mtz9p5vy.html"),
        )
    }

    /** Le nouveau chemin hérite du rejet du leurre. */
    @Test
    fun `une variable SRC portant le leurre ne rend rien`() {
        val page = """<script>var C="x",SRC="https:\/\/s1.fsvid.lol\/troll\/master.m3u8",ST="https:\/\/s1.fsvid.lol\/stat";""" +
            """p.src({src:SRC,type:"application/x-mpegURL"});</script>"""
        assertNull(PackedJs.findM3u8(page, "https://vidzy.org/embed-x.html"))
    }

    @Test
    fun `une variable SRC hors m3u8 ne rend rien`() {
        val page = """<script>var C="x",SRC="https:\/\/u14.vidzy.org\/px\/x\/video.mp4",ST="https:\/\/u14.vidzy.org\/px\/x\/stat";""" +
            """p.src({src:SRC,type:"video/mp4"});</script>"""
        assertNull(PackedJs.findM3u8(page, "https://vidzy.org/embed-x.html"))
    }

    /** Seule la variable `SRC` est lue : ni `src` ni `Src` déclarés en minuscules. */
    @Test
    fun `une variable src en minuscules n est pas lue`() {
        val page = """<script>var c="x",src="https:\/\/u14.vidzy.org\/px\/x\/master.m3u8",st="y";</script>"""
        assertNull(PackedJs.findM3u8(page, "https://vidzy.org/embed-x.html"))
    }

    /** Un attribut HTML `src` sans déclaration de variable n'est lu par aucun motif sur le HTML brut. */
    @Test
    fun `un attribut HTML video src dans le HTML brut ne rend rien`() {
        val page = """<html><body><video src="https://exemple.test/a/master.m3u8"></video></body></html>"""
        assertNull(PackedJs.findM3u8(page, "https://exemple.test/e/x"))
    }

    /** Une chaîne `.m3u8` isolée dans le HTML brut n'est attachée à aucun lecteur. */
    @Test
    fun `le motif fourre-tout ne lit pas le HTML brut`() {
        val page = """<script>var tpl = "https://cdn.example.com/modele/master.m3u8";</script>"""
        assertNull(PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    @Test
    fun `le motif fourre-tout lit le script de-empaquete`() {
        val page = packed("""0 u="https://cdn.example.com/hls/b.m3u8"""", 10, listOf("var"))
        assertEquals("https://cdn.example.com/hls/b.m3u8", PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    /** Un leurre placé avant la vraie URL ne doit pas la masquer, ni être rendu. */
    @Test
    fun `un leurre avant la vraie URL est saute dans le script de-empaquete`() {
        val page = packed(
            """0 d="https://s1.example/troll/master.m3u8";0 u="https://cdn.example.com/hls/b.m3u8"""",
            10,
            listOf("var"),
        )
        assertEquals("https://cdn.example.com/hls/b.m3u8", PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    @Test
    fun `un script de-empaquete ne contenant que le leurre ne rend rien`() {
        val page = packed("""0 d="https://s1.example/troll/master.m3u8"""", 10, listOf("var"))
        assertNull(PackedJs.findM3u8(page, "https://h.example/e/x"))
    }

    /**
     * Le dé-empaquetage en une passe : jetons à plusieurs chiffres, mots vides
     * laissés tels quels, et pas de zéro de tête (« 01 » n'est pas le mot 1).
     */
    @Test
    fun `de-empaquete en base 36 en une seule passe`() {
        val dict = MutableList(37) { "" }.apply {
            this[10] = "hello"
            this[11] = "alert"
            this[36] = "monde"
        }
        val page = packed("""b("a");b(10);b(01);b(c)""", 36, dict)
        assertEquals("""alert("hello");alert(monde);alert(01);alert(c)""", PackedJs.unpackHtml(page))
    }
}
