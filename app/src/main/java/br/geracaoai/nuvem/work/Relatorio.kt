package br.geracaoai.nuvem.work

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.*

/** Relatório SÓ DE LEITURA: cada foto/vídeo, de que pasta veio, como o app soube, e onde está agora. Não mexe em nada. */
object Relatorio {
    data class Linha(val pasta: String, val total: Int, val noLugar: Int, val copiar: Int, val copiados: Int)

    const val SITUACAO_CERTO = "no tópico certo"
    const val SITUACAO_COPIAR = "vai ganhar cópia no tópico certo"
    const val SITUACAO_COPIADO = "já tem cópia no tópico certo"
    const val SITUACAO_FICA = "fica onde está"
    const val SITUACAO_SEM = "sem pasta (conferir)"

    private fun csv(s: String) = "\"" + s.replace("\"", "\"\"").replace("\n", " ") + "\""

    suspend fun gerar(c: Context, r: Patrimonio.Resultado, aviso: (String) -> Unit): Pair<String?, List<Linha>> {
        val copiados = Copiados(c)
        val nomeChat = HashMap<Long, String>()
        val salvas = runCatching { Localizador.mensagensSalvas() }.getOrDefault(0L)
        suspend fun chat(id: Long) = nomeChat.getOrPut(id) {
            when (id) {
                salvas -> "Mensagens Salvas"
                r.dest -> "Grupo " + (runCatching { Td.send(TdApi.GetChat(id), 10_000).title }.getOrNull() ?: "")
                else -> runCatching { Td.send(TdApi.GetChat(id), 10_000).title }.getOrNull() ?: "chat $id"
            }
        }
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR"))
        val sb = StringBuilder("﻿")
        sb.append(listOf("pasta", "como soube a pasta", "situação", "nome", "tipo", "data", "onde está", "tópico atual", "tamanho (MB)", "mensagem").joinToString(";")).append("\n")
        val resumo = HashMap<String, IntArray>()
        var n = 0
        val ordem = r.nuvem.sortedWith(compareBy({ if ((r.pasta[it.chat to it.msg] ?: "").contains("pamela", true)) 0 else 1 }, { r.pasta[it.chat to it.msg] ?: "" }, { it.data }))
        for (p in ordem) {
            val k = p.chat to p.msg
            val pasta = Patrimonio.pastaFinal(r, p) ?: Patrimonio.SEM_PASTA
            val topico = r.topicos[p.chat]?.get(p.topico) ?: ""
            val ci = Db.getCloud(p.chat, p.msg)
            val situacao = when {
                pasta == Patrimonio.SEM_PASTA -> SITUACAO_SEM
                pasta == Patrimonio.PUTARIA || pasta == Topics.ORIGINAIS -> SITUACAO_FICA
                p.chat == r.dest && topico.equals(pasta, true) && (p.tipo == Peca.FOTO || p.tipo == Peca.VIDEO || p.tipo == Peca.DOC) -> SITUACAO_CERTO
                copiados.tem(p) -> SITUACAO_COPIADO
                else -> SITUACAO_COPIAR
            }
            val tipo = when (p.tipo) { Peca.FOTO -> "foto"; Peca.VIDEO -> "vídeo"; Peca.DOC_IMAGEM -> "foto (arquivo)"; Peca.DOC_VIDEO -> "vídeo (arquivo)"; else -> "arquivo" }
            val quando = (ci?.taken?.takeIf { it > 0 } ?: p.data * 1000L)
            sb.append(listOf(csv(pasta), csv(r.origem[k] ?: ""), csv(situacao), csv(ci?.name?.takeIf { it != "item" } ?: p.nome),
                tipo, fmt.format(Date(quando)), csv(chat(p.chat)), csv(topico), String.format(Locale.US, "%.1f", p.bytes / 1048576.0), "${p.chat}/${p.msg}").joinToString(";")).append("\n")
            val a = resumo.getOrPut(pasta) { IntArray(4) }
            a[0]++
            when (situacao) { SITUACAO_CERTO -> a[1]++; SITUACAO_COPIAR -> a[2]++; SITUACAO_COPIADO -> a[3]++ }
            if (++n % 500 == 0) aviso("Montando o relatório: $n de ${r.nuvem.size}")
        }
        val linhas = resumo.entries.map { Linha(it.key, it.value[0], it.value[1], it.value[2], it.value[3]) }
            .sortedWith(compareBy({ if (it.pasta.contains("pamela", true)) 0 else if (it.pasta == Patrimonio.SEM_PASTA) 2 else 1 }, { -it.total }))
        // salva em Download/Nuvem (abre no Excel/Planilhas)
        val nome = "relatorio-nuvem-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date()) + ".csv"
        val salvo = runCatching {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, nome); put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Nuvem/")
            }
            val u = c.contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)!!
            c.contentResolver.openOutputStream(u)!!.use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
            "Download/Nuvem/$nome"
        }.getOrNull()
        return salvo to linhas
    }
}
