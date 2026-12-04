package br.geracaoai.nuvem.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.geracaoai.nuvem.data.DiagLog
import br.geracaoai.nuvem.data.Uso
import br.geracaoai.nuvem.data.Vigia
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.work.Tarefas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Central: tudo que está rodando (com Parar/Pausar) + diagnóstico de por que tá lento/travando. */
@Composable
fun CentralScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val agora by Vigia.agora.collectAsStateWithLifecycle()
    val travadas by Vigia.travadas.collectAsStateWithLifecycle()
    val conexao by Td.connection.collectAsStateWithLifecycle()
    var estados by remember { mutableStateOf<List<Triple<Tarefas.Tarefa, String, String?>>>(emptyList()) }
    var tick by remember { mutableIntStateOf(0) }
    var ultimoCrash by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tick) {
        while (true) {
            estados = withContext(Dispatchers.IO) { Tarefas.todas.map { t -> Triple(t, Tarefas.estado(ctx, t), runCatching { t.detalhe() }.getOrNull()) } }
            ultimoCrash = withContext(Dispatchers.IO) { DiagLog.tail(500).lines().lastOrNull { "[CRASH]" in it } }
            delay(1500)
        }
    }
    val rodando = estados.filter { it.second == "Rodando" }
    val dicas = buildList {
        if (!Td.ready) add("O Telegram ainda não conectou (${conexao}). Sem ele nada carrega: confira a internet.")
        else if (conexao != "ready") add("Telegram: $conexao. Enquanto não volta, fotos e vídeos ficam esperando.")
        if (android.os.Process.myUid() / 100000 != 0) add("A Nuvem está instalada dentro da Pasta Segura (ou outro perfil). Tudo que ela restaura fica SÓ lá dentro: o Player e o gerenciador de fora não enxergam. Na galeria da Pasta Segura, selecione e use \"Mover para fora da Pasta segura\", ou instale a Nuvem fora dela.")
        if (agora.internet == "sem internet") add("Sem internet agora.")
        if (agora.internet == "dados móveis") add("Você está nos dados móveis: pode ficar bem mais lento que no Wi-Fi.")
        if (rodando.size >= 2) add("${rodando.size} coisas rodando juntas (${rodando.joinToString { it.first.nome }}): a internet e o celular ficam divididos. Pause o que não precisa agora.")
        if (rodando.any { it.first.id == "putaria" }) add("A busca de putaria usa bastante o processador. Se o app estiver pesado, pause ela.")
        if (agora.economia) add("A economia de bateria está ligada: o Android deixa o app mais lento e para coisas em segundo plano.")
        if (agora.memoriaMaxMB > 0 && agora.memoriaMB > agora.memoriaMaxMB * 0.85) add("Memória do app quase cheia (${agora.memoriaMB} de ${agora.memoriaMaxMB} MB).")
        if (agora.livreGB in 0.01..1.5) add("Pouco espaço no celular (${"%.1f".format(agora.livreGB)} GB). Restaurar e baixar precisam de espaço.")
        val recentes = travadas.filter { System.currentTimeMillis() - it.quando < 10 * 60_000 }
        if (recentes.isNotEmpty()) add("A tela travou ${recentes.size}x nos últimos 10 min (maior: ${"%.1f".format(recentes.maxOf { it.ms } / 1000.0)} s). O lugar fica anotado abaixo.")
        if (Uso.vendo) add("Você está vendo foto/vídeo: backup e restaurar ficam pausados enquanto isso.")
        if (isEmpty()) add("Tudo certo agora. Se travar, volte aqui: o motivo fica anotado.")
    }
    val fmt = remember { SimpleDateFormat("dd/MM HH:mm:ss", Locale("pt", "BR")) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onBack) { Icon(Icons.Rounded.ArrowBack, "Voltar") }
                Text("Central e diagnóstico", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
                Cartao("Agora") {
                    Linha("Baixando", "${agora.baixandoKBs} KB/s")
                    Linha("Enviando", "${agora.enviandoKBs} KB/s")
                    Linha("Internet", agora.internet)
                    Linha("Telegram", if (Td.ready) (if (conexao == "ready") "conectado" else conexao) else "não conectado")
                    Linha("Memória do app", "${agora.memoriaMB} / ${agora.memoriaMaxMB} MB")
                    Linha("Espaço livre", "${"%.1f".format(agora.livreGB)} GB")
                    Linha("Bateria", (if (agora.bateria >= 0) "${agora.bateria}%" else "?") + if (agora.economia) " • economia LIGADA" else "")
                }
                Cartao("Por que pode estar lento") { dicas.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 3.dp)) } }
                Cartao("O que está rodando") {
                    if (estados.isEmpty()) Text("Carregando…")
                    estados.forEach { (t, st, det) ->
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(t.nome, fontWeight = FontWeight.SemiBold)
                                    Text(st + (det?.takeIf { it.isNotBlank() && st != "Parado" }?.let { " • $it" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (st == "Rodando") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                }
                                val ativo = st != "Parado"
                                if (st == "Pausado" && t.continuar != null) TextButton({ Tarefas.continuar(ctx, t.id); tick++ }) { Text("Continuar") }
                                else if (ativo && t.pausar != null) TextButton({ Tarefas.pausar(ctx, t.id); tick++ }) { Text("Pausar") }
                                if (ativo) TextButton({ Tarefas.parar(ctx, t.id); tick++ }) { Text("Parar", color = MaterialTheme.colorScheme.error) }
                            }
                            HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Button({ Tarefas.pararTudo(ctx); tick++; Toast.makeText(ctx, "Parei tudo.", Toast.LENGTH_SHORT).show() }, Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Parar tudo") }
                }
                Cartao("Arquivos restaurados") {
                    var trabalhando by remember { mutableStateOf(false) }
                    var msg by remember { mutableStateOf<String?>(null) }
                    Text("Confere tudo que a Nuvem já restaurou: tira os que ficaram escondidos, corrige formato/extensão errada e mostra em que pasta cada um está.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium); Spacer(Modifier.height(8.dp)) }
                    Button({
                        trabalhando = true; msg = "Conferindo…"
                        scope.launch {
                            val r = runCatching { br.geracaoai.nuvem.data.Repo.consertarRestaurados(ctx) { msg = it } }.getOrNull()
                            msg = if (r == null) "Não consegui conferir agora." else buildString {
                                append("${r.total} arquivos restaurados pela Nuvem.\n")
                                if (r.liberados > 0) append("✔ ${r.liberados} estavam escondidos e agora aparecem.\n")
                                if (r.renomeados > 0) append("✔ ${r.renomeados} estavam com formato/extensão errada e foram corrigidos.\n")
                                if (r.apagadosVazios > 0) append("✔ ${r.apagadosVazios} arquivos vazios (restauração que falhou) apagados.\n")
                                if (r.liberados + r.renomeados + r.apagadosVazios == 0) append("Nenhum problema encontrado.\n")
                                if (r.pastas.isNotEmpty()) append("\nOnde estão (procure no gerenciador):\n")
                                r.pastas.take(12).forEach { (p, n) -> append("• $p ($n)\n") }
                            }.trim()
                            trabalhando = false
                        }
                    }, Modifier.fillMaxWidth(), enabled = !trabalhando) { Text(if (trabalhando) "Conferindo…" else "Conferir e consertar") }
                }
                Cartao("Travadas da tela") {
                    if (travadas.isEmpty()) Text("Nenhuma desde que o app abriu.", style = MaterialTheme.typography.bodyMedium)
                    travadas.takeLast(8).reversed().forEach { t ->
                        Text("${fmt.format(Date(t.quando))} • ${"%.1f".format(t.ms / 1000.0)} s", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        Text(t.onde, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(6.dp))
                    }
                }
                Cartao("Último fechamento do app (crash)") {
                    Text(ultimoCrash ?: "Nenhum registrado.", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 12.dp)) {
                    Button({
                        scope.launch {
                            val txt = withContext(Dispatchers.IO) {
                                DiagLog.report(ctx) + "\n--- Travadas ---\n" + Vigia.travadas.value.joinToString("\n") { "${fmt.format(Date(it.quando))} ${it.ms}ms ${it.onde}" } +
                                    "\n--- Agora ---\n" + Vigia.agora.value
                            }
                            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("diagnostico", txt))
                            Toast.makeText(ctx, "Copiado. Cole no chat pra eu ver.", Toast.LENGTH_SHORT).show()
                        }
                    }, Modifier.weight(1f)) { Text("Copiar relatório") }
                    OutlinedButton({ DiagLog.clear(); Vigia.travadas.value = emptyList() }, Modifier.weight(1f)) { Text("Limpar") }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun Cartao(titulo: String, conteudo: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(vertical = 6.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(14.dp)) {
            Text(titulo, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            conteudo()
        }
    }
}

@Composable
private fun Linha(a: String, b: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(a, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(b, fontWeight = FontWeight.Medium, color = Color.Unspecified)
    }
}
