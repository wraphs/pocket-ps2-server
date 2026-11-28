package br.ps2ponte.core.vmc

import br.ps2ponte.core.fs.VFile
import java.io.IOException

/**
 * Deixa os saves no padrão "um VMC por jogo" do RiptOPL: VMC/<código ou grupo>_0.bin, ligado ao jogo pelo
 * "$VMC_0=" do CFG/<código>.cfg (é o que o OPL e o RiptOPL leem).
 *
 * Origens que ele entende, dentro da pasta VMC: saves .psu, pastas de save soltas (com icon.sys) e cartões que
 * não seguem o padrão (um cartão com os saves de vários jogos, um .ps2 do PCSX2…). Cada save vai para o cartão
 * do jogo dele, achado pelo nome da pasta do save ("BASLUS-20946…" → SLUS_209.46). Nada é apagado: a origem
 * que foi toda aproveitada vai para VMC/Importados; um save que já existe no cartão do jogo não é trocado.
 */
object OrganizadorVmc {
    const val IMPORTADOS = "Importados"
    private const val TAMANHO = 8L * 1024 * 1024

    class JogoVmc(val id: String, val titulo: String)

    class Origem(val arquivo: VFile, val saves: List<Save>)

    class Importacao(val origem: Origem, val save: Save, val cartao: String)

    class Plano(
        val vmc: VFile,
        val cfg: VFile,
        /** Cartões a criar (nomes sem ".bin"), os necessários para importar primeiro. */
        val novos: List<String>,
        val importar: List<Importacao>,
        /** Código do jogo → cartão a escrever no "$VMC_0" do CFG. */
        val ligar: Map<String, String>,
        /** Origens que vão inteiras para VMC/Importados se tudo nelas der certo. */
        val guardar: List<Origem>,
        /** Saves que já estão no cartão do jogo (o do cartão fica). */
        val jaEstavam: Int,
        /** "origem: save (código)" de saves de jogos que não estão na lista: ficam onde estão. */
        val semJogo: List<String>,
        /** Arquivos que não deu para ler, ou de formato ainda não suportado. */
        val avisos: List<String>,
    ) {
        val vazio get() = novos.isEmpty() && importar.isEmpty() && ligar.isEmpty() && guardar.isEmpty()
    }

    class Resultado(var criados: Int = 0, var importados: Int = 0, var jaEstavam: Int = 0, var ligados: Int = 0, var guardados: Int = 0) {
        val semEspaco = ArrayList<String>()
        val erros = ArrayList<String>()
    }

