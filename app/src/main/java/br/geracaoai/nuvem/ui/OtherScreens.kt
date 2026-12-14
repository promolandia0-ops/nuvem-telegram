package br.geracaoai.nuvem.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import br.geracaoai.nuvem.work.Backup
import br.geracaoai.nuvem.work.BatteryGuide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun AlbumsScreen(onOpen: (List<CloudItem>, Int) -> Unit) {
    val ver by Db.version.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var albums by remember { mutableStateOf<List<Pair<String, List<CloudItem>>>>(emptyList()) }
    LaunchedEffect(ver) { albums = withContext(Dispatchers.IO) { Db.allCloudMany(Prefs.galleryChats()).groupBy { it.folder }.toList().sortedByDescending { it.second.size } } }
    BackHandler(open != null) { open = null }
    AnimatedContent(open, transitionSpec = { (slideInHorizontally { it / 4 } + fadeIn()) togetherWith fadeOut() }, label = "alb") { o ->
        if (o == null) LazyVerticalGrid(GridCells.Adaptive(160.dp), contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) { Text("Álbuns", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp)) }
            item(span = { GridItemSpan(maxLineSpan) }) { SecretAlbumsEntry(onOpen) }
            items(albums, key = { it.first }) { (name, list) ->
                GlassCard(onClick = { open = name }, radius = 20.dp, padding = 8.dp) {
                    Thumb(list.first(), Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp)))
                    Text(folderLabel(name), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp))
                    Text("${list.size} itens", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
                }
            }
        } else Column {
            Row(verticalAlignment = Alignment.CenterVertically) { IconButton({ open = null }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) }; Text(o, style = MaterialTheme.typography.titleLarge) }
            GalleryScreen(o, onOpen = onOpen)
        }
    }
}

@Composable
fun SwitchRow(title: String, sub: String, v: Boolean, on: (Boolean) -> Unit) =
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(sub) }, trailingContent = { Switch(v, on) }, modifier = Modifier.clickable { on(!v) })


