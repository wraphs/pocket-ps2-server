package br.ps2ponte.core.vmc

/**
 * Jogos de uma mesma série que dividem um cartão (a continuação lê o save do anterior), como o RiptOPL faz:
 * o VMC deles se chama "<grupo>_0" (ex.: "XEBP_100.01_0"); os outros jogos usam o próprio código ("SLUS_209.46_0").
 */
object GruposVmc {
    private val grupoDe: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        GruposVmc::class.java.getResourceAsStream("/br/ps2ponte/core/vmc/grupos.txt")?.bufferedReader(Charsets.UTF_8)?.useLines { linhas ->
            for (l in linhas) {
                if (l.isBlank() || l.startsWith("#")) continue
                val p = l.trim().split(' ')
                for (id in p.drop(1)) m.putIfAbsent(id, p[0])
            }
        }
        m
    }

    /** O grupo do jogo, ou o próprio código se ele não está em nenhum. */
    fun grupo(id: String): String = grupoDe[id] ?: id

    /** Nome do VMC do jogo no slot [slot] (sem ".bin"), como o RiptOPL cria: "<grupo ou código>_<slot>". */
    fun cartao(id: String, slot: Int = 0): String = "${grupo(id)}_$slot"

    /** Nome de cartão no padrão "um por jogo" (código ou grupo + _0/_1)? */
    fun ehPorJogo(nomeSemExtensao: String): Boolean = POR_JOGO.matches(nomeSemExtensao)

    private val POR_JOGO = Regex("""^[A-Z0-9]{4}_\d{3}\.\d{2}_[01]$""", RegexOption.IGNORE_CASE)
}
