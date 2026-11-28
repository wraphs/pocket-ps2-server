package br.ps2ponte.core.vmc

import br.ps2ponte.core.fs.VHandle
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone

/** Um arquivo de um save (o "icon.sys", o ícone, os dados do jogo). Datas no formato do cartão (8 bytes). */
class ArquivoSave(val nome: String, val dados: ByteArray, val criado: ByteArray, val modificado: ByteArray)

/** Um save de PS2: uma pasta na raiz do cartão (ex.: "BASLUS-20946") com seus arquivos. */
class Save(val nome: String, val criado: ByteArray, val modificado: ByteArray, val arquivos: List<ArquivoSave>) {
    val tamanho: Long get() = arquivos.sumOf { it.dados.size.toLong() }

    /** Nome do jogo como o navegador do PS2 mostra (do icon.sys); o nome da pasta se não tiver. */
    val titulo: String get() = arquivos.firstOrNull { it.nome.equals("icon.sys", true) }?.let { SavesPs2.titulo(it.dados) } ?: nome

    /** Mesmo conteúdo (nomes e bytes dos arquivos), sem olhar as datas. */
    fun igual(outro: Save): Boolean {
        if (outro.nome != nome || outro.arquivos.size != arquivos.size) return false
        val deles = outro.arquivos.associateBy { it.nome }
        return arquivos.all { a -> deles[a.nome]?.dados?.contentEquals(a.dados) == true }
    }
}

/**
 * Cartão de memória do PS2 (imagem de VMC), lido inteiro na memória (um de 8 MB é o normal; aceita até 64 MB).
 *
 * O formato e a ordem das gravações seguem o genvmc e o vmcsaves do RiptOPL (que seguem o mcman da Sony):
 * um cartão novo sai igual ao que o OPL cria; um save novo grava os dados e a pasta dele primeiro, a FAT depois e
 * por último a entrada na raiz que faz ele aparecer. Se a gravação parar no meio, no pior caso sobram clusters
 * marcados como usados que ninguém nomeia, nunca um save apontando para clusters livres.
 *
 * Imagem com ECC (o .ps2 do PCSX2, 528 bytes por página) é lida, mas não gravada: serve só de origem.
 */
class CartaoMemoria private constructor(private val img: ByteArray, val comEcc: Boolean) {
    private val ppc: Int
    private val csize: Int
    private val clusters: Int
    private val alloc: Int
    private val allocEnd: Int
    private val root: Int
    private val epc: Int
    private val fat: IntArray
    private val fatAbs: IntArray
    private val fatSujo: BooleanArray
    private val sujos = LinkedHashSet<Int>() // clusters absolutos alterados (fora a FAT)

    init {
        if (img.size < 512 || String(img, 0, 28, Charsets.US_ASCII) != MAGICO) throw IOException("não é um cartão de memória do PS2")
        val pageLen = le16(img, 0x28)
        ppc = le16(img, 0x2A)
        clusters = le32(img, 0x30)
        alloc = le32(img, 0x34)
        allocEnd = le32(img, 0x38)
        root = le32(img, 0x3C)
        csize = pageLen * ppc
        if (pageLen != 512 || ppc !in 1..16 || csize > 8192 || allocEnd <= 0 || allocEnd > 0x100000 || root !in 0 until allocEnd ||
            clusters <= 0 || clusters.toLong() * csize > img.size) throw IOException("cartão de memória danificado")
        epc = csize / 4
        val fatClusters = (allocEnd + epc - 1) / epc
        if (fatClusters > 32 * epc) throw IOException("cartão de memória danificado")
        fat = IntArray(fatClusters * epc)
        fatAbs = IntArray(fatClusters)
        fatSujo = BooleanArray(fatClusters)
        // A FAT indireta (ifc) diz onde estão os clusters da FAT; a FAT encadeia os clusters alocáveis
        for (k in 0 until fatClusters) {
            val ifc = le32(img, 0x50 + (k / epc) * 4)
            if (ifc !in 0 until clusters) throw IOException("cartão de memória danificado")
            val abs = le32(img, ifc * csize + (k % epc) * 4)
            if (abs !in 0 until clusters) throw IOException("cartão de memória danificado")
            fatAbs[k] = abs
            for (e in 0 until epc) fat[k * epc + e] = le32(img, abs * csize + e * 4)
        }
    }

    /** Espaço livre para saves, em bytes. */
    fun livre(): Long = livres().toLong() * csize