@Composable
fun SettingsLine(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, enabled: Boolean = true, tag: String? = null, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (tag != null) Modifier.testTag(tag) else Modifier).clip(RoundedCornerShape(16.dp)).then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier).padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = Nv.Sky)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SettingsScreen(onLogout: () -> Unit, onBrowseFolder: (String) -> Unit = {}, onBackup: () -> Unit = {}, onAssistidos: () -> Unit = {}, onSpace: () -> Unit = {}, onApps: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val theme by Prefs.theme.collectAsStateWithLifecycle()
    var confirmOut by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var emailPattern by remember { mutableStateOf<String?>(null) }
    var emailDlg by remember { mutableStateOf(false) }
    var emailAddr by remember { mutableStateOf("") }
    var emailCode by remember { mutableStateOf("") }
    var emailInfo by remember { mutableStateOf<TdApi.EmailAddressAuthenticationCodeInfo?>(null) }
    var emailErr by remember { mutableStateOf<String?>(null) }
    var emailBusy by remember { mutableStateOf(false) }
    var destConfirm by remember { mutableStateOf(false) }
    var destResend by remember { mutableStateOf(false) }
    var showFree by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var showAppDiag by remember { mutableStateOf(false) }
    var cacheAsk by remember { mutableStateOf(false) }
    val freeSpace = rememberFreeSpace()
    var checandoUpd by remember { mutableStateOf(false) }
    var mostrarUpd by remember { mutableStateOf(false) }
    if (mostrarUpd) AtualizarDialog { mostrarUpd = false }
    var cacheSize by remember { mutableLongStateOf(-1L) }
    var cacheMsg by remember { mutableStateOf<String?>(null) }
    val appCtx = androidx.compose.ui.platform.LocalContext.current
    val premium by Td.isPremium.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        try {
            val st = Td.send(TdApi.GetPasswordState(), 20_000)
            emailPattern = st.loginEmailAddressPattern.takeIf { it.isNotBlank() }
        } catch (_: Exception) {}
    }
    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 0.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Text("Ajustes", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold) }
        item {
            SectionTitle("Conta")
            GlassCard(padding = 8.dp) {
                SettingsLine(Icons.Rounded.Cloud, "Destino", (Prefs.chatTitle.ifBlank { "—" }) + " • " + DestKind.label(DestKind.effective()) + if (premium) " • Premium (até 4 GB por arquivo)" else " • até 2 GB por arquivo", tag = FeatureTags.SETTINGS_DESTINO) { destConfirm = true; destResend = false }
                SettingsLine(Icons.Rounded.Email, "E-mail de login", if (emailPattern != null) "Cadastrado: $emailPattern. Códigos futuros podem chegar neste e-mail." else "O Telegram não entra com conta Google. Cadastre um e-mail pra receber o código de login.", tag = FeatureTags.SETTINGS_EMAIL, onClick = { emailDlg = true; emailErr = null; emailInfo = null; emailCode = "" })
                SettingsLine(Icons.Rounded.PhoneAndroid, "Sessão neste celular", "Sua conta fica salva aqui. Não precisa colocar o número de novo ao reabrir o app, só se sair da conta ou desinstalar.", tag = FeatureTags.SETTINGS_SESSAO)
            }
        }
        item {
            SectionTitle("Backup e extras")
            GlassCard(padding = 8.dp) {
                SettingsLine(Icons.Rounded.CloudUpload, "Backup", "O que vai pra nuvem, quando, pausar e retomar.", onClick = onBackup)
                SettingsLine(Icons.Rounded.SystemUpdate, "Atualizar app", if (checandoUpd) "Conferindo…" else "Versão ${br.geracaoai.nuvem.BuildConfig.VERSION_NAME} (build ${br.geracaoai.nuvem.BuildConfig.VERSION_CODE - 16}). Toque pra ver se tem nova.") {
                    if (!checandoUpd) { checandoUpd = true; scope.launch {
                        val n = Atualizar.conferir(forcar = true); checandoUpd = false
                        if (n != null) mostrarUpd = true
                        else android.widget.Toast.makeText(appCtx, "Você já está na versão mais nova.", android.widget.Toast.LENGTH_SHORT).show()
                    } }
                }
                SettingsLine(Icons.Rounded.Storage, "Espaço do celular", "O que está ocupando: apps, fotos, vídeos, sistema e os maiores arquivos.", onClick = onSpace)
                SettingsLine(Icons.Rounded.DeleteSweep, "Excluir aplicativos", "Vários de uma vez, do maior pro menor. Continua em segundo plano.", onClick = onApps)
                SettingsLine(Icons.Rounded.OndemandVideo, "Assistidos no Telegram", "Guarda vídeos que você assistiu no app do Telegram.", onClick = onAssistidos)
            }
        }
        item {
            SectionTitle("Aparência")
            GlassCard(padding = 16.dp) {
                Text("Tema", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Sistema", "Claro", "Escuro").forEachIndexed { i, l ->
                        FilterChip(theme == i, { Prefs.setTheme(i) }, { Text(l) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Nv.Sky.copy(0.25f), selectedLabelColor = MaterialTheme.colorScheme.onSurface))
                    }
                }
            }
        }
        item {
            SectionTitle("Nuvem")
            GlassCard(padding = 8.dp) {
                var cleaning by remember { mutableStateOf(false) }
                var cleanMsg by remember { mutableStateOf<String?>(null) }
                SettingsLine(Icons.Rounded.CleaningServices, "Limpar legendas antigas", cleanMsg ?: if (cleaning) "Editando mensagens…" else "Tira o texto enorme das que já subiram e deixa só a hashtag curta", enabled = !cleaning, tag = FeatureTags.SETTINGS_LEGENDAS) {
                    cleaning = true; cleanMsg = null
                    scope.launch {
                        try {
                            val n = Repo.clearOldCaptions()
                            cleanMsg = if (n == 0) "Nenhuma legenda antiga encontrada." else "Limpas $n legendas."
                        } catch (e: Exception) { cleanMsg = traduz(e.message) }
                        cleaning = false
                    }
                }
                SettingsLine(Icons.Rounded.CleaningServices, "Liberar espaço", "Fotos, vídeos e arquivos que já estão na nuvem saem do celular", tag = FeatureTags.SETTINGS_LIBERAR) { freeSpace() }
                Column(Modifier.testTag(FeatureTags.SETTINGS_DUPLICADAS)) { DupCleanRow() }
                SecretSettingsRow()
                SettingsLine(Icons.Rounded.Info, "Diagnóstico de pastas", "Arquivos no disco, no Telegram e arquivos novos") { showDiag = true }
                SettingsLine(Icons.Rounded.Info, "Diagnóstico de erros", "Erros do backup, do Telegram e do MEGA. Copie e mande aqui") { showAppDiag = true }
                SettingsLine(Icons.Rounded.DeleteSweep, "Limpar cache e diagnóstico", "Miniaturas, vídeos já assistidos guardados e o diário de erros. Nada da nuvem é apagado.") { cacheAsk = true }
                SettingsLine(Icons.Rounded.Sync, "Reindexar nuvem", if (syncing) "Sincronizando…" else "Relê todo o canal (útil se apagou algo pelo Telegram)", enabled = !syncing, tag = FeatureTags.SETTINGS_REINDEXAR) {
                    syncing = true; scope.launch { try { Repo.ensureDestination(); Repo.syncIndex(full = true) } catch (e: Exception) { Prefs.lastError = e.message ?: "erro" }; syncing = false }
                }
            }
        }
        item {
            SectionTitle("Sessão")
            GlassCard(padding = 8.dp) {
                SettingsLine(Icons.Rounded.SwapHoriz, "Trocar destino", "Escolher outro grupo, grupo com tópicos, canal ou Mensagens Salvas", tag = FeatureTags.SETTINGS_TROCAR_DESTINO) { destConfirm = true; destResend = false }
                SettingsLine(Icons.AutoMirrored.Rounded.Logout, "Sair / trocar de conta", "Entrar com outro número. Os arquivos continuam no Telegram.", tag = FeatureTags.SETTINGS_SAIR) { confirmOut = true }
            }
        }
        item { Text("Nuvem ${br.geracaoai.nuvem.BuildConfig.VERSION_NAME} • seus arquivos ficam na sua conta do Telegram. Nada passa por servidores de terceiros. Não é possível entrar com conta Google: o Telegram sempre usa um número.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp)) }
    }
    if (showFree) FreeFoldersSheet({ showFree = false }, onOpenFolder = onBrowseFolder)
    if (showDiag) FolderDiagSheet({ showDiag = false })
    if (showAppDiag) AppDiagSheet({ showAppDiag = false })
    if (cacheAsk) {
        LaunchedEffect(Unit) { cacheSize = withContext(Dispatchers.IO) { try { CacheClean.size(appCtx) } catch (_: Exception) { 0L } } }
        AlertDialog({ cacheAsk = false },
            title = { Text("Limpar cache e diagnóstico?") },
            text = { Text((if (cacheSize >= 0) "Vai liberar cerca de ${fmtBytes(cacheSize)}.\n\n" else "Calculando…\n\n") +
                "Sai: miniaturas, vídeos e fotos que o app guardou ao assistir (ele baixa de novo do Telegram quando você abrir) e o diário de erros.\n" +
                "Fica: sua conta, a nuvem inteira e o que já foi enviado.") },
            confirmButton = { Button({
                cacheAsk = false
                scope.launch {
                    val busy = withContext(Dispatchers.IO) { try { br.geracaoai.nuvem.work.Backup.isWorkRunning(appCtx) } catch (_: Exception) { false } }
                    val n = withContext(Dispatchers.IO) { CacheClean.run(appCtx, busy = busy) }
                    cacheMsg = "Pronto: ${fmtBytes(n)} liberados." + if (busy) "\nO backup continua normalmente." else ""
                }
            }) { Text("Limpar") } },
            dismissButton = { TextButton({ cacheAsk = false }) { Text("Cancelar") } })
    }
    cacheMsg?.let { AlertDialog({ cacheMsg = null }, confirmButton = { TextButton({ cacheMsg = null }) { Text("OK") } }, text = { Text(it) }) }
    if (destConfirm) AlertDialog(
        { destConfirm = false },
        title = { Text("Trocar destino?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Os arquivos que já foram enviados (neste ou em outro grupo, canal ou nas Mensagens Salvas) não serão reenviados, a menos que você marque a opção abaixo. O app reconhece o arquivo e só sobe o que ainda não está na sua conta.")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { destResend = !destResend }) {
                    Checkbox(destResend, { destResend = it })
                    Text("Reenviar também o que já está em outro destino", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { Button({ Prefs.resendExisting = destResend; destConfirm = false; Prefs.clearDest(); onLogout() }) { Text("Continuar") } },
        dismissButton = { TextButton({ destConfirm = false }) { Text("Cancelar") } },
    )
    if (emailDlg) AlertDialog({ emailDlg = false }, title = { Text("E-mail de login") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Isso não substitui o número e não é login com o Google. O Telegram pode enviar o código de verificação para este e-mail nas próximas vezes.")
                if (emailInfo == null) {
                    OutlinedTextField(emailAddr, { emailAddr = it.trim() }, label = { Text("E-mail") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                } else {
                    Text("Enviamos um código para ${emailInfo!!.emailAddressPattern}.")
                    OutlinedTextField(emailCode, { emailCode = it.filter(Char::isDigit) }, label = { Text("Código") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                emailErr?.let { Text(traduz(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({
                emailBusy = true; emailErr = null
                scope.launch {
                    try {
                        if (emailInfo == null) {
                            val info = Td.send(TdApi.SetLoginEmailAddress(emailAddr), 30_000)
                            emailInfo = info
                        } else {
                            Td.send(TdApi.CheckLoginEmailAddressCode(TdApi.EmailAddressAuthenticationCode(emailCode)), 30_000)
                            emailPattern = emailAddr
                            emailDlg = false
                        }
                    } catch (e: Exception) { emailErr = e.message }
                    emailBusy = false
                }
            }, enabled = !emailBusy && (if (emailInfo == null) emailAddr.contains("@") else emailCode.length >= 4)) { Text(if (emailInfo == null) "Enviar código" else "Confirmar") }
        },
        dismissButton = { TextButton({ emailDlg = false }) { Text("Cancelar") } })
    if (confirmOut) AlertDialog({ confirmOut = false }, title = { Text("Sair da conta?") }, text = { Text("Seus arquivos continuam no Telegram. Depois você pode entrar com o mesmo número ou com outro. O backup automático para até você entrar de novo.") },
        confirmButton = { Button({ confirmOut = false; scope.launch { try { Td.send(TdApi.LogOut()) } catch (_: Exception) {}; Prefs.clearAccount(); SecretLock.lock(); onLogout() } }) { Text("Sair") } },
        dismissButton = { TextButton({ confirmOut = false }) { Text("Cancelar") } })
}

@Composable
fun AutoFreeRow() {
    var days by remember { mutableIntStateOf(Prefs.autoFreeDays) }
    var confirm by remember { mutableStateOf<Int?>(null) }
    Column {
        Text("Liberar espaço automático", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 16.dp, top = 8.dp))
        Text("Desligado por padrão. Quando ligado, o app sugere apagar do celular o que já está confirmado na nuvem há mais de X dias (o Android ainda pede sua confirmação).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "Desligado", 7 to "7 dias", 30 to "30 dias", 90 to "90 dias").forEach { (d, l) ->
                FilterChip(days == d, { if (d == 0) { days = 0; Prefs.autoFreeDays = 0 } else confirm = d }, { Text(l) })
            }
        }
    }
    confirm?.let { d ->
        AlertDialog({ confirm = null }, title = { Text("Ligar liberação automática?") },
            text = { Text("Depois de $d dias, o que já estiver confirmado na nuvem pode ser apagado deste celular. Nada some do Telegram. O Android ainda pede pra você confirmar a exclusão.") },
            confirmButton = { Button({ Prefs.autoFreeDays = d; days = d; confirm = null }) { Text("Ligar") } },
            dismissButton = { TextButton({ confirm = null }) { Text("Cancelar") } })
    }
}

@Composable
fun SecretSettingsRow() {
    var show by remember { mutableStateOf(false) }
    ListItem(headlineContent = { Text("PIN do canal secreto") },
        supportingContent = { Text(if (SecretLock.hasPin()) "PIN já definido. Toque pra trocar." else "Defina um PIN pra proteger as pastas secretas.") },
        leadingContent = { Icon(Icons.Rounded.Lock, null) },
        modifier = Modifier.clickable { show = true })
    if (show) SecretPinDialog(setup = true, onUnlocked = { show = false }, onDismiss = { show = false })
}


@Composable
fun SecretAlbumsEntry(onOpen: (List<CloudItem>, Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val unlock = rememberUnlockSecret { open = true }
    val ver by Db.version.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<CloudItem>>(emptyList()) }
    LaunchedEffect(ver, open, SecretLock.unlocked) {
        items = if (open && SecretLock.unlocked && Prefs.secretChatId != 0L)
            withContext(Dispatchers.IO) { Db.allCloud(Prefs.secretChatId) } else emptyList()
    }
    if (!open) {
        GlassCard(onClick = { unlock() }, padding = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlowIcon(Icons.Rounded.Lock, Nv.Violet, Nv.SkyDeep, 44.dp); Spacer(Modifier.width(12.dp))
                Column { Text("Álbum secreto", style = MaterialTheme.typography.titleMedium); Text("Pastas protegidas por PIN ou digital", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    } else {
        Column {
            ListItem(headlineContent = { Text("Álbum secreto") }, supportingContent = { Text("${items.size} itens") },
                leadingContent = { Icon(Icons.Rounded.LockOpen, null) },
                trailingContent = { TextButton({ open = false; SecretLock.lock() }) { Text("Bloquear") } })
            if (items.isEmpty()) Text("Nada no secreto ainda. Marque pastas com o cadeado em Backup.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.height(320.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(items.size, key = { items[it].msgId }) { idx ->
                    Thumb(items[idx], Modifier.aspectRatio(1f).clickable { onOpen(items, idx) })
                }
            }
        }
    }
}


@Composable
fun SamsungBatteryCard() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(BatteryGuide.shouldShowCard(ctx)) }
    val life = LocalLifecycleOwner.current
    DisposableEffect(life) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) show = BatteryGuide.shouldShowCard(ctx) }
        life.lifecycle.addObserver(obs)
        onDispose { life.lifecycle.removeObserver(obs) }
    }
    if (!show) return
    GlassCard(padding = 18.dp) {
        Text("Pra o backup não parar no Samsung", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text("O celular costuma matar o backup com a tela desligada. Faz isso uma vez:", style = MaterialTheme.typography.bodyMedium)
        Text("1. Toque em Permitir segundo plano e aceite não otimizar a bateria do Nuvem.")
        Text("2. Vá em Configurações > Bateria > Limites de uso em segundo plano > Apps que nunca suspendem e adicione o Nuvem.")
        Text("3. Nas informações do app, em Bateria, escolha Sem restrições.")
        Text("Deixe as notificações permitidas pra acompanhar o progresso e o backup continuar.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        PillButton("Permitir segundo plano", Icons.Rounded.BatteryChargingFull, { BatteryGuide.openBest(ctx) })
        TextButton({ Prefs2.batteryGuideDismissed = true; show = false }) { Text("Já configurei") }
    }
}


@Composable
fun DupCleanRow() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { br.geracaoai.nuvem.work.Duplicadas.carregar(ctx.applicationContext) } }
    val rodando by br.geracaoai.nuvem.work.Duplicadas.rodando.collectAsStateWithLifecycle()
    val estado by br.geracaoai.nuvem.work.Duplicadas.estado.collectAsStateWithLifecycle()
    val res by br.geracaoai.nuvem.work.Duplicadas.resultado.collectAsStateWithLifecycle()
    // a busca pode ter começado antes (ou pela notificação): confere no WorkManager
    LaunchedEffect(Unit) {
        val ativo = withContext(Dispatchers.IO) {
            runCatching {
                WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(br.geracaoai.nuvem.work.Duplicadas.NOME).get()
                    .any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
            }.getOrDefault(false)
        }
        if (ativo) br.geracaoai.nuvem.work.Duplicadas.rodando.value = true
    }
    val apagando by br.geracaoai.nuvem.work.Duplicadas.apagando.collectAsStateWithLifecycle()
    var confirmar by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val ativo = withContext(Dispatchers.IO) {
            runCatching {
                WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(br.geracaoai.nuvem.work.Duplicadas.NOME_APAGAR).get()
                    .any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
            }.getOrDefault(false)
        }
        if (ativo) br.geracaoai.nuvem.work.Duplicadas.apagando.value = true
    }
    var mostrar by remember { mutableIntStateOf(30) }
    // onde procurar: todo o backup (como sempre) ou um grupo/tópico escolhido (lembra o último)
    var porTopico by remember { mutableStateOf(Prefs.raw.getBoolean("dup_por_topico", false)) }
    var onde by remember { mutableStateOf(br.geracaoai.nuvem.tg.TgTopicos.lembrar(br.geracaoai.nuvem.work.Duplicadas.CHAVE_TOPICO)) }
    var escolhendo by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!porTopico, { porTopico = false; Prefs.raw.edit().putBoolean("dup_por_topico", false).apply() }, { Text("Todo o backup") }, enabled = !rodando && !apagando)
            FilterChip(porTopico, {
                porTopico = true; Prefs.raw.edit().putBoolean("dup_por_topico", true).apply()
                if (onde == null) escolhendo = true
            }, { Text("Escolher grupo e tópico") }, enabled = !rodando && !apagando)
        }
        if (porTopico) {
            Spacer(Modifier.height(6.dp))
            EscolhaTopicoLinha(onde, { escolhendo = true }, enabled = !rodando && !apagando)
        }
        if (escolhendo) EscolherTopicoDialog({ escolhendo = false }) { e ->
            onde = e; br.geracaoai.nuvem.tg.TgTopicos.guardar(br.geracaoai.nuvem.work.Duplicadas.CHAVE_TOPICO, e)
        }
        Spacer(Modifier.height(10.dp))
        res?.onde?.takeIf { it.isNotBlank() && !rodando }?.let {
            Text("Última busca em: $it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(when {
            rodando || apagando -> estado ?: if (apagando) "Apagando…" else "Procurando…"
            estado != null -> estado!!
            res != null -> res!!.texto
            else -> "Acha fotos e vídeos repetidos no Telegram, até os que foram mandados de novo depois de restaurar. Só conta como repetido quando tem certeza: mesmo arquivo, ou mesmo nome, mesma data e mesma imagem. Continua mesmo se você sair do app."
        }, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        if (rodando || apagando) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 10.dp))
        val achou = res
        if (achou != null && achou.sobra > 0 && !rodando && !apagando) {
            Button({ confirmar = true }, Modifier.fillMaxWidth().height(56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935), contentColor = Color.White)) {
                Icon(Icons.Rounded.DeleteSweep, null); Spacer(Modifier.width(10.dp))
                Text("Apagar ${achou.sobra} cópias a mais (${formatSize(achou.bytes)})", fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
        }
        if (apagando) OutlinedButton({ br.geracaoai.nuvem.work.Duplicadas.cancelarApagar(ctx.applicationContext) }, Modifier.fillMaxWidth().padding(bottom = 8.dp)) { Text("Parar de apagar") }
        Button({ br.geracaoai.nuvem.work.Duplicadas.iniciar(ctx.applicationContext, if (porTopico) onde else null) }, Modifier.fillMaxWidth().height(56.dp),
            enabled = !rodando && !apagando && (!porTopico || onde != null)) {
            Icon(Icons.Rounded.ContentCopy, null); Spacer(Modifier.width(10.dp))
            Text(if (rodando) "Procurando…" else if (res != null) "Procurar de novo" else "Procurar duplicadas", fontWeight = FontWeight.SemiBold)
        }
        if (rodando) OutlinedButton({ br.geracaoai.nuvem.work.Duplicadas.cancelar(ctx.applicationContext) }, Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Parar a busca") }
        Spacer(Modifier.height(6.dp))
        Text("Só apaga quando você toca em Apagar e confirma. Fica sempre a cópia mais antiga de cada arquivo; nada é apagado do celular.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (confirmar && achou != null) AlertDialog(
            { confirmar = false },
            title = { Text("Apagar as cópias a mais?") },
            text = { Text((if (achou.onde.isNotBlank()) "Em ${achou.onde}: " else "") + "${achou.sobra} cópias a mais (${formatSize(achou.bytes)}) em ${achou.totalGrupos} arquivos repetidos. " +
                "Fica a cópia mais antiga de cada um. As outras são apagadas do Telegram de vez (não tem lixeira). " +
                "Continua em segundo plano mesmo se você sair do app.") },
            confirmButton = { Button({ confirmar = false; br.geracaoai.nuvem.work.Duplicadas.iniciarApagar(ctx.applicationContext) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935), contentColor = Color.White)) { Text("Apagar") } },
            dismissButton = { TextButton({ confirmar = false }) { Text("Cancelar") } },
        )
        val r = res
        if (r != null && r.grupos.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(if (r.completo) "Repetidos (os que mais ocupam primeiro)" else "Repetidos (prévia, ainda conferindo)",
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            // lista simples (sem LazyColumn): esta tela pode estar dentro de outra que já rola
            r.grupos.take(mostrar).forEach { g ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(g.nome, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${g.tipo} • ${g.copias} cópias (${g.copias - 1} a mais, ${formatSize(g.bytesSobra)}) • em: ${g.pastas.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val faltam = r.totalGrupos - minOf(mostrar, r.grupos.size)
            if (faltam > 0) {
                if (mostrar < r.grupos.size) TextButton({ mostrar += 50 }) { Text("Mostrar mais ($faltam)") }
                else Text("E mais $faltam.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderDiagSheet(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val summary by DiscoverStore.summary.collectAsStateWithLifecycle()
    val scanning by DiscoverStore.scanning.collectAsStateWithLifecycle()
    val access = AllFilesAccess.granted()
    val pickFor = remember { mutableStateOf<String?>(null) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        val b = pickFor.value
        if (uri != null && b != null) {
            FolderAccess.takeTree(ctx, uri, b)
            scope.launch { DiscoverStore.refresh(ctx) }
        }
    }
    LaunchedEffect(Unit) { if (summary == null) DiscoverStore.refresh(ctx) }
    ModalBottomSheet(onClose) {
        Column(Modifier.padding(20.dp).navigationBarsPadding().heightIn(max = 640.dp)) {
            Text("Diagnóstico de pastas", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(if (access) "Acesso a todos os arquivos: ligado." else "Sem acesso total. Pastas com .nomedia ou fora da galeria podem ficar invisíveis.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!access) {
                Spacer(Modifier.height(8.dp))
                Button({ ctx.startActivity(AllFilesAccess.intent(ctx).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }, Modifier.fillMaxWidth()) { Text("Liberar acesso a todos os arquivos") }
            }
            Spacer(Modifier.height(12.dp))
            if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            val list = summary?.folders.orEmpty()
            if (list.isEmpty() && !scanning) Text("Nenhuma pasta de backup selecionada no Início.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (d in list) {
                    GlassCard(radius = 18.dp, padding = 12.dp) {
                        Text(folderLabel(d.folder), fontWeight = FontWeight.SemiBold)
                        if (d.paths.isNotEmpty()) Text(d.paths.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else Text("Caminho não encontrado no disco.", style = MaterialTheme.typography.bodySmall, color = Nv.Rose)
                        Text("No disco: ${d.diskCount} (${fmtBytes(d.diskBytes)}) • no Telegram: ${d.cloudCount} • novos: ${d.newCount} (${fmtBytes(d.newBytes)})", style = MaterialTheme.typography.bodySmall)
                        if (d.hasNomedia) Text("Tem .nomedia (a galeria do Android esconde, o app lê no disco).", style = MaterialTheme.typography.labelSmall)
                        if (d.unreadable > 0) Text("${d.unreadable} sem permissão de leitura.", style = MaterialTheme.typography.labelSmall, color = Nv.Rose)
                        if (d.note.isNotBlank()) Text(d.note, style = MaterialTheme.typography.bodySmall)
                        TextButton({ pickFor.value = d.folder; pick.launch(null) }) { Text("Apontar pasta no disco") }
                    }
                }
            }
            Text("Se a pasta segura for a do Samsung (perfil separado), este app no perfil principal não consegue ler. Use uma pasta normal e aponte ela aqui.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(16.dp))
        }
    }
}
