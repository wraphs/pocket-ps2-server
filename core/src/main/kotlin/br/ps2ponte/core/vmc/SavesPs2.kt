package br.ps2ponte.core.vmc

import br.ps2ponte.core.fs.VFile
import java.io.IOException
import java.nio.charset.Charset
import java.text.Normalizer

/** Saves de PS2 fora de um cartão: .psu (EMS / uLaunchELF) e pastas soltas; título e código do jogo. */
object SavesPs2 {
    private const val ENT = 512
    private const val ALINHA_PSU = 1024
    private const val MAX_ARQUIVOS = 64
    private const val MAX_TAMANHO = 8 * 1024 * 1024 // um cartão de 8 MB inteiro

    /** Extensões de saves de outros programas que ainda não são lidas (o app só avisa). */
    val NAO_SUPORTADOS = setOf("max", "cbs", "xps", "sps", "npo", "p2m")
    val CARTOES = setOf("bin", "ps2", "mcd", "mc2", "vmc", "mcr")

    /**
     * Lê um .psu: a entrada da pasta, "." e "..", depois cada arquivo (entrada + dados alinhados em 1 KB).
     * Mesmas conferências do vmcsaves do RiptOPL (nomes válidos, sem nome repetido, até 64 arquivos, até 8 MB).
     */
    fun lerPsu(b: ByteArray): Save {
        fun ruim(): Nothing = throw IOException("arquivo .psu inválido")
        if (b.size < 3 * ENT) ruim()
        val modo0 = CartaoMemoria.le16(b, 0)
        val len = CartaoMemoria.le32(b, 4)
        val nome = nomeEm(b, 0)
        if (modo0 and 0x20 == 0 || len !in 2..4096 || !nomeOk(nome)) ruim()
        if (nomeEm(b, ENT) != "." || nomeEm(b, 2 * ENT) != "..") ruim()
        var p = 3 * ENT
        val arquivos = ArrayList<ArquivoSave>()
        var total = 0L
        repeat(len - 2) {
            if (p + ENT > b.size) ruim()
            val modo = CartaoMemoria.le16(b, p)
            val tam = CartaoMemoria.le32(b, p + 4)
            val n = nomeEm(b, p)
            val criado = b.copyOfRange(p + 8, p + 16)
            val modificado = b.copyOfRange(p + 24, p + 32)
            p += ENT
            if (modo and 0x10 == 0) return@repeat // pasta dentro do save: nada vem depois da entrada
            total += tam
            if (tam < 0 || arquivos.size >= MAX_ARQUIVOS || total > MAX_TAMANHO || !nomeOk(n) || arquivos.any { it.nome == n }) ruim()
            if (p + tam > b.size) ruim()
            arquivos += ArquivoSave(n, b.copyOfRange(p, p + tam), criado, modificado)
            p += tam
            if (tam % ALINHA_PSU != 0) p += ALINHA_PSU - tam % ALINHA_PSU
        }
        if (arquivos.isEmpty()) ruim()
        return Save(nome, b.copyOfRange(8, 16), b.copyOfRange(24, 32), arquivos)
    }

    /** Uma pasta solta com os arquivos do save (como o uLaunchELF copia para o pendrive). */
    fun lerPasta(dir: VFile): Save {
        if (!nomeOk(dir.name)) throw IOException("nome de save inválido: ${dir.name}")
        val arquivos = ArrayList<ArquivoSave>()
        var total = 0L
        for (f in dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }) {
            if (!nomeOk(f.name)) throw IOException("nome de arquivo inválido: ${f.name}")
            total += f.length()
            if (arquivos.size >= MAX_ARQUIVOS || total > MAX_TAMANHO) throw IOException("save grande demais: ${dir.name}")
            val dados = f.open(false).use { h -> ByteArray(h.length().toInt()).also { h.readFully(0, it, 0, it.size) } }
            val data = CartaoMemoria.carimbo(f.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis())
            arquivos += ArquivoSave(f.name, dados, data, data)
        }
        if (arquivos.isEmpty()) throw IOException("pasta sem arquivos: ${dir.name}")
        val agora = CartaoMemoria.carimbo(System.currentTimeMillis())
        return Save(dir.name, agora, agora, arquivos)
    }

    /** Parece uma pasta de save? (Tem icon.sys, como todo save de PS2.) */
    fun ehPastaDeSave(dir: VFile): Boolean = dir.isDirectory && dir.listFiles().orEmpty().any { it.isFile && it.name.equals("icon.sys", true) }

    private val CODIGO = Regex("""^B[A-Z]([A-Z]{4})[-_]?(\d{3})\.?(\d{2})""")

    /** Código do jogo pelo nome da pasta do save: "BASLUS-20946…" → "SLUS_209.46" (null se não seguir o padrão). */
    fun codigo(nomeSave: String): String? =
        CODIGO.find(nomeSave.uppercase())?.let { "${it.groupValues[1]}_${it.groupValues[2]}.${it.groupValues[3]}" }

    private val SJIS: Charset? = try { Charset.forName("Shift_JIS") } catch (e: Exception) { null }

    /** Título do save no icon.sys (Shift-JIS, duas linhas): "Grand Theft Auto San Andreas". */
    fun titulo(iconSys: ByteArray): String? {
        if (iconSys.size < 0xC0 + 68 || String(iconSys, 0, 4, Charsets.US_ASCII) != "PS2D") return null
        var fim = 0xC0
        while (fim < 0xC0 + 68 && iconSys[fim] != 0.toByte()) fim++
        val quebra = CartaoMemoria.le16(iconSys, 6).coerceIn(0, fim - 0xC0)
        fun dec(a: Int, b: Int): String {
            if (b <= a) return ""
            val s = SJIS?.let { String(iconSys, a, b - a, it) } ?: String(iconSys, a, b - a, Charsets.ISO_8859_1)
            // Letras de largura cheia (Ａ, １, espaço ideográfico) viram as normais
            return Normalizer.normalize(s, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim()
        }
        return listOf(dec(0xC0, 0xC0 + quebra), dec(0xC0 + quebra, fim)).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
    }

    private fun nomeEm(b: ByteArray, off: Int): String {
        var fim = off + 64
        while (fim < off + 96 && b[fim] != 0.toByte()) fim++
        return String(b, off + 64, fim - off - 64, Charsets.ISO_8859_1)
    }

    /** Nome que uma pasta ou arquivo do cartão aceita: 1 a 32 bytes, sem "/", não "." nem "..". */
    fun nomeOk(n: String) = n.isNotEmpty() && n.toByteArray(Charsets.ISO_8859_1).size <= 32 && '/' !in n && n != "." && n != ".."
}
