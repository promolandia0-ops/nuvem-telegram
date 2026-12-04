package br.geracaoai.nuvem.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.work.Backup
import br.geracaoai.nuvem.work.OrganizarTopicos
import br.geracaoai.nuvem.work.PatrimonioTrab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

private val Verde = Color(0xFF43A047)
private val Vermelho = Color(0xFFE53935)

/** Cartão do grupo (ex.: "Patrimônio"): analisar, enviar o que falta, organizar e apagar repetidas (grupo e celular). */
@Composable
fun PatrimonioCard() {
    val ctx = LocalContext.current
    val res by PatrimonioTrab.resultado.collectAsState()
    val estado by PatrimonioTrab.estado.collectAsState()
    val rodando by PatrimonioTrab.rodando.collectAsState()
    val org by OrganizarTopicos.estado.collectAsState()
    val nome by produceState("o grupo", res?.dest) {
        value = withContext(Dispatchers.IO) {
            val id = res?.dest ?: Prefs.chatId
            runCatching { Td.send(TdApi.GetChat(id), 10_000).title }.getOrNull()?.ifBlank { null } ?: "o grupo"
        }
    }
    var verGrupo by remember { mutableStateOf(false) }
    var verCelular by remember { mutableStateOf(false) }
    var confirmaOrg by remember { mutableStateOf(false) }
    var msgCel by remember { mutableStateOf<String?>(null) }

    // apagar do celular: o Android pergunta (vai para a Lixeira, dá para recuperar por 30 dias)
    var pendentes by remember { mutableStateOf<List<FotoCel>>(emptyList()) }
    val lixeira = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val r0 = PatrimonioTrab.resultado.value
        if (r.resultCode == Activity.RESULT_OK && r0 != null) {
            val foram = pendentes.map { it.id }.toHashSet()
            val novo = Patrimonio.Resultado(r0.quando, r0.celular.filter { it.id !in foram }, r0.nuvem, r0.topicos, r0.dest, r0.pasta, r0.faltando,
                r0.jaNaNuvem, r0.repetidasGrupo, emptyList(), r0.foraDoLugar, r0.recuperadas, r0.soltas, r0.relocalizadas, r0.sumiram, foraDoGrupo = r0.foraDoGrupo)
            PatrimonioTrab.resultado.value = novo; Patrimonio.ultimo = novo
            msgCel = "${foram.size} repetidas foram para a Lixeira do celular (some em 30 dias; dá para recuperar até lá)."
        } else msgCel = "Nada foi apagado do celular."
        pendentes = emptyList()
    }
    fun apagarDoCelular() {
        val r0 = res ?: return
        val lista = r0.repetidasCelular.flatMap { it.drop(1) }
        if (lista.isEmpty()) { msgCel = "Nenhuma repetida no celular ✓"; return }
        pendentes = lista
        runCatching {
            val pi = MediaStore.createTrashRequest(ctx.contentResolver, lista.map { it.uri }, true)
            lixeira.launch(IntentSenderRequest.Builder(pi.intentSender).build())
        }.onFailure { msgCel = "O Android não deixou apagar: ${it.message}" }
    }

    GlassCard(padding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Analytics, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(nome, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Compara TUDO do celular (o mesmo do Recentes da Galeria) com o que já está no grupo, pelo conteúdo da foto.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (rodando) LinearProgressIndicator(Modifier.fillMaxWidth())
        estado?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp)) }

        res?.let { r ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Linha("No celular", "${r.celular.size}")
                Linha("No grupo", "${r.nuvem.size}")
                Linha("Do celular que já está no grupo", "${r.jaNaNuvem - r.foraDoGrupo}")
                if (r.foraDoGrupo > 0) Linha("No Telegram, mas fora do grupo (Organizar traz)", "${r.foraDoGrupo}", Vermelho)
                Linha("Falta enviar", "${r.totalFaltando}", if (r.totalFaltando > 0) Vermelho else Verde)
                Linha("No grupo fora da pasta certa / como arquivo", "${r.foraDoLugar}", if (r.foraDoLugar > 0) Vermelho else Verde)
                Linha("Repetidas no grupo", "${r.apagarGrupo}", if (r.apagarGrupo > 0) Vermelho else Verde)
                Linha("Repetidas no celular", "${r.apagarCelular}", if (r.apagarCelular > 0) Vermelho else Verde)
                if (r.recuperadas > 0) Linha("Pastas recuperadas (ex.: Pamela)", "${r.recuperadas}")
                if (r.relocalizadas > 0) Linha("Achadas em outro lugar do Telegram (corrigidas)", "${r.relocalizadas}", Verde)
                if (r.sumiram > 0) Linha("Não existem mais no Telegram (o backup manda de novo)", "${r.sumiram}")
                if (r.faltando.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Falta por pasta: " + r.faltando.entries.sortedByDescending { it.value.size }.take(12).joinToString(" • ") { "${it.key} ${it.value.size}" },
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        Button({ PatrimonioTrab.iniciar(ctx, PatrimonioTrab.ANALISAR) }, Modifier.fillMaxWidth(), enabled = !rodando) {
            Icon(Icons.Rounded.Search, null); Spacer(Modifier.width(8.dp)); Text(if (res == null) "Analisar tudo" else "Analisar de novo")
        }
        if (rodando) TextButton({ PatrimonioTrab.cancelar(ctx) }, Modifier.fillMaxWidth()) { Text("Parar") }
        res?.let { r ->
            // Manda exatamente o que falta, de QUALQUER pasta do celular (não só das pastas marcadas no backup).
            if (r.totalFaltando > 0) Button({
                val caminhos = r.faltando.values.flatten().map { it.path }.filter { it.isNotBlank() }
                br.geracaoai.nuvem.data.BackupQueue.addFiles(caminhos)
                Backup.runNow(ctx, ignoreConstraints = true)
                msgCel = "Enviando ${caminhos.size} arquivos que faltavam no grupo. Acompanhe na notificação."
            }, Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Verde, contentColor = Color.White)) {
                Icon(Icons.Rounded.CloudUpload, null); Spacer(Modifier.width(8.dp)); Text("Enviar o que falta para o grupo (${r.totalFaltando})")
            }
            OutlinedButton({ confirmaOrg = true }, Modifier.fillMaxWidth(), enabled = !rodando) {
                Icon(Icons.Rounded.FolderCopy, null); Spacer(Modifier.width(8.dp))
                Text(if (r.foraDoLugar > 0) "Organizar o grupo (${r.foraDoLugar} fora do lugar)" else "Organizar o grupo")
            }
            org?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (org?.let { st -> listOf("Parado", "Pronto", "Tudo já", "Telegram não").none { st.startsWith(it) } } == true) TextButton({ OrganizarTopicos.cancelar(ctx) }, Modifier.fillMaxWidth()) { Text("Parar de organizar") }
            Button({ verGrupo = true }, Modifier.fillMaxWidth(), enabled = !rodando && r.apagarGrupo > 0,
                colors = ButtonDefaults.buttonColors(containerColor = Vermelho, contentColor = Color.White)) {
                Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(8.dp))
                Text(if (r.apagarGrupo > 0) "Excluir fotos duplicadas do grupo $nome (${r.apagarGrupo})" else "Sem duplicadas no grupo $nome ✓")
            }
            Button({ verCelular = true }, Modifier.fillMaxWidth(), enabled = !rodando && r.apagarCelular > 0,
                colors = ButtonDefaults.buttonColors(containerColor = Vermelho, contentColor = Color.White)) {
                Icon(Icons.Rounded.PhoneAndroid, null); Spacer(Modifier.width(8.dp))
                Text(if (r.apagarCelular > 0) "Excluir fotos duplicadas do celular (${r.apagarCelular})" else "Sem duplicadas no celular ✓")
            }
            msgCel?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }

    if (confirmaOrg) AlertDialog({ confirmaOrg = false },
        title = { Text("Organizar o grupo $nome?") },
        text = { Text("Cada foto e vídeo vai para o tópico da pasta de onde veio (Câmera, WhatsApp, Pamela…), em álbuns de 10, como FOTO aberta (o que está como arquivo JPG/WEBP vira foto). Tópicos Fotos/Vídeos vazios são apagados. Putaria e Originais ficam como estão. É reenviado dentro do Telegram (não sobe de novo do celular) e a mensagem antiga só sai depois que a nova chegou.") },
        confirmButton = { Button({ confirmaOrg = false; OrganizarTopicos.iniciar(ctx) }) { Text("Organizar") } },
        dismissButton = { TextButton({ confirmaOrg = false }) { Text("Cancelar") } })

    val r = res
    if (verGrupo && r != null) Revisao(
        titulo = "Duplicadas no grupo $nome",
        explica = "✓ verde fica (a de maior qualidade). ✗ vermelha é apagada do grupo.",
        grupos = r.repetidasGrupo.map { g -> g.map { p -> Miniatura.Nuvem(p) } },
        botao = "Excluir ${r.apagarGrupo} duplicadas",
        fechar = { verGrupo = false },
        confirmar = { verGrupo = false; PatrimonioTrab.iniciar(ctx, PatrimonioTrab.APAGAR_REPETIDAS) })
    if (verCelular && r != null) Revisao(
        titulo = "Duplicadas no celular",
        explica = "✓ verde fica (maior resolução). ✗ vermelha vai para a Lixeira do celular (dá para recuperar por 30 dias).",
        grupos = r.repetidasCelular.map { g -> g.map { f -> Miniatura.Celular(f) } },
        botao = "Excluir ${r.apagarCelular} duplicadas",
        fechar = { verCelular = false },
        confirmar = { verCelular = false; apagarDoCelular() })
}