    /** Os saves (pastas da raiz), na ordem do cartão. */
    fun saves(): List<Save> = pastasDaRaiz().mapNotNull { (_, off) -> lerPasta(off) }

    fun ler(nome: String): Save? = pastasDaRaiz().firstOrNull { (n, _) -> n == nome }?.let { lerPasta(it.second) }

    enum class Gravou { OK, EXISTE, SEM_ESPACO }

    /** Grava o save como uma pasta nova na raiz (na memória; [salvar] leva para o arquivo). Nunca sobrescreve. */
    fun gravar(s: Save): Gravou {
        if (comEcc) throw IOException("cartão com ECC: só leitura")
        if (pastasDaRaiz().any { it.first == s.nome }) return Gravou.EXISTE
        val per = csize / ENT
        val rootDot = entrada(root, 0) ?: throw IOException("cartão de memória danificado")
        val rootLen = le32(img, rootDot + 4)
        // Lugar na raiz: o primeiro que um save apagado deixou, senão um a mais no fim
        var slot = (2 until minOf(rootLen, DIR_MAX)).firstOrNull { i -> entrada(root, i)?.let { modo(it) and EXISTE == 0 } == true } ?: -1
        var cresce = false
        if (slot < 0) {
            if (rootLen >= DIR_MAX) return Gravou.SEM_ESPACO
            slot = rootLen
            cresce = slot % per == 0 // o último cluster da raiz está cheio
        }
        val dirEnts = 2 + s.arquivos.size
        val dirClusters = (dirEnts + per - 1) / per
        val precisa = dirClusters + (if (cresce) 1 else 0) + s.arquivos.sumOf { ((it.dados.size + csize - 1) / csize) }
        if (precisa > livres()) return Gravou.SEM_ESPACO

        val dica = intArrayOf(0)
        // Os dados dos arquivos
        val primeiros = IntArray(s.arquivos.size) { FIM }
        for ((i, f) in s.arquivos.withIndex()) {
            val n = (f.dados.size + csize - 1) / csize
            if (n == 0) continue
            val c0 = alocar(n, dica)
            primeiros[i] = c0
            var c = c0
            for (k in 0 until n) {
                val base = (alloc + c) * csize
                java.util.Arrays.fill(img, base, base + csize, 0xFF.toByte())
                val off = k * csize
                System.arraycopy(f.dados, off, img, base, minOf(csize, f.dados.size - off))
                sujos += alloc + c
                c = proximo(c)
            }
        }
        // A pasta do save: ".", "..", depois os arquivos (como o mcman monta uma pasta nova)
        val dirPrimeiro = alocar(dirClusters, dica)
        val dirBuf = ByteArray(dirClusters * csize)
        escreverEntrada(dirBuf, 0, MODO_PASTA, 0, s.criado, root, slot, s.modificado, ".")
        escreverEntrada(dirBuf, ENT, MODO_PAI, 0, s.criado, 0, 0, s.modificado, "..")
        for ((i, f) in s.arquivos.withIndex()) {
            escreverEntrada(dirBuf, (2 + i) * ENT, MODO_ARQUIVO, f.dados.size, f.criado, if (primeiros[i] == FIM) 0 else primeiros[i], 0, f.modificado, f.nome)
        }
        var c = dirPrimeiro
        for (k in 0 until dirClusters) {
            System.arraycopy(dirBuf, k * csize, img, (alloc + c) * csize, csize)
            sujos += alloc + c
            c = proximo(c)
        }
        // Lugar na raiz para mais uma entrada
        if (cresce) {
            var ultimo = root
            var passos = 0
            while (proximo(ultimo) != FIM && passos++ < allocEnd) ultimo = proximo(ultimo)
            val novo = alocar(1, dica)
            java.util.Arrays.fill(img, (alloc + novo) * csize, (alloc + novo + 1) * csize, 0)
            sujos += alloc + novo
            mudarFat(ultimo, USADO or novo)
        }
        // Por último o save aparece: a entrada na raiz, depois a contagem da raiz
        val e = entrada(root, slot) ?: throw IOException("cartão de memória danificado")
        java.util.Arrays.fill(img, e, e + ENT, 0)
        escreverEntrada(img, e, MODO_PASTA, dirEnts, s.criado, dirPrimeiro, 0, s.modificado, s.nome)
        sujos += e / csize
        if (slot >= rootLen) {
            put32(img, rootDot + 4, slot + 1)
            sujos += rootDot / csize
        }
        return Gravou.OK
    }

