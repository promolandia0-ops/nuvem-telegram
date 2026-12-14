package br.geracaoai.nuvem.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import br.geracaoai.nuvem.data.EscolhaTopico
import br.geracaoai.nuvem.data.TopicoLogica
import br.geracaoai.nuvem.tg.TgTopicos

/** Linha "Onde procurar: Patrimônio › Câmera  [Trocar]". */
@Composable
fun EscolhaTopicoLinha(escolha: EscolhaTopico?, onTrocar: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.clickable(enabled = enabled) { onTrocar() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Forum, null)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Onde procurar", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(escolha?.rotulo ?: "Toque para escolher o grupo e o tópico", style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onTrocar, enabled = enabled) { Text(if (escolha == null) "Escolher" else "Trocar") }
        }
    }
}

/**
 * Escolher grupo → tópico, lido direto do Telegram (não depende do índice do backup).
 * Grupo com tópicos: lista todos os tópicos (e "Grupo inteiro"). Grupo sem tópicos: "Grupo inteiro".
 */
@Composable
fun EscolherTopicoDialog(onDismiss: () -> Unit, onEscolher: (EscolhaTopico) -> Unit) {
    var grupos by remember { mutableStateOf<List<TgTopicos.Grupo>?>(null) }
    var erro by remember { mutableStateOf<String?>(null) }
    var grupo by remember { mutableStateOf<TgTopicos.Grupo?>(null) }
    var topicos by remember { mutableStateOf<List<TgTopicos.Topico>?>(null) }
    var busca by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try { grupos = TgTopicos.grupos() } catch (e: Exception) { erro = "Não consegui ler seus grupos: ${e.message ?: "erro"}"; grupos = emptyList() }
    }
    LaunchedEffect(grupo) {
        val g = grupo ?: return@LaunchedEffect
        topicos = null
        topicos = if (!g.forum) emptyList() else try { TgTopicos.topicos(g.id) } catch (e: Exception) { erro = "Não consegui ler os tópicos: ${e.message ?: "erro"}"; emptyList() }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (grupo != null) { grupo = null; topicos = null } else onDismiss() }) { Icon(Icons.Rounded.ArrowBack, "Voltar") }
                    Text(if (grupo == null) "Escolher grupo" else grupo!!.titulo, style = MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
                erro?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
                val g = grupo
                if (g == null) {
                    OutlinedTextField(busca, { busca = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        placeholder = { Text("Procurar grupo") }, leadingIcon = { Icon(Icons.Rounded.Search, null) }, singleLine = true)
                    val lista = grupos
                    if (lista == null) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    else {
                        val vis = lista.filter { TopicoLogica.combina(it.titulo, busca) }
                        if (vis.isEmpty()) Text("Nenhum grupo encontrado.", Modifier.padding(16.dp))
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                            items(vis, key = { it.id }) { x ->
                                LinhaEscolha(Icons.Rounded.Groups, x.titulo.ifBlank { "(sem nome)" },
                                    listOfNotNull(if (x.forum) "com tópicos" else "sem tópicos", if (x.doBackup) "backup do app" else null).joinToString(" • ")) { grupo = x }
                            }
                        }
                    }
                } else {
                    val tops = topicos
                    if (tops == null) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                        item(key = "inteiro") {
                            LinhaEscolha(Icons.Rounded.Groups, "Grupo inteiro", if (g.forum) "todos os tópicos (mais demorado)" else "todas as fotos e vídeos do grupo") {
                                onEscolher(EscolhaTopico(g.id, g.titulo, 0, "")); onDismiss()
                            }
                        }
                        if (g.forum && tops.isNotEmpty()) item(key = "tt") {
                            Text("${tops.size} tópicos", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                        }
                        items(tops, key = { "t${it.id}" }) { t ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                                onEscolher(EscolhaTopico(g.id, g.titulo, t.id, t.nome)); onDismiss()
                            }.padding(vertical = 12.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(14.dp).clip(CircleShape).background(Color(0xFF000000.toInt() or t.cor)))
                                Spacer(Modifier.width(12.dp))
                                Text(t.nome.ifBlank { "(sem nome)" } + if (t.geral) " (Geral)" else "", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Icon(Icons.Rounded.ChevronRight, null)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LinhaEscolha(icon: androidx.compose.ui.graphics.vector.ImageVector, titulo: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onClick() }.padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(titulo, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Rounded.ChevronRight, null)
    }
}