@Composable
private fun Linha(rotulo: String, valor: String, cor: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth()) {
        Text(rotulo, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(valor, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = cor)
    }
}

private sealed class Miniatura {
    class Nuvem(val p: Peca) : Miniatura()
    class Celular(val f: FotoCel) : Miniatura()
}

@Composable
private fun Revisao(titulo: String, explica: String, grupos: List<List<Miniatura>>, botao: String, fechar: () -> Unit, confirmar: () -> Unit) {
    AlertDialog(fechar,
        title = { Text(titulo) },
        text = {
            Column {
                Text(explica, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(grupos) { g ->
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(g.size) { i -> Quadro(g[i], fica = i == 0) }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(confirmar, colors = ButtonDefaults.buttonColors(containerColor = Vermelho, contentColor = Color.White)) { Text(botao) } },
        dismissButton = { TextButton(fechar) { Text("Cancelar") } })
}

@Composable
private fun Quadro(m: Miniatura, fica: Boolean) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, m) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                when (m) {
                    is Miniatura.Celular -> ctx.contentResolver.loadThumbnail(m.f.uri, Size(200, 200), null)
                    is Miniatura.Nuvem -> {
                        val msg = Td.send(TdApi.GetMessage(m.p.chat, m.p.msg), 15_000)
                        val f = Repo.thumbFileOf(msg)
                        val path = f?.let { Td.send(TdApi.DownloadFile(it.id, 2, 0, 0, true), 60_000).local.path }
                        path?.let { BitmapFactory.decodeFile(it) } ?: Db.getCloud(m.p.chat, m.p.msg)?.mini?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                }
            }.getOrNull()
        }
    }
    val (lado, desc) = when (m) {
        is Miniatura.Celular -> "${m.f.w}×${m.f.h}" to (m.f.size / 1024).let { if (it > 1024) "${it / 1024} MB" else "$it KB" }
        is Miniatura.Nuvem -> "${m.p.w}×${m.p.h}" to (if (m.p.tipo == Peca.DOC_IMAGEM || m.p.tipo == Peca.DOC || m.p.tipo == Peca.DOC_VIDEO) "arquivo" else (m.p.bytes / 1024).let { if (it > 1024) "${it / 1024} MB" else "$it KB" })
    }
    val cor = if (fica) Verde else Vermelho
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(84.dp).clip(RoundedCornerShape(8.dp)).border(3.dp, cor, RoundedCornerShape(8.dp)).background(Color(0x22000000))) {
            bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            Text(if (fica) "✓" else "✗", Modifier.align(Alignment.TopEnd).padding(3.dp).clip(RoundedCornerShape(50)).background(cor).padding(horizontal = 6.dp),
                color = Color.White, fontWeight = FontWeight.Bold)
        }
        Text(lado, style = MaterialTheme.typography.labelSmall)
        Text(desc, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