    /** Leva as mudanças para o arquivo: dados e pastas novas, depois a FAT, por último a raiz. */
    fun salvar(h: VHandle) {
        if (comEcc) throw IOException("cartão com ECC: só leitura")
        val daRaiz = HashSet<Int>()
        var c = root
        var passos = 0
        while (c != FIM && passos++ <= allocEnd) { daRaiz += alloc + c; c = proximo(c) }
        for (abs in sujos) if (abs !in daRaiz) h.write(abs.toLong() * csize, img, abs * csize, csize)
        for (k in fatSujo.indices) if (fatSujo[k]) {
            val abs = fatAbs[k]
            h.write(abs.toLong() * csize, img, abs * csize, csize)
            fatSujo[k] = false
        }
        for (abs in sujos) if (abs in daRaiz) h.write(abs.toLong() * csize, img, abs * csize, csize)
        sujos.clear()
    }

    /** A imagem inteira (para um cartão novo). */
    fun bytes(): ByteArray = img

    // ------------------------------------------------------------------ por dentro

    private fun livres(): Int {
        var n = 0
        for (c in 0 until allocEnd) if (fat[c] and USADO == 0) n++
        return n
    }

    private fun proximo(c: Int): Int {
        if (c !in 0 until allocEnd) return FIM
        val e = fat[c]
        if (e == FIM || e and USADO == 0) return FIM
        return e and 0x7FFFFFFF
    }

    private fun mudarFat(c: Int, valor: Int) {
        fat[c] = valor
        val k = c / epc
        put32(img, fatAbs[k] * csize + (c % epc) * 4, valor)
        fatSujo[k] = true
    }

    /** Uma corrente de [n] clusters livres (a partir de [dica]); o primeiro deles. */
    private fun alocar(n: Int, dica: IntArray): Int {
        var primeiro = FIM
        var anterior = FIM
        var falta = n
        var c = dica[0]
        while (c < allocEnd && falta > 0) {
            if (fat[c] and USADO == 0) {
                mudarFat(c, FIM)
                if (anterior != FIM) mudarFat(anterior, USADO or c) else primeiro = c
                anterior = c
                falta--
            }
            c++
        }
        dica[0] = c
        if (falta > 0) throw IOException("cartão cheio")
        return primeiro
    }

    /** Onde está, na imagem, a entrada [indice] da pasta que começa no cluster [dir]; null se a corrente acaba. */
    private fun entrada(dir: Int, indice: Int): Int? {
        val per = csize / ENT
        var c = dir
        var n = indice / per
        if (n > allocEnd) return null
        while (n-- > 0 && c != FIM) c = proximo(c)
        if (c == FIM || c !in 0 until allocEnd) return null
        return (alloc + c) * csize + (indice % per) * ENT
    }

    private fun modo(off: Int) = le16(img, off)
    private fun nomeEm(off: Int): String {
        var fim = off + 64
        while (fim < off + 96 && img[fim] != 0.toByte()) fim++
        return String(img, off + 64, fim - off - 64, Charsets.ISO_8859_1)
    }

    private fun pastasDaRaiz(): List<Pair<String, Int>> {
        val dot = entrada(root, 0) ?: return emptyList()
        val n = minOf(le32(img, dot + 4), DIR_MAX)
        return (2 until n).mapNotNull { i ->
            val e = entrada(root, i) ?: return@mapNotNull null
            val m = modo(e)
            if (m and EXISTE != 0 && m and PASTA != 0) nomeEm(e) to e else null
        }
    }

    private fun lerPasta(dirEnt: Int): Save? {
        val primeiro = le32(img, dirEnt + 16)
        val n = minOf(le32(img, dirEnt + 4), DIR_MAX)
        val arquivos = ArrayList<ArquivoSave>()
        var total = 0L
        for (i in 2 until n) {
            val e = entrada(primeiro, i) ?: return null
            val m = modo(e)
            if (m and EXISTE == 0 || m and ARQUIVO == 0) continue
            val tam = le32(img, e + 4)
            total += tam
            if (tam < 0 || total > img.size) return null
            arquivos += ArquivoSave(nomeEm(e), lerCorrente(le32(img, e + 16), tam) ?: return null,
                img.copyOfRange(e + 8, e + 16), img.copyOfRange(e + 24, e + 32))
        }
        return Save(nomeEm(dirEnt), img.copyOfRange(dirEnt + 8, dirEnt + 16), img.copyOfRange(dirEnt + 24, dirEnt + 32), arquivos)
    }

