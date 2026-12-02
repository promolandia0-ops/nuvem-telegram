package br.geracaoai.nuvem.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import br.geracaoai.nuvem.data.Prefs
import br.geracaoai.nuvem.data.*
import br.geracaoai.nuvem.tg.Td
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi

@Composable
fun AuthFrame(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, content: @Composable ColumnScope.() -> Unit) {
    AuroraBackdrop {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(36.dp))
            GlowIcon(icon, Nv.Sky, Nv.Violet, 72.dp)
            Spacer(Modifier.height(20.dp))
            Text("Nuvem", style = MaterialTheme.typography.labelLarge, color = Nv.Sky)
            Spacer(Modifier.height(6.dp))
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
            content()
        }
    }
}

@Composable
fun SetupScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    var id by remember { mutableStateOf(Prefs.apiId.takeIf { it != 0 }?.toString() ?: "") }
    var hash by remember { mutableStateOf(Prefs.apiHash) }
    AuthFrame(Icons.Rounded.Key, "Configurar acesso", "O Telegram exige uma chave própria (gratuita) para apps como este. Leva 2 minutos:") {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("1. Toque em “Abrir my.telegram.org” abaixo.",
                    "2. Digite seu número com +55 e toque em Next.",
                    "3. O código chega no próprio app do Telegram (não por SMS). Cole e entre.",
                    "4. Toque em “API development tools”.",
                    "5. Preencha App title: Nuvem e Short name: nuvem123 (o resto pode ficar vazio; Platform: Android).",
                    "6. Toque em Create application.",
                    "7. Copie o “App api_id” (número) e o “App api_hash” (texto longo) para os campos abaixo.").forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        Spacer(Modifier.height(12.dp))
        FilledTonalButton({ ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps"))) }) {
            Icon(Icons.Rounded.OpenInNew, null); Spacer(Modifier.width(8.dp)); Text("Abrir my.telegram.org") }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(id, { id = it.filter(Char::isDigit) }, label = { Text("api_id") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(hash, { hash = it.trim() }, label = { Text("api_hash") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Text("Seus dados ficam só neste celular. A chave não dá acesso à sua conta sem o código de login.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Button({ Prefs.apiId = id.toIntOrNull() ?: 0; Prefs.apiHash = hash; Td.sendParams(); onDone() },
            enabled = id.isNotBlank() && hash.length >= 20, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Continuar") }
    }
}

@Composable
fun LoginScreen(state: TdApi.AuthorizationState?) {
    val scope = rememberCoroutineScope()
    var input by remember(state) { mutableStateOf(if (state is TdApi.AuthorizationStateWaitPhoneNumber) "+55" else "") }
    var err by remember(state) { mutableStateOf<String?>(null) }
    var busy by remember(state) { mutableStateOf(false) }
    fun go(f: TdApi.Function<*>) { busy = true; err = null; scope.launch { try { Td.send(f) } catch (e: Exception) { err = traduz(e.message) }; busy = false } }
    AnimatedContent(state?.javaClass, transitionSpec = { (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 3 } + fadeOut()) }, label = "auth") { _ ->
        when (state) {
            is TdApi.AuthorizationStateWaitPhoneNumber -> AuthFrame(Icons.Rounded.PhoneAndroid, "Entrar no Telegram", "Use o número da sua conta. Suas fotos ficam guardadas nela.") {
                OutlinedTextField(input, { input = it }, label = { Text("Número com DDD") }, singleLine = true, isError = err != null, supportingText = { err?.let { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Button({ go(TdApi.SetAuthenticationPhoneNumber(input.filter { it.isDigit() || it == '+' }, null)) }, enabled = !busy && input.length > 8, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Enviar código") }
                TextButton({ Prefs.apiId = 0; Prefs.apiHash = ""; go(TdApi.Close()) }) { Text("Trocar api_id/api_hash") }
            }
            is TdApi.AuthorizationStateWaitCode -> AuthFrame(Icons.Rounded.Sms, "Digite o código", "Enviamos um código para o app do Telegram em outro aparelho (ou por SMS).") {
                OutlinedTextField(input, { input = it.filter(Char::isDigit) }, label = { Text("Código") }, singleLine = true, isError = err != null, supportingText = { err?.let { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Button({ go(TdApi.CheckAuthenticationCode(input)) }, enabled = !busy && input.length >= 5, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Entrar") }
            }
            is TdApi.AuthorizationStateWaitPassword -> AuthFrame(Icons.Rounded.Lock, "Verificação em duas etapas", "Digite sua senha do Telegram." + (state.passwordHint.takeIf { it.isNotBlank() }?.let { "\nDica: $it" } ?: "")) {
                OutlinedTextField(input, { input = it }, label = { Text("Senha") }, singleLine = true, isError = err != null, supportingText = { err?.let { Text(it) } },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Button({ go(TdApi.CheckAuthenticationPassword(input)) }, enabled = !busy && input.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Entrar") }
            }
            is TdApi.AuthorizationStateWaitRegistration -> AuthFrame(Icons.Rounded.Info, "Conta não encontrada", "Crie sua conta no app oficial do Telegram primeiro e depois volte aqui.") {}
            is TdApi.AuthorizationStateWaitEmailAddress -> AuthFrame(Icons.Rounded.Email, "E-mail de verificação", "O Telegram pediu um e-mail nesta conta (não é login com o Google).") {
                OutlinedTextField(input, { input = it.trim() }, label = { Text("E-mail") }, singleLine = true, isError = err != null, supportingText = { err?.let { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Button({ go(TdApi.SetAuthenticationEmailAddress(input)) }, enabled = !busy && "@" in input, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Continuar") }
            }
            is TdApi.AuthorizationStateWaitEmailCode -> AuthFrame(Icons.Rounded.Email, "Código do e-mail", "Enviamos um código para ${state.codeInfo?.emailAddressPattern ?: "seu e-mail"}.") {
                OutlinedTextField(input, { input = it.filter(Char::isDigit) }, label = { Text("Código") }, singleLine = true, isError = err != null, supportingText = { err?.let { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Button({ go(TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(input))) }, enabled = !busy && input.length >= 4, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Entrar") }
            }
            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(); Spacer(Modifier.height(12.dp))
                    Text(Prefs.lastError.takeIf { it.isNotBlank() }?.let { "Erro: ${traduz(it)}" } ?: "Conectando ao Telegram…")
                    if (Prefs.lastError.contains("API_ID", true)) TextButton({ Prefs.apiId = 0; Prefs.apiHash = ""; Prefs.lastError = ""; go(TdApi.Close()) }) { Text("Corrigir api_id/api_hash") }
                }
            }
        }
    }
}

fun traduz(m: String?): String {
    if (m == null) return "Erro desconhecido"
    if (isCancelMessage(m)) return "Backup interrompido."
    return when {
        "PHONE_NUMBER_INVALID" in m -> "Número inválido. Use o formato +55 11 99999-9999."
        "PHONE_CODE_INVALID" in m -> "Código incorreto."
        "PHONE_CODE_EXPIRED" in m -> "Código expirou. Volte e peça outro."
        "PASSWORD_HASH_INVALID" in m -> "Senha incorreta."
        "API_ID" in m -> "api_id ou api_hash inválido."
        "EMAIL" in m && "INVALID" in m -> "E-mail inválido."
        "EMAIL" in m && "CODE" in m -> "Código de e-mail incorreto ou expirado."
        "Tempo esgotado" in m -> m
        else -> describeCreateError(Exception(m)).ifBlank { m }
    }
}

@Composable
fun DestinationScreen(onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<Repo.MeuGrupo>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var kind by remember { mutableStateOf(DestKind.effective()) }
    var confirm by remember { mutableStateOf(false) }
    var resend by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(suspend () -> TdApi.Chat)?>(null) }
    var pendingKind by remember { mutableStateOf(DestKind.effective()) }
    val existing = remember { Dest.hasExistingBackup() }
    LaunchedEffect(Unit) { found = try { Repo.meusGrupos() } catch (_: Exception) { emptyList() } }
    fun run(chosen: String, f: suspend () -> TdApi.Chat) {
        busy = true
        scope.launch {
            try {
                Prefs.resendExisting = resend
                Prefs.destKind = chosen
                Repo.useChat(f())
                onDone()
            } catch (e: Exception) { err = traduz(e.message) }
            busy = false
        }
    }
    fun pick(chosen: String, f: suspend () -> TdApi.Chat) {
        if (existing) { pendingKind = chosen; pending = f; confirm = true } else run(chosen, f)
    }
    AuthFrame(Icons.Rounded.CloudQueue, "Onde guardar?", "Escolha o tipo de destino. O padrão é um grupo privado só seu. Se a conta for nova, o Telegram às vezes bloqueia criar grupo ou canal — aí use Mensagens Salvas por enquanto.") {
        Text("Tipo de destino", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        DestKind.all.forEach { k ->
            FilterChip(selected = kind == k, onClick = { kind = k; Prefs.destKind = k }, label = { Text(DestKind.label(k)) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Nv.Sky.copy(0.25f), selectedLabelColor = MaterialTheme.colorScheme.onSurface))
        }
        Spacer(Modifier.height(4.dp))
        Text(DestKind.hint(kind), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        // grupos e canais que você já tem (dono ou admin), com qualquer nome — inclusive o que veio de outra conta
        if (found == null) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Procurando os seus grupos…") }
        if (found?.isNotEmpty() == true) Text("Seus grupos e canais", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        found?.forEach { g -> OutlinedCard({ pick(g.tipo) { g.chat } }, Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            ListItem(headlineContent = { Text("Usar “${g.chat.title}”") },
                supportingContent = { Text(DestKind.label(g.tipo) + if (g.dono) " • você é o dono" else " • você é admin") },
                leadingContent = { Icon(if (g.tipo == DestKind.FORUM) Icons.Rounded.Forum else Icons.Rounded.Folder, null) }) } }
        if (found?.isEmpty() == true) Text("Nenhum grupo seu achado nesta conta. Se acabou de receber um grupo, abra o Telegram uma vez e volte aqui.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(8.dp))
        if (kind == DestKind.SAVED) {
            Button({ pick(DestKind.SAVED) { Repo.savedMessages() } }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (busy) "Abrindo…" else "Usar Mensagens Salvas")
            }
        } else {
            Button({ pick(kind) { Repo.createDestination(kind) } }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (busy) "Criando…" else "Criar ${DestKind.label(kind)} “Nuvem”")
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton({ pick(DestKind.SAVED) { Repo.savedMessages() } }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Usar Mensagens Salvas") }
        }
        err?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(8.dp))
            Text("Se não der pra criar agora, use Mensagens Salvas. Você pode trocar o destino depois em Ajustes.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (confirm) AlertDialog(
        { confirm = false; pending = null },
        title = { Text("Usar este destino?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Os arquivos que já foram enviados (em outro grupo, canal ou nas Mensagens Salvas) não serão reenviados, a menos que você marque a opção abaixo. O app reconhece o arquivo e só sobe o que ainda não está na sua conta.")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { resend = !resend }) {
                    Checkbox(resend, { resend = it })
                    Text("Reenviar também o que já está em outro destino", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { Button({ confirm = false; val f = pending; val k = pendingKind; pending = null; if (f != null) run(k, f) }) { Text("Continuar") } },
        dismissButton = { TextButton({ confirm = false; pending = null }) { Text("Cancelar") } },
    )
}
