package br.geracaoai.nuvem.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.geracaoai.nuvem.data.RestoreStore
import br.geracaoai.nuvem.data.Uso
import br.geracaoai.nuvem.work.Restore

/** Enquanto esta tela está aberta, o que roda por trás espera (a internet fica pra ela). */
@Composable
fun MarcarUsoNaTela() {
    DisposableEffect(Unit) { Uso.entrou(); onDispose { Uso.saiu() } }
}

/** Barra "Restaurando 12 de 340" com o andamento, dentro do app. */
@Composable
fun RestoreBar(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val and by Restore.andamento.collectAsStateWithLifecycle()
    val fila by RestoreStore.queue.collectAsStateWithLifecycle()
    val pausado by Restore.pausado.collectAsStateWithLifecycle()
    val pend = remember(fila) { fila.count { it.state == "pending" || it.state == "running" } }
    // sem andamento do trabalho: pergunta ao Android em que pé está (esperando internet, na fila…)
    var estadoAndroid by remember { mutableStateOf<androidx.work.WorkInfo.State?>(null) }
    LaunchedEffect(pend > 0, and == null) {
        while (pend > 0 && and == null) {
            estadoAndroid = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Restore.estadoWork(ctx) }
            kotlinx.coroutines.delay(2000)
        }
    }
    val parado = and == null && pend > 0 && !pausado && estadoAndroid != androidx.work.WorkInfo.State.RUNNING
    val a = (if (pausado) null else and) ?: if (pend > 0) Restore.Andamento(fila.count { it.state == "done" }, fila.size,
        when {
            estadoAndroid == androidx.work.WorkInfo.State.ENQUEUED -> "Esperando o Android liberar (internet/bateria)…"
            parado -> "Parado. Toque em Começar."
            else -> "Preparando…"
        }, 0) else null
    AnimatedVisibility(a != null, modifier, enter = fadeIn() + slideInVertically { it }, exit = fadeOut() + slideOutVertically { it }) {
        val x = a ?: return@AnimatedVisibility
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 6.dp, shadowElevation = 6.dp) {
            Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Download, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (pausado) "Restauração pausada • ${x.feitos} de ${x.total}" else if (x.total > 0) "Restaurando ${x.feitos} de ${x.total}" else "Restaurando…", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (pausado) "Toque em Continuar quando quiser" else if (x.esperando) "Pausado enquanto você vê a foto/vídeo" else if (x.pct > 0) "${x.nome} • ${x.pct}%" else x.nome,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (parado) TextButton({ Restore.forcar(ctx) }) { Text("Começar") }
                    else if (pausado) TextButton({ Restore.continuar(ctx) }) { Text("Continuar") }
                    else TextButton({ Restore.pausar(ctx) }) { Text("Pausar") }
                    TextButton({ Restore.cancel(ctx) }) { Text("Parar") }
                }
                Spacer(Modifier.height(8.dp))
                if (x.total > 0) {
                    val frac = ((x.feitos + x.pct / 100f) / x.total).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().padding(end = 8.dp).height(5.dp))
                } else LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 8.dp).height(5.dp))
            }
        }
    }
}
