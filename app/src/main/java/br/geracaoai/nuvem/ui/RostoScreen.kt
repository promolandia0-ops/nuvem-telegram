package br.geracaoai.nuvem.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import br.geracaoai.nuvem.data.CloudItem
import br.geracaoai.nuvem.data.Db
import br.geracaoai.nuvem.data.EscolhaTopico
import br.geracaoai.nuvem.data.ORIGINALS_FOLDER
import br.geracaoai.nuvem.data.Prefs
import br.geracaoai.nuvem.rosto.RostoLogica
import br.geracaoai.nuvem.tg.TgTopicos
import br.geracaoai.nuvem.work.BuscaRosto
import br.geracaoai.nuvem.work.Restore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Buscar por rosto": 1) fotos/vídeos de referência → escolher o rosto; 2) escolher grupo e tópico do Telegram;
 * 3) procurar (miniaturas; busca funda opcional) com os achados aparecendo na hora, do mais parecido ao menos.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RostoScreen(onBack: () -> Unit, onOpen: (List<CloudItem>, Int) -> Unit) {
    // voltar: o MainShell fecha esta tela (e antes fecha a foto/vídeo aberto por cima)
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    val refs by BuscaRosto.refs.collectAsStateWithLifecycle()
    val analisando by BuscaRosto.analisandoRef.collectAsStateWithLifecycle()
    val refEstado by BuscaRosto.refEstado.collectAsStateWithLifecycle()
    val candidatos by BuscaRosto.candidatos.collectAsStateWithLifecycle()
    val escolhido by BuscaRosto.escolhido.collectAsStateWithLifecycle()
    val temPessoa by BuscaRosto.temPessoa.collectAsStateWithLifecycle()
    val rodando by BuscaRosto.rodando.collectAsStateWithLifecycle()
    val estado by BuscaRosto.estado.collectAsStateWithLifecycle()
    val achados by BuscaRosto.achados.collectAsStateWithLifecycle()
    val ondeUltima by BuscaRosto.onde.collectAsStateWithLifecycle()
    var onde by remember { mutableStateOf<EscolhaTopico?>(TgTopicos.lembrar(BuscaRosto.CHAVE_TOPICO)) }
    var funda by remember { mutableStateOf(Prefs.raw.getBoolean("rosto_funda2", true)) }
    var escolhendoTopico by remember { mutableStateOf(false) }
    var daNuvem by remember { mutableStateOf(false) }
    var selecionados by remember { mutableStateOf(setOf<Pair<Long, Long>>()) }
    var aviso by remember { mutableStateOf<String?>(null) }
    var esquecer by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { BuscaRosto.carregar(app) } }
        // a busca pode estar rodando por trás (ou começou pela notificação)
        val ativo = withContext(Dispatchers.IO) {
            runCatching { WorkManager.getInstance(app).getWorkInfosForUniqueWork(BuscaRosto.NOME).get().any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }.getOrDefault(false)
        }
        if (ativo) BuscaRosto.rodando.value = true
    }

    val escolher = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(BuscaRosto.MAX_REFS)) { uris ->
        val vagas = BuscaRosto.MAX_REFS - BuscaRosto.refs.value.size
        uris.take(vagas.coerceAtLeast(0)).forEach { u ->
            val video = runCatching { ctx.contentResolver.getType(u) }.getOrNull()?.startsWith("video/") == true
            BuscaRosto.adicionarRef(BuscaRosto.Ref(if (video) "Vídeo do celular" else "Foto do celular", video, uri = u))
        }
    }

    val fortes = remember(achados) { achados.filter { it.nivel == RostoLogica.Nivel.FORTE } }
    val parecidos = remember(achados) { achados.filter { it.nivel == RostoLogica.Nivel.PARECIDO } }
    val ordem = remember(fortes, parecidos) { (fortes + parecidos).map { it.ci } }
    val selecionando = selecionados.isNotEmpty()
    fun chave(ci: CloudItem) = ci.chatId to ci.msgId
    val grade = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    // achou o rosto -> desce pro passo 2; começaram a aparecer resultados -> desce até eles
    LaunchedEffect(escolhido, candidatos.size) { if (candidatos.isNotEmpty() && (escolhido >= 0 || candidatos.size == 1)) runCatching { grade.animateScrollToItem(1) } }
    val temAchados = achados.isNotEmpty()
    LaunchedEffect(temAchados) { if (temAchados) runCatching { grade.animateScrollToItem(2) } }
    fun abrirRef(r: BuscaRosto.Ref) {
        val n = r.nuvem
        if (n != null) { onOpen(listOf(n), 0); return }
        val u = r.uri ?: return
        runCatching {
            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(u, if (r.video) "video/*" else "image/*")
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onBack) { Icon(Icons.Rounded.ArrowBack, "Voltar") }
                Text("Buscar por rosto", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (temPessoa || refs.isNotEmpty()) TextButton({ esquecer = true }, enabled = !rodando && !analisando) { Text("Esquecer") }
            }
            LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.fillMaxSize(), state = grade, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 120.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "quem") {
                    GlassCard(Modifier.padding(vertical = 4.dp), radius = 20.dp, padding = 14.dp) {
                        Text("1. Quem procurar", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("Escolha 1 ou 2 fotos ou vídeos em que o rosto apareça de frente. Tudo é analisado aqui no celular.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        refs.forEachIndexed { i, r ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (r.video) Icons.Rounded.Movie else Icons.Rounded.Image, null)
                                Spacer(Modifier.width(8.dp))
                                Text(r.rotulo, Modifier.weight(1f).clickable { abrirRef(r) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton({ abrirRef(r) }) { Icon(Icons.Rounded.PlayArrow, "Ver") }
                                IconButton({ BuscaRosto.tirarRef(i) }, enabled = !analisando) { Icon(Icons.Rounded.Close, "Tirar") }
                            }
                        }
                        if (refs.size < BuscaRosto.MAX_REFS) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ escolher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                                Modifier.weight(1f), enabled = !analisando) { Icon(Icons.Rounded.PhoneAndroid, null); Spacer(Modifier.width(6.dp)); Text("Do celular") }
                            OutlinedButton({ daNuvem = true }, Modifier.weight(1f), enabled = !analisando) {
                                Icon(Icons.Rounded.Cloud, null); Spacer(Modifier.width(6.dp)); Text("Da Nuvem")
                            }
                        }
                        if (refs.isNotEmpty() && candidatos.isEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Button({ BuscaRosto.analisarReferencias(app) }, Modifier.fillMaxWidth(), enabled = !analisando) {
                                Icon(Icons.Rounded.Face, null); Spacer(Modifier.width(8.dp)); Text(if (analisando) "Lendo os rostos…" else "Achar os rostos")
                            }
                        }
                        if (analisando) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                        refEstado?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
                        if (candidatos.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            if (candidatos.size > 1) Text("Achei ${candidatos.size} rostos diferentes. Arraste pro lado pra ver todos e toque no seu.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                candidatos.forEachIndexed { i, cand ->
                                    val on = i == escolhido
                                    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable { BuscaRosto.escolherPessoa(app, i) }.padding(2.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.size(64.dp).clip(CircleShape)
                                            .border(if (on) 3.dp else 1.dp, if (on) Nv.Cyan else MaterialTheme.colorScheme.outlineVariant, CircleShape)) {
                                            val f = cand.foto
                                            if (f != null) Image(f.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                            else Icon(Icons.Rounded.Face, null, Modifier.align(Alignment.Center))
                                        }
                                        Text("${cand.quadros}×", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            if (escolhido >= 0 || candidatos.size == 1) Text("Rosto escolhido. Agora escolha o tópico abaixo e toque em \"Procurar\": os vídeos achados aparecem embaixo, é só tocar pra assistir.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        } else if (temPessoa && refs.isEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            Text("✔ Rosto da última busca guardado. Pode procurar de novo ou escolher outras referências.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }, key = "onde") {
                    GlassCard(Modifier.padding(vertical = 4.dp), radius = 20.dp, padding = 14.dp) {
                        Text("2. Onde procurar", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        EscolhaTopicoLinha(onde, { escolhendoTopico = true }, enabled = !rodando)
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("Olhar dentro dos vídeos (recomendado)")
                                Text("Para os que ficaram em dúvida: olha a foto maior e alguns quadros do vídeo, sem baixar o vídeo inteiro.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(funda, { funda = it; Prefs.raw.edit().putBoolean("rosto_funda2", it).apply() }, enabled = !rodando)
                        }
                        Spacer(Modifier.height(8.dp))
                        if (rodando) OutlinedButton({ BuscaRosto.cancelar(app) }, Modifier.fillMaxWidth().height(52.dp)) {
                            Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(8.dp)); Text("Parar")
                        } else Button({
                            val e = onde
                            when {
                                !temPessoa -> aviso = "Primeiro escolha as referências e o rosto da pessoa."
                                e == null -> escolhendoTopico = true
                                else -> { selecionados = emptySet(); BuscaRosto.iniciar(app, e, funda) }
                            }
                        }, Modifier.fillMaxWidth().height(52.dp), enabled = !analisando) {
                            Icon(Icons.Rounded.Search, null); Spacer(Modifier.width(8.dp)); Text(onde?.let { "Procurar em ${it.rotulo}" } ?: "Escolher grupo e procurar", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (rodando) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                        estado?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
                        Text("Só lê o Telegram: nada é enviado nem apagado. O que já foi analisado não é lido de novo.",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                if (achados.isEmpty() && !rodando && ondeUltima != null && estado == null) item(span = { GridItemSpan(maxLineSpan) }, key = "vazio") {
                    Text("Nada encontrado na última busca (${ondeUltima}).", Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (fortes.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "hf") {
                        Text("Com certeza (${fortes.size}) — toque pra assistir", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp, start = 4.dp))
                    }
                    items(fortes, key = { "f${it.ci.chatId}_${it.ci.msgId}" }) { a ->
                        Celula(a.ci, chave(a.ci) in selecionados, selecionando,
                            onClick = { if (selecionando) selecionados = selecionados.xor(chave(a.ci)) else onOpen(ordem, ordem.indexOf(a.ci)) },
                            onLong = { selecionados = selecionados + chave(a.ci) })
                    }
                }
                if (parecidos.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "hp") {
                        Column(Modifier.padding(top = 12.dp, start = 4.dp)) {
                            Text("Parecidos, talvez (${parecidos.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text("Podem ser outra pessoa. Ligue a busca mais funda para conferir melhor.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(parecidos, key = { "p${it.ci.chatId}_${it.ci.msgId}" }) { a ->
                        Celula(a.ci, chave(a.ci) in selecionados, selecionando,
                            onClick = { if (selecionando) selecionados = selecionados.xor(chave(a.ci)) else onOpen(ordem, ordem.indexOf(a.ci)) },
                            onLong = { selecionados = selecionados + chave(a.ci) })
                    }
                }
            }
        }
        if (selecionando) {
            val escolhidos = ordem.filter { chave(it) in selecionados }
            Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                .clip(RoundedCornerShape(22.dp)).background(Color(0xE6151C33)).padding(8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                Text("${escolhidos.size}", color = Color.White, fontWeight = FontWeight.SemiBold)
                TextButton({ if (escolhidos.isNotEmpty()) onOpen(escolhidos, 0) }) { Icon(Icons.Rounded.Visibility, null, tint = Color.White); Spacer(Modifier.width(4.dp)); Text("Ver", color = Color.White) }
                TextButton({
                    Restore.enqueue(ctx, escolhidos)
                    aviso = "${escolhidos.size} ${if (escolhidos.size == 1) "item" else "itens"} na fila pra restaurar no celular."
                    selecionados = emptySet()
                }) { Icon(Icons.Rounded.Download, null, tint = Color.White); Spacer(Modifier.width(4.dp)); Text("Restaurar", color = Color.White) }
                TextButton({ selecionados = ordem.map { chave(it) }.toSet() }) { Text("Todos", color = Color.White) }
                IconButton({ selecionados = emptySet() }) { Icon(Icons.Rounded.Close, "Limpar seleção", tint = Color.White) }
            }
        }
        }
    }
    if (escolhendoTopico) EscolherTopicoDialog({ escolhendoTopico = false }) { e -> onde = e; TgTopicos.guardar(BuscaRosto.CHAVE_TOPICO, e) }
    if (daNuvem) EscolherDaNuvemDialog({ daNuvem = false }) { ci ->
        BuscaRosto.adicionarRef(BuscaRosto.Ref(ci.name.ifBlank { if (ci.isVideo) "Vídeo da Nuvem" else "Foto da Nuvem" }, ci.isVideo, nuvem = ci))
    }
    aviso?.let { m -> AlertDialog({ aviso = null }, confirmButton = { TextButton({ aviso = null }) { Text("OK") } }, text = { Text(m) }) }
    if (esquecer) AlertDialog({ esquecer = false },
        title = { Text("Esquecer o rosto?") },
        text = { Text("Apaga do celular o rosto escolhido, as referências e os rostos já analisados. Nada é apagado do Telegram.") },
        confirmButton = { Button({ esquecer = false; BuscaRosto.esquecer(app); selecionados = emptySet() }) { Text("Esquecer") } },
        dismissButton = { TextButton({ esquecer = false }) { Text("Cancelar") } })
}

private fun <T> Set<T>.xor(x: T): Set<T> = if (x in this) this - x else this + x

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Celula(ci: CloudItem, on: Boolean, selecionando: Boolean, onClick: () -> Unit, onLong: () -> Unit) {
    Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(4.dp)).combinedClickable(onClick = onClick, onLongClick = onLong)) {
        Thumb(ci, Modifier.fillMaxSize())
        if (ci.isVideo) Icon(Icons.Rounded.PlayCircle, null, Modifier.align(Alignment.Center).size(34.dp), tint = Color.White.copy(0.9f))
        if (on) Icon(Icons.Rounded.CheckCircle, null, Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp), tint = Nv.Cyan)
        else if (selecionando) Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(18.dp).clip(CircleShape)
            .background(Color.Black.copy(0.35f)).border(1.5.dp, Color.White.copy(0.8f), CircleShape))
    }
}

/** Escolher a referência entre as fotos e vídeos que a Nuvem já mostra na galeria (só leitura). */
@Composable
private fun EscolherDaNuvemDialog(onDismiss: () -> Unit, onEscolher: (CloudItem) -> Unit) {
    var itens by remember { mutableStateOf<List<CloudItem>?>(null) }
    LaunchedEffect(Unit) {
        itens = withContext(Dispatchers.IO) {
            runCatching { Db.allCloudMany(Prefs.galleryChats().filter { it != Prefs.secretChatId }) }.getOrDefault(emptyList())
                .filter { it.folder != ORIGINALS_FOLDER && (it.isVideo || it.mime.startsWith("image/")) }
        }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onDismiss) { Icon(Icons.Rounded.ArrowBack, "Voltar") }
                    Text("Escolher da Nuvem", style = MaterialTheme.typography.titleLarge)
                }
                val l = itens
                when {
                    l == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    l.isEmpty() -> Text("Nada na galeria da Nuvem ainda.", Modifier.padding(16.dp))
                    else -> LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(l, key = { "${it.chatId}_${it.msgId}" }) { ci ->
                            Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(4.dp)).clickable { onEscolher(ci); onDismiss() }) {
                                Thumb(ci, Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }
}