    private fun lerCorrente(primeiro: Int, tam: Int): ByteArray? {
        val out = ByteArray(tam)
        var feito = 0
        var c = primeiro
        while (feito < tam) {
            if (c !in 0 until allocEnd) return null
            val n = minOf(csize, tam - feito)
            System.arraycopy(img, (alloc + c) * csize, out, feito, n)
            feito += n
            c = proximo(c)
        }
        return out
    }

    companion object {
        const val MAGICO = "Sony PS2 Memory Card Format "
        private const val ENT = 512
        private const val DIR_MAX = 4096
        private const val EXISTE = 0x8000
        private const val PASTA = 0x0020
        private const val ARQUIVO = 0x0010
        private const val MODO_PASTA = 0x8427   // existe, 0400, pasta, x, w, r
        private const val MODO_PAI = 0xA426     // "..": o mesmo, escondido, sem leitura (mcman, genvmc)
        private const val MODO_ARQUIVO = 0x8497 // existe, 0400, fechado, arquivo, x, w, r
        private const val USADO = Int.MIN_VALUE // 0x80000000
        private const val LIVRE = 0x7FFFFFFF
        private const val FIM = -1             // 0xFFFFFFFF
        const val MAIOR = 64 * 1024 * 1024 + 64 * 32 * 1024 // 64 MB com ECC

        /** Abre uma imagem (com ou sem ECC). Lança IOException se não for um cartão do PS2. */
        fun abrir(dados: ByteArray): CartaoMemoria {
            if (dados.size < 512 || String(dados, 0, 28, Charsets.US_ASCII) != MAGICO) throw IOException("não é um cartão de memória do PS2")
            val clusters = le32(dados, 0x30).toLong()
            val ppc = le16(dados, 0x2A)
            val paginas = clusters * ppc
            if (paginas > 0 && dados.size >= paginas * 528) {
                // Tira a área de reserva (ECC) de cada página
                val limpo = ByteArray((paginas * 512).toInt())
                for (p in 0 until paginas.toInt()) System.arraycopy(dados, p * 528, limpo, p * 512, 512)
                return CartaoMemoria(limpo, comEcc = true)
            }
            return CartaoMemoria(dados, comEcc = false)
        }

        /** Começa como um cartão do PS2? (Só os primeiros bytes.) */
        fun ehCartao(inicio: ByteArray): Boolean = inicio.size >= 28 && String(inicio, 0, 28, Charsets.US_ASCII) == MAGICO

        /**
         * Um cartão novo, formatado e vazio, igual ao que o OPL/RiptOPL cria (genvmc: páginas de 512 bytes, sem
         * ECC, 2 páginas por cluster, blocos de 16 páginas). 8 MB dão o cartão padrão: alloc_offset 41, 8135 clusters.
         */
        fun formatar(tamanhoMb: Int = 8, agora: Long = System.currentTimeMillis()): CartaoMemoria {
            val csize = 1024
            val blocksize = 16
            val ppc = 2
            val cpb = blocksize / ppc
            val clusters = tamanhoMb * 1024 * 1024 / csize
            val epc = csize / 4
            val img = ByteArray(clusters * csize) { 0xFF.toByte() } // apaga todos os clusters

            var fatLen = ((clusters shl 2) - 1) / csize + 1
            var ifcLen = ((fatLen shl 2) - 1) / csize + 1
            if (ifcLen > 32) { ifcLen = 32; fatLen = epc shl 5 }
            val ifcList = IntArray(32) { -1 }
            var i = blocksize / 2
            for (j in 0 until ifcLen) ifcList[j] = i++
            var fatIndex = i
            // Clusters da FAT indireta: os números dos clusters da FAT, o resto zerado
            val ifcMem = ByteArray(ifcLen * csize)
            for (j in 0 until fatLen) put32(ifcMem, j * 4, i++)
            for (z in 0 until ifcLen) System.arraycopy(ifcMem, z * csize, img, ifcList[z] * csize, csize)
            val allocOffsetInicial = i

            val backup1 = clusters / cpb - 1
            val backup2 = clusters / cpb - 2
            val hi = ((clusters.toLong() and 0xFFFFFFFFL) * 0x10624dd3L) ushr 32
            val temp = (hi shr 6) - (clusters ushr 31)
            val maxAlloc = ((((((temp shl 5) - temp) shl 2) + temp) shl 3) + 1).toInt()

            // Clusters da FAT: livres (0x7FFFFFFF), o primeiro é o fim da raiz
            val limite = (clusters / cpb - 2) * cpb // 2 blocos de reserva no fim
            var j = allocOffsetInicial
            var z = 0
            var allocOffset = 0
            val buf = ByteArray(csize)
            while (j < limite) {
                java.util.Arrays.fill(buf, 0)
                val n = minOf(limite - j, epc)
                for (b in 0 until n) put32(buf, b * 4, LIVRE)
                if (z == 0) {
                    allocOffset = j
                    put32(buf, 0, FIM)
                }
                z += n
                System.arraycopy(buf, 0, img, fatIndex++ * csize, csize)
                j += epc
            }
            val allocEnd = limite - allocOffset

            // Pasta raiz: "." e ".."
            val data = carimbo(agora)
            val r = allocOffset * csize
            java.util.Arrays.fill(img, r, r + 2 * ENT, 0)
            escreverEntrada(img, r, MODO_PASTA, 2, data, 0, 0, data, ".")
            escreverEntrada(img, r + ENT, MODO_PAI, 2, data, 0, 0, data, "..")

            // Superbloco (384 bytes do MCDevInfo do genvmc), o resto do cluster 0 fica em 0xFF
            val sb = ByteArray(384)
            System.arraycopy(MAGICO.toByteArray(Charsets.US_ASCII), 0, sb, 0, 28)
            System.arraycopy("1.2.0.0".toByteArray(Charsets.US_ASCII), 0, sb, 28, 7)
            put16(sb, 40, csize / ppc)
            put16(sb, 42, ppc)
            put16(sb, 44, blocksize)
            put32(sb, 48, clusters)
            put32(sb, 52, allocOffset)
            put32(sb, 56, allocEnd)
            put32(sb, 60, 0)
            put32(sb, 64, backup1)
            put32(sb, 68, backup2)
            for (k in 0 until 32) put32(sb, 80 + k * 4, ifcList[k])
            for (k in 0 until 32) put32(sb, 208 + k * 4, -1)
            sb[336] = 2       // cartão de PS2
            sb[337] = 0x2B
            put32(sb, 340, csize)
            put32(sb, 344, epc)
            put32(sb, 348, cpb)
            put32(sb, 352, 1) // formatado
            put32(sb, 356, 0)
            put32(sb, 368, maxAlloc)
            put32(sb, 380, -1)
            System.arraycopy(sb, 0, img, 0, sb.size)
            return CartaoMemoria(img, comEcc = false)
        }

        /** Data no formato do cartão: reservado, seg, min, hora, dia, mês, ano (LE), no horário do Japão (como o PS2). */
        fun carimbo(ms: Long): ByteArray {
            val c = Calendar.getInstance(TimeZone.getTimeZone("GMT+09:00")).apply { timeInMillis = ms }
            val ano = c.get(Calendar.YEAR)
            return byteArrayOf(0, c.get(Calendar.SECOND).toByte(), c.get(Calendar.MINUTE).toByte(), c.get(Calendar.HOUR_OF_DAY).toByte(),
                c.get(Calendar.DAY_OF_MONTH).toByte(), (c.get(Calendar.MONTH) + 1).toByte(), (ano and 0xFF).toByte(), (ano shr 8).toByte())
        }

        private fun escreverEntrada(b: ByteArray, off: Int, modo: Int, tamanho: Int, criado: ByteArray, cluster: Int, dirEntry: Int, modificado: ByteArray, nome: String) {
            put16(b, off, modo)
            put32(b, off + 4, tamanho)
            System.arraycopy(criado, 0, b, off + 8, 8)
            put32(b, off + 16, cluster)
            put32(b, off + 20, dirEntry)
            System.arraycopy(modificado, 0, b, off + 24, 8)
            val n = nome.toByteArray(Charsets.ISO_8859_1)
            System.arraycopy(n, 0, b, off + 64, minOf(32, n.size))
        }

        internal fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        internal fun le32(b: ByteArray, o: Int) =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
        internal fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
        internal fun put32(b: ByteArray, o: Int, v: Int) {
            b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte(); b[o + 2] = (v shr 16).toByte(); b[o + 3] = (v shr 24).toByte()
        }
    }
}
