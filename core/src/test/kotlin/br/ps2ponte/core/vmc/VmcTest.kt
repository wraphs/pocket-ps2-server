package br.ps2ponte.core.vmc

import br.ps2ponte.core.fs.LocalFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VmcTest {
    @TempDir lateinit var dir: File

    private fun le32(b: ByteArray, o: Int) = CartaoMemoria.le32(b, o)

    /** icon.sys mínimo com o título em Shift-JIS de largura cheia (como os jogos gravam). */
    private fun iconSys(l1: String, l2: String): ByteArray {
        val b = ByteArray(964)
        "PS2D".toByteArray().copyInto(b)
        val t1 = l1.map { if (it == ' ') '　' else (it.code + 0xFEE0).toChar() }.joinToString("").toByteArray(charset("Shift_JIS"))
        val t2 = l2.map { if (it == ' ') '　' else (it.code + 0xFEE0).toChar() }.joinToString("").toByteArray(charset("Shift_JIS"))
        CartaoMemoria.put16(b, 6, t1.size)
        (t1 + t2).copyInto(b, 0xC0)
        return b
    }

    private fun save(nome: String, titulo: String, tamanho: Int): Save {
        val d = CartaoMemoria.carimbo(1_700_000_000_000)
        val dados = ByteArray(tamanho) { (it * 7 + nome.length).toByte() }
        return Save(nome, d, d, listOf(
            ArquivoSave("icon.sys", iconSys(titulo, "Save"), d, d),
            ArquivoSave("icon.ico", ByteArray(3000) { it.toByte() }, d, d),
            ArquivoSave(nome, dados, d, d),
        ))
    }

    /** Um .psu como o uLaunchELF exporta. */
    private fun psu(s: Save): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun ent(modo: Int, len: Int, nome: String) {
            val e = ByteArray(512)
            CartaoMemoria.put16(e, 0, modo)
            CartaoMemoria.put32(e, 4, len)
            s.criado.copyInto(e, 8)
            s.modificado.copyInto(e, 24)
            nome.toByteArray(Charsets.ISO_8859_1).copyInto(e, 64)
            out.write(e)
        }
        ent(0x8427, s.arquivos.size + 2, s.nome)
        ent(0x8427, 0, ".")
        ent(0xA426, 0, "..")
        for (f in s.arquivos) {
            ent(0x8497, f.dados.size, f.nome)
            out.write(f.dados)
            if (f.dados.size % 1024 != 0) out.write(ByteArray(1024 - f.dados.size % 1024))
        }
        return out.toByteArray()
    }

    @Test
    fun formataIgualAoOpl() {
        val img = CartaoMemoria.formatar(agora = 0).bytes()
        assertEquals(8 * 1024 * 1024, img.size)
        assertEquals(CartaoMemoria.MAGICO + "1.2.0.0", String(img, 0, 35, Charsets.US_ASCII))
        assertEquals(512, CartaoMemoria.le16(img, 40))
        assertEquals(8192, le32(img, 48))
        assertEquals(41, le32(img, 52))    // alloc_offset de um cartão de 8 MB da Sony
        assertEquals(8135, le32(img, 56))  // alloc_end
        assertEquals(1023, le32(img, 64))  // backup_block1
        assertEquals(1022, le32(img, 68))  // backup_block2
        assertEquals(8, le32(img, 80))     // ifc_list[0]
        assertEquals(-1, le32(img, 84))
        assertEquals(8001, le32(img, 368)) // max_allocatable_clusters
        assertEquals(0x2B, img[337].toInt())
        // FAT indireta aponta para os clusters 9..40; a primeira entrada da FAT é o fim da raiz
        assertEquals(9, le32(img, 8 * 1024))
        assertEquals(40, le32(img, 8 * 1024 + 31 * 4))
        assertEquals(-1, le32(img, 9 * 1024))
        assertEquals(0x7FFFFFFF, le32(img, 9 * 1024 + 4))
        // Raiz no cluster 41 com "." e ".."
        assertEquals(0x8427, CartaoMemoria.le16(img, 41 * 1024))
        assertEquals(0xA426, CartaoMemoria.le16(img, 41 * 1024 + 512))
        val c = CartaoMemoria.abrir(img)
        assertTrue(c.saves().isEmpty())
        assertEquals(8134L * 1024, c.livre())
    }

    @Test
    fun gravaLeEReabre() {
        val f = File(dir, "SLUS_209.46_0.bin")
        f.writeBytes(CartaoMemoria.formatar().bytes())
        val c = CartaoMemoria.abrir(f.readBytes())
        val saves = (1..7).map { save("BASLUS-2094$it", "Jogo $it", 5000 + it * 3000) }
        for (s in saves) assertEquals(CartaoMemoria.Gravou.OK, c.gravar(s))
        assertEquals(CartaoMemoria.Gravou.EXISTE, c.gravar(saves[0]))
        LocalFile.root(dir).child(f.name).open(true).use { c.salvar(it) }

        val de = CartaoMemoria.abrir(f.readBytes())
        val lidos = de.saves()
        assertEquals(saves.map { it.nome }, lidos.map { it.nome })
        for ((a, b) in saves.zip(lidos)) assertTrue(a.igual(b), a.nome)
        assertEquals("Jogo 3 Save", lidos[2].titulo)
    }

    @Test
    fun cartaoCheioRecusaSemEstragar() {
        val c = CartaoMemoria.formatar()
        assertEquals(CartaoMemoria.Gravou.OK, c.gravar(save("BASLUS-11111", "A", 7_000_000)))
        assertEquals(CartaoMemoria.Gravou.SEM_ESPACO, c.gravar(save("BASLUS-22222", "B", 2_000_000)))
        val de = CartaoMemoria.abrir(c.bytes())
        assertEquals(listOf("BASLUS-11111"), de.saves().map { it.nome })
    }

    @Test
    fun leCartaoComEcc() {
        val c = CartaoMemoria.formatar()
        val s = save("BESLES-50330", "Euro", 20_000)
        c.gravar(s)
        val limpo = c.bytes()
        val ecc = ByteArray(limpo.size / 512 * 528)
        for (p in 0 until limpo.size / 512) limpo.copyInto(ecc, p * 528, p * 512, p * 512 + 512)
        val de = CartaoMemoria.abrir(ecc)
        assertTrue(de.comEcc)
        assertTrue(de.ler("BESLES-50330")!!.igual(s))
    }

    @Test
    fun psuEPasta() {
        val s = save("BASLUS-21050GTA", "GTA", 12345)
        val lido = SavesPs2.lerPsu(psu(s))
        assertTrue(lido.igual(s))
        val p = File(dir, "BASLUS-21050GTA").apply { mkdirs() }
        for (a in s.arquivos) File(p, a.nome).writeBytes(a.dados)
        val daPasta = SavesPs2.lerPasta(LocalFile.root(dir).child(p.name))
        assertTrue(daPasta.igual(s))
    }

    @Test
    fun codigoETitulo() {
        assertEquals("SLUS_209.46", SavesPs2.codigo("BASLUS-20946"))
        assertEquals("SLES_503.30", SavesPs2.codigo("BESLES-50330GAME00"))
        assertEquals("SCUS_973.28", SavesPs2.codigo("BASCUS-97328"))
        assertEquals(null, SavesPs2.codigo("SYS-CONF"))
        assertEquals("Ratchet Clank", SavesPs2.titulo(iconSys("Ratchet", "Clank")))
        assertEquals("SCUS_974.29_0".substringBefore("_0"), "SCUS_974.29")
        assertEquals("XEBP_100.01_0", GruposVmc.cartao("SCUS_974.29"))
        assertEquals("SLUS_209.46_0", GruposVmc.cartao("SLUS_209.46"))
        assertTrue(GruposVmc.ehPorJogo("XEBP_100.01_0"))
        assertFalse(GruposVmc.ehPorJogo("generico"))
    }

    @Test
    fun organizaSavesSoltos() {
        val raiz = File(dir, "jogos")
        val vmc = File(raiz, "VMC").apply { mkdirs() }
        File(raiz, "CFG").mkdirs()
        // Um cartão com saves de dois jogos da lista e um de fora
        val comp = CartaoMemoria.formatar()
        val gta = save("BASLUS-20946", "GTA San Andreas", 40_000)
        val ff = save("BASLUS-20963", "Final Fantasy X", 30_000)
        val fora = save("BASLUS-99999", "Outro Jogo", 10_000)
        listOf(gta, ff, fora).forEach { comp.gravar(it) }
        File(vmc, "generico.bin").writeBytes(comp.bytes())
        // Um .psu e uma pasta, de outro jogo da lista
        val kh = save("BASLUS-20370", "Kingdom Hearts", 25_000)
        File(vmc, "kh.psu").writeBytes(psu(kh))
        val kh2 = save("BASLUS-20370SYS", "Kingdom Hearts Sistema", 1_000)
        File(vmc, "BASLUS-20370SYS").apply { mkdirs(); kh2.arquivos.forEach { File(this, it.nome).writeBytes(it.dados) } }
        // O GTA já estava ligado ao cartão compartilhado
        File(raiz, "CFG/SLUS_209.46.cfg").writeText("CfgVersion=8\r\n\$Compatibility=2\r\n\$VMC_0=generico\r\n")

        val jogos = listOf("SLUS_209.46", "SLUS_209.63", "SLUS_203.70", "SLUS_210.05").map { OrganizadorVmc.JogoVmc(it, it) }
        val r = LocalFile.root(raiz)
        val p = OrganizadorVmc.planejar(r, jogos, criarTodos = true, trazer = true)
        assertEquals(setOf("SLUS_209.46_0", "SLUS_209.63_0", "SLUS_203.70_0", "SLUS_210.05_0"), p.novos.toSet())
        assertEquals(4, p.importar.size)
        assertEquals(1, p.semJogo.size)
        val res = OrganizadorVmc.executar(p, livre = 0)
        assertEquals(4, res.criados)
        assertEquals(4, res.importados)
        assertTrue(res.erros.isEmpty(), res.erros.toString())

        assertTrue(CartaoMemoria.abrir(File(vmc, "SLUS_209.46_0.bin").readBytes()).ler("BASLUS-20946")!!.igual(gta))
        assertTrue(CartaoMemoria.abrir(File(vmc, "SLUS_209.63_0.bin").readBytes()).ler("BASLUS-20963")!!.igual(ff))
        assertEquals(setOf("BASLUS-20370", "BASLUS-20370SYS"), CartaoMemoria.abrir(File(vmc, "SLUS_203.70_0.bin").readBytes()).saves().map { it.nome }.toSet())
        assertTrue(CartaoMemoria.abrir(File(vmc, "SLUS_210.05_0.bin").readBytes()).saves().isEmpty())
        // CFG: o GTA passa a usar o cartão dele, o resto da configuração fica
        val cfg = File(raiz, "CFG/SLUS_209.46.cfg").readText()
        assertTrue("\$VMC_0=SLUS_209.46_0" in cfg && "\$Compatibility=2" in cfg && "generico" !in cfg, cfg)
        assertEquals("SLUS_203.70_0", OrganizadorVmc.cartaoDoCfg(r.child("CFG"), "SLUS_203.70"))
        // O .psu e a pasta foram guardados; o cartão compartilhado fica (tem um save de jogo que não está na lista)
        assertTrue(File(vmc, "Importados/kh.psu").exists())
        assertTrue(File(vmc, "Importados/BASLUS-20370SYS/icon.sys").exists())
        assertTrue(File(vmc, "generico.bin").exists())
        assertNotNull(CartaoMemoria.abrir(File(vmc, "generico.bin").readBytes()).ler("BASLUS-99999"))

        // Rodar de novo não faz nada
        assertTrue(OrganizadorVmc.planejar(r, jogos, criarTodos = true, trazer = true).vazio)

        val saida = System.getenv("VMC_SAIDA")
        if (saida != null) vmc.copyRecursively(File(saida), overwrite = true)
    }

    /** Conferência com o mymcplus (VMC_MYMC = pasta com alvo.bin e os .psu que ele exportou e importou). */
    @Test
    fun leOQueOMymcGrava() {
        val pasta = System.getenv("VMC_MYMC")?.let { File(it) }?.takeIf { it.isDirectory } ?: return
        val cartao = CartaoMemoria.abrir(File(pasta, "alvo.bin").readBytes())
        val psus = pasta.listFiles()!!.filter { it.name.endsWith(".psu") }
        assertTrue(psus.isNotEmpty())
        for (p in psus) {
            val s = SavesPs2.lerPsu(p.readBytes())
            assertTrue(cartao.ler(s.nome)!!.igual(s), s.nome)
        }
        assertEquals("Final Fantasy X Save", cartao.ler("BASLUS-20963")!!.titulo)
        // E um save gravado por nós num cartão em que o mymc já mexeu
        val f = File(dir, "alvo.bin").apply { writeBytes(File(pasta, "alvo.bin").readBytes()) }
        assertEquals(CartaoMemoria.Gravou.OK, cartao.gravar(save("BASLUS-20370", "Kingdom Hearts", 70_000)))
        LocalFile.root(dir).child("alvo.bin").open(true).use { cartao.salvar(it) }
        f.copyTo(File(pasta, "depois.bin"), overwrite = true)
    }

    @Test
    fun grupoDivideCartao() {
        val raiz = File(dir, "g").apply { File(this, "VMC").mkdirs() }
        val jogos = listOf(OrganizadorVmc.JogoVmc("SCUS_974.29", "A"), OrganizadorVmc.JogoVmc("SCES_532.86", "B"))
        val p = OrganizadorVmc.planejar(LocalFile.root(raiz), jogos, criarTodos = true, trazer = true)
        assertEquals(listOf("XEBP_100.01_0"), p.novos)
        OrganizadorVmc.executar(p, 0)
        assertEquals("XEBP_100.01_0", OrganizadorVmc.cartaoDoCfg(LocalFile.root(raiz).child("CFG"), "SCES_532.86"))
        assertContentEquals(CartaoMemoria.formatar(agora = 0).bytes().copyOfRange(0, 41 * 1024), File(raiz, "VMC/XEBP_100.01_0.bin").readBytes().copyOfRange(0, 41 * 1024))
    }
}