    private fun pasta(raiz: VFile, nome: String): VFile =
        raiz.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(nome, true) } ?: raiz.child(nome)

    private fun arquivo(dir: VFile, nome: String): VFile =
        dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(nome, true) } ?: dir.child(nome)

    private fun ler(f: VFile): ByteArray = f.open(false).use { h ->
        val n = h.length()
        if (n > CartaoMemoria.MAIOR) throw IOException("${f.name}: grande demais")
        ByteArray(n.toInt()).also { h.readFully(0, it, 0, it.size) }
    }

    /** O "$VMC_0" do CFG do jogo (null se não tiver). */
    fun cartaoDoCfg(cfgDir: VFile, id: String): String? {
        val f = arquivo(cfgDir, "$id.cfg")
        if (!f.exists()) return null
        return String(ler(f), Charsets.UTF_8).lines().firstOrNull { it.startsWith("\$VMC_0=") }?.substringAfter('=')?.trim()?.ifEmpty { null }
    }

    /** O cartão do jogo, se existir: o do CFG ou o do padrão. */
    fun cartaoDoJogo(raiz: VFile, id: String): Pair<String, VFile>? {
        val vmc = pasta(raiz, "VMC")
        if (!vmc.exists()) return null
        val nomes = listOfNotNull(cartaoDoCfg(pasta(raiz, "CFG"), id), GruposVmc.cartao(id)).distinct()
        for (n in nomes) arquivo(vmc, "$n.bin").takeIf { it.exists() }?.let { return n to it }
        return null
    }

    fun planejar(raiz: VFile, jogos: List<JogoVmc>, criarTodos: Boolean, trazer: Boolean): Plano {
        val vmc = pasta(raiz, "VMC")
        val cfgDir = pasta(raiz, "CFG")
        val itens = if (vmc.exists()) vmc.listFiles().orEmpty() else emptyList()
        fun existe(nome: String) = itens.any { it.isFile && it.name.equals("$nome.bin", true) }

        // Qual cartão cada grupo usa (jogos da mesma série caem no mesmo)
        val porGrupo = jogos.groupBy { GruposVmc.grupo(it.id) }
        val cfgAtual = jogos.associate { it.id to (try { cartaoDoCfg(cfgDir, it.id) } catch (e: IOException) { null }) }

        // Origens: tudo na pasta VMC que não é um cartão no padrão
        val origens = ArrayList<Origem>()
        val avisos = ArrayList<String>()
        if (trazer) for (f in itens.sortedBy { it.name.lowercase() }) {
            if (f.name.equals(IMPORTADOS, true) || f.name.startsWith(".")) continue
            val ext = f.name.substringAfterLast('.', "").lowercase()
            try {
                when {
                    f.isDirectory && SavesPs2.ehPastaDeSave(f) -> origens += Origem(f, listOf(SavesPs2.lerPasta(f)))
                    f.isFile && ext == "psu" -> origens += Origem(f, listOf(SavesPs2.lerPsu(ler(f))))
                    f.isFile && ext in SavesPs2.CARTOES -> {
                        val base = f.name.substringBeforeLast('.')
                        if (ext == "bin" && GruposVmc.ehPorJogo(base)) continue // já é um cartão de jogo
                        if (!cabecalhoDeCartao(f)) continue
                        origens += Origem(f, CartaoMemoria.abrir(ler(f)).saves())
                    }
                    f.isFile && ext in SavesPs2.NAO_SUPORTADOS -> avisos += "${f.name}: formato .$ext ainda não suportado"
                }
            } catch (e: Exception) {
                avisos += "${f.name}: ${e.message ?: "não deu para ler"}"
            }
        }

        // Para onde vai cada save
        val conteudo = HashMap<String, Set<String>?>() // cartão → nomes dos saves que ele já tem
        fun jaTem(cartao: String, save: String): Boolean {
            val nomes = conteudo.getOrPut(cartao) {
                if (!existe(cartao)) null else try { CartaoMemoria.abrir(ler(arquivo(vmc, "$cartao.bin"))).saves().map { it.nome }.toSet() } catch (e: Exception) { null }
            }
            return nomes?.contains(save) == true
        }
        val importar = ArrayList<Importacao>()
        val semJogo = ArrayList<String>()
        val guardar = ArrayList<Origem>()
        var jaEstavam = 0
        val destinos = LinkedHashSet<String>()
        val vistos = HashSet<Pair<String, String>>()
        for (o in origens) {
            var tudo = o.saves.isNotEmpty()
            for (s in o.saves) {
                val cod = SavesPs2.codigo(s.nome)
                val grupo = cod?.let { GruposVmc.grupo(it) }
                if (grupo == null || grupo !in porGrupo) {
                    semJogo += "${o.arquivo.name}: ${s.titulo} (${cod ?: s.nome})"
                    tudo = false
                    continue
                }
                val cartao = "${grupo}_0"
                destinos += cartao
                when {
                    jaTem(cartao, s.nome) -> jaEstavam++
                    !vistos.add(cartao to s.nome) -> jaEstavam++ // o mesmo save em duas origens: vai o primeiro
                    else -> importar += Importacao(o, s, cartao)
                }
            }
            if (tudo) guardar += o
        }

        // Cartões a criar: os que recebem saves; com "criar todos", o de cada jogo que ainda não tem
        val novos = LinkedHashSet<String>()
        destinos.filterTo(novos) { !existe(it) }
        if (criarTodos) for ((grupo, js) in porGrupo) {
            val nome = "${grupo}_0"
            // Jogo ligado a outro cartão que existe e não vai ser desmontado: é escolha de quem usa, fica
            val outro = js.mapNotNull { cfgAtual[it.id] }.firstOrNull { it != nome }
            if (outro != null && existe(outro) && origens.none { o -> o.arquivo.name.substringBeforeLast('.').equals(outro, true) }) continue
            if (!existe(nome)) novos += nome
        }

        // CFG: liga o jogo ao cartão dele se ainda não estiver ligado a um que fica
        val vaoExistir = itens.filter { it.isFile && it.name.endsWith(".bin", true) }.map { it.name.substringBeforeLast('.') }.toSet() + novos
        // Cartão de origem (fora do padrão) teve os saves copiados para o cartão de cada jogo: o jogo passa a usar o dele
        val desmontados = origens.map { it.arquivo.name.substringBeforeLast('.') }.toSet()
        val ligar = LinkedHashMap<String, String>()
        for (j in jogos) {
            val nome = GruposVmc.cartao(j.id)
            if (nome !in vaoExistir) continue
            val atual = cfgAtual[j.id]
            val atualFica = atual != null && atual != nome && vaoExistir.any { it.equals(atual, true) } && desmontados.none { it.equals(atual, true) }
            if (atual != nome && !atualFica) ligar[j.id] = nome
        }
        return Plano(vmc, cfgDir, novos.toList(), importar, ligar, guardar, jaEstavam, semJogo, avisos)
    }

    private fun cabecalhoDeCartao(f: VFile): Boolean = try {
        f.open(false).use { h -> ByteArray(28).also { h.readFully(0, it, 0, 28) } }.let { CartaoMemoria.ehCartao(it) }
    } catch (e: IOException) { false }

    /**
     * Faz o plano. [livre] diz quanto espaço há na pasta (0 = desconhecido); cada cartão novo ocupa 8 MB.
     * [passo] recebe (feito, total, texto) para a barra de progresso.
     */
    fun executar(p: Plano, livre: Long, passo: (Int, Int, String) -> Unit = { _, _, _ -> }): Resultado {
        val r = Resultado(jaEstavam = p.jaEstavam)
        if (p.vazio) return r
        if (!p.vmc.exists() && !p.vmc.mkdirs()) throw IOException("não deu para criar a pasta VMC")
        val total = p.novos.size + p.importar.size + p.ligar.size + p.guardar.size
        var feito = 0

        // 1. Cartões novos (primeiro os que vão receber saves, que vêm antes no plano)
        var espaco = livre
        for (nome in p.novos) {
            passo(feito++, total, "$nome.bin")
            if (espaco in 1 until TAMANHO + 16 * 1024 * 1024) { r.semEspaco += "$nome.bin"; continue }
            val f = p.vmc.child("$nome.bin")
            try {
                val dados = CartaoMemoria.formatar().bytes()
                f.open(true).use { h -> h.setLength(0); h.write(0, dados, 0, dados.size) }
                r.criados++
                if (espaco > 0) espaco -= TAMANHO
            } catch (e: IOException) {
                try { f.delete() } catch (_: Exception) {}
                r.erros += "$nome.bin: ${e.message}"
            }
        }

        // 2. Saves para os cartões (um cartão aberto por vez)
        val falhou = HashSet<Origem>()
        for ((cartao, lista) in p.importar.groupBy { it.cartao }) {
            val f = arquivo(p.vmc, "$cartao.bin")
            if (!f.exists()) { lista.forEach { falhou += it.origem }; feito += lista.size; continue }
            try {
                val c = CartaoMemoria.abrir(ler(f))
                if (c.comEcc) throw IOException("cartão com ECC")
                for (i in lista) {
                    passo(feito++, total, "${i.save.titulo} → $cartao")
                    when (c.gravar(i.save)) {
                        CartaoMemoria.Gravou.OK -> r.importados++
                        CartaoMemoria.Gravou.EXISTE -> r.jaEstavam++
                        CartaoMemoria.Gravou.SEM_ESPACO -> { r.semEspaco += "${i.save.titulo} → $cartao.bin"; falhou += i.origem }
                    }
                }
                f.open(true).use { h -> c.salvar(h) }
            } catch (e: IOException) {
                r.erros += "$cartao.bin: ${e.message}"
                lista.forEach { falhou += it.origem }
            }
        }

        // 3. CFG de cada jogo apontando para o cartão dele
        if (p.ligar.isNotEmpty() && !p.cfg.exists()) p.cfg.mkdirs()
        for ((id, cartao) in p.ligar) {
            passo(feito++, total, "$id.cfg")
            if (!arquivo(p.vmc, "$cartao.bin").exists()) continue
            try {
                ligarNoCfg(p.cfg, id, cartao)
                r.ligados++
            } catch (e: IOException) {
                r.erros += "$id.cfg: ${e.message}"
            }
        }

        // 4. Origens aproveitadas por inteiro vão para VMC/Importados (nada é apagado)
        if (p.guardar.any { it !in falhou }) {
            val dest = pasta(p.vmc, IMPORTADOS)
            if (!dest.exists()) dest.mkdirs()
            for (o in p.guardar) {
                passo(feito++, total, o.arquivo.name)
                if (o in falhou) continue
                var alvo = dest.child(o.arquivo.name)
                var n = 2
                while (alvo.exists()) {
                    val nome = o.arquivo.name
                    alvo = dest.child(if ('.' in nome && o.arquivo.isFile) "${nome.substringBeforeLast('.')} ($n).${nome.substringAfterLast('.')}" else "$nome ($n)")
                    n++
                }
                if (o.arquivo.renameTo(alvo)) r.guardados++
            }
        }
        return r
    }

    /** Escreve "$VMC_0=<cartão>" no CFG do jogo, trocando a linha que houver e mantendo o resto. */
    fun ligarNoCfg(cfgDir: VFile, id: String, cartao: String) {
        val f = arquivo(cfgDir, "$id.cfg")
        val atual = if (f.exists()) String(ler(f), Charsets.UTF_8) else ""
        val linhas = atual.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toMutableList()
        val i = linhas.indexOfFirst { it.startsWith("\$VMC_0=") }
        if (i >= 0) linhas[i] = "\$VMC_0=$cartao" else {
            if (linhas.isEmpty()) linhas += "CfgVersion=8"
            linhas += "\$VMC_0=$cartao"
        }
        val dados = linhas.joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.UTF_8)
        f.open(true).use { h -> h.setLength(0); h.write(0, dados, 0, dados.size) }
    }
}
