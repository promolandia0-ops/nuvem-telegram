package br.geracaoai.nuvem.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.geracaoai.nuvem.data.CloudItem
import br.geracaoai.nuvem.data.DupItem
import br.geracaoai.nuvem.data.DupStore
import br.geracaoai.nuvem.data.formatSize
import br.geracaoai.nuvem.work.Dups
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Aba "Duplicadas": acha tudo que está repetido no Telegram (fotos, vídeos, arquivos) e mostra pra apagar. */
@Composable
fun DupScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { DupStore.init(ctx) }
    val st by DupStore.state.collectAsStateWithLifecycle()
    val sel by DupStore.selected.collectAsStateWithLifecycle()
    var confirmar by remember { mutableStateOf(false) }
    val marcados = remember(st.groups, sel) { st.groups.flatten().filter { DupStore.key(it) in sel } }
    val bytesMarcados = marcados.sumOf { it.size.coerceAtLeast(0) }
    val ocupado = st.scanning || st.deleting

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(12.dp))
        Text("Duplicadas", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text("Fotos, vídeos e qualquer arquivo repetido no seu Telegram. A busca continua mesmo se você sair do app.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ Dups.procurar(ctx) }, Modifier.weight(1f).height(52.dp), enabled = !ocupado, shape = RoundedCornerShape(14.dp)) {
                Icon(Icons.Rounded.Search, null); Spacer(Modifier.width(8.dp))
                Text(if (st.scanning) "Procurando…" else "Procurar duplicadas", fontWeight = FontWeight.SemiBold)
            }
            if (ocupado) OutlinedButton({ Dups.parar(ctx) }, Modifier.height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("Parar") }
        }
        if (ocupado) {
            Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(st.progress, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        }
        st.result?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
        if (st.groups.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("${st.groups.size} grupos • ${st.copies} cópias • ${formatSize(st.wasted)} repetidos" + if (st.preview) " (prévia, conferindo…)" else "",
                style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ DupStore.selectAllCopies() }, enabled = !ocupado) { Text("Marcar todas as cópias") }
                TextButton({ DupStore.clearSelection() }, enabled = !ocupado) { Text("Desmarcar") }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(st.groups, key = { g -> g.joinToString(",") { DupStore.key(it) } }) { g -> DupGroupCard(g, sel, enabled = !ocupado) }
            }
            Button({ confirmar = true }, Modifier.fillMaxWidth().height(56.dp).padding(bottom = 8.dp), enabled = !ocupado && marcados.isNotEmpty(),
                shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935), contentColor = Color.White)) {
                Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(8.dp))
                Text("Apagar ${marcados.size} marcadas • ${formatSize(bytesMarcados)}", fontWeight = FontWeight.SemiBold)
            }
        } else if (!ocupado && st.updatedAt == 0L) {
            Spacer(Modifier.height(24.dp))
            Text("Toque em Procurar duplicadas. Você pode sair do app: avisamos na notificação quando terminar.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (confirmar) AlertDialog(
        { confirmar = false },
        title = { Text("Apagar ${marcados.size} duplicadas?") },
        text = { Text("Apaga do Telegram as cópias marcadas (${formatSize(bytesMarcados)}) de forma permanente. De cada grupo fica pelo menos uma cópia, mesmo que você marque todas.") },
        confirmButton = { Button({ confirmar = false; Dups.apagar(ctx) }) { Text("Apagar") } },
        dismissButton = { TextButton({ confirmar = false }) { Text("Cancelar") } },
    )
}

@Composable
private fun DupGroupCard(g: List<DupItem>, sel: Set<String>, enabled: Boolean) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) {
        Column(Modifier.padding(10.dp)) {
            Text("${g.first().name.ifBlank { "Arquivo" }} • ${g.size} cópias • ${formatSize(g.first().size)}",
                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            g.forEachIndexed { idx, it -> DupRow(it, DupStore.key(it) in sel, fica = idx == 0, enabled = enabled) }
        }
    }
}

private val fmtData = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))

@Composable
private fun DupRow(i: DupItem, marcado: Boolean, fica: Boolean, enabled: Boolean) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled) { DupStore.toggle(i) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(marcado, { DupStore.toggle(i) }, enabled = enabled)
        val thumbMod = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp))
        if (i.isPhoto || i.isVideo) Thumb(CloudItem(i.msgId, i.chatId, i.name, i.mime, i.size, i.taken, i.folder, "", i.hash, null, i.uniqueId), thumbMod)
        else Box(thumbMod.background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Description, null) }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            val tipo = when { i.isOriginal -> "Original"; i.isVideo -> "Vídeo"; i.isPhoto -> "Foto"; else -> "Arquivo" }
            val pasta = if (i.folder.startsWith("\u0001")) "" else " • ${i.folder}"
            Text("$tipo$pasta", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val quando = if (i.taken > 0) fmtData.format(Date(i.taken)) else if (i.date > 0) fmtData.format(Date(i.date * 1000L)) else ""
            Text(quando, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (fica) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = Color(0xFF2EB67D)); Spacer(Modifier.width(4.dp))
            Text("fica", style = MaterialTheme.typography.labelSmall, color = Color(0xFF2EB67D))
        }
    }
}
