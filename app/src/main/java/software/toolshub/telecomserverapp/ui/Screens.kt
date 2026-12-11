package software.toolshub.telecomserverapp.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import software.toolshub.telecomserverapp.BuildConfig
import software.toolshub.telecomserverapp.agent.AgentState
import software.toolshub.telecomserverapp.agent.SocketStatus
import software.toolshub.telecomserverapp.data.DeviceInfo
import software.toolshub.telecomserverapp.sim.SimReader
import software.toolshub.telecomserverapp.ui.theme.Bad
import software.toolshub.telecomserverapp.ui.theme.Ok
import software.toolshub.telecomserverapp.ui.theme.Warn

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: MainViewModel) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Telecom Server") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        },
    ) { inner ->
        Box(Modifier.padding(inner).fillMaxSize().imePadding()) {
            when (val screen = vm.screen) {
                Screen.Loading -> Centered { CircularProgressIndicator() }
                Screen.SignIn -> SignInScreen(vm)
                is Screen.Waiting -> WaitingScreen(vm, screen)
                Screen.Register -> RegisterScreen(vm)
                Screen.PhonePending -> PhonePendingScreen(vm)
                Screen.Home -> HomeScreen(vm)
            }
        }
    }
}

// ── Sign in ───────────────────────────────────────────────────────────

@Composable
private fun SignInScreen(vm: MainViewModel) {
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let(vm::onQrScanned)
    }
    var server by rememberSaveable { mutableStateOf(vm.server ?: "http://") }
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Page {
        Text("Connect this phone", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Admin panel → Phones → Pair phone (QR), then scan the code here.",
            color = MaterialTheme.colorScheme.secondary,
        )
        Button(
            onClick = {
                scan.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt("Scan the QR from Admin → Phones")
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Scan QR code") }

        ErrorText(vm.message)

        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Text("Or sign in with email", style = MaterialTheme.typography.titleMedium)

        OutlinedTextField(
            value = server, onValueChange = { server = it },
            label = { Text("Server") }, placeholder = { Text("http://192.168.0.104:8000") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = email, onValueChange = { email = it },
            label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it },
            label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        OutlinedButton(
            onClick = { vm.login(server, email, password) },
            enabled = !vm.busy && email.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (vm.busy) "Signing in…" else "Sign in") }

        Text(
            "Phone: ${DeviceInfo.defaultNickname()} · app ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}

@Composable
private fun WaitingScreen(vm: MainViewModel, screen: Screen.Waiting) {
    Page {
        Spacer(Modifier.height(32.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            Spacer(Modifier.width(16.dp))
            Text(screen.title, style = MaterialTheme.typography.titleLarge)
        }
        Text(screen.detail, color = MaterialTheme.colorScheme.secondary)
        screen.retry?.let { retry ->
            Button(onClick = retry, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Check now") }
        }
        OutlinedButton(onClick = vm::cancelWaiting, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
    }
}

// ── Phone ─────────────────────────────────────────────────────────────

@Composable
private fun RegisterScreen(vm: MainViewModel) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(SimReader.hasPermission(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = SimReader.hasPermission(context)
        vm.loadSims()
    }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(SimReader.permissions) }

    var nickname by rememberSaveable { mutableStateOf(DeviceInfo.defaultNickname()) }
    val numbers = remember { mutableStateMapOf<Int, String>() }

    Page {
        Text("Register this phone", style = MaterialTheme.typography.headlineSmall)
        vm.userName?.let { Text("Signed in as $it", color = MaterialTheme.colorScheme.secondary) }

        OutlinedTextField(
            value = nickname, onValueChange = { nickname = it.take(60) },
            label = { Text("Phone name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )

        Text("SIMs", style = MaterialTheme.typography.titleMedium)
        when {
            !allowed -> {
                Text("Allow phone access so the app can see the SIM slots.", color = MaterialTheme.colorScheme.secondary)
                OutlinedButton(onClick = { ask.launch(SimReader.permissions) }) { Text("Allow SIM access") }
            }
            vm.sims.isEmpty() -> Text("No SIM found in this phone.", color = Warn)
            else -> vm.sims.forEach { sim ->
                OutlinedTextField(
                    value = numbers[sim.slot] ?: sim.number.orEmpty(),
                    onValueChange = { numbers[sim.slot] = it.filter { c -> c.isDigit() || c == '+' }.take(20) },
                    label = { Text("SIM ${sim.slot}${sim.carrier?.let { " · $it" } ?: ""} — number") },
                    placeholder = { Text("01XXXXXXXXX") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                )
            }
        }
        Text(
            "Android often doesn't know the SIM number: type it. The admin checks it before approving.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary,
        )

        ErrorText(vm.message)
        Button(
            onClick = { vm.register(nickname, numbers.toMap()) },
            enabled = !vm.busy,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(if (vm.busy) "Sending…" else "Register phone") }
        TextButton(onClick = vm::logout) { Text("Sign out") }
    }
}

@Composable
private fun PhonePendingScreen(vm: MainViewModel) {
    val phone = vm.phone
    Page {
        Text(phone?.nickname ?: "This phone", style = MaterialTheme.typography.headlineSmall)
        when (phone?.status) {
            "rejected" -> StatusLine(Bad, "Rejected by the admin")
            "disabled" -> StatusLine(Bad, "Disabled by the admin")
            else -> StatusLine(Warn, "Waiting for the admin to approve")
        }
        phone?.note?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        Text(
            "Admin panel → Phones → open this phone → Approve. This screen checks every 10 seconds.",
            color = MaterialTheme.colorScheme.secondary,
        )
        phone?.sims?.forEach { SimCard(it) }
        ErrorText(vm.message)
        Button(onClick = vm::refresh, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Check now") }
        TextButton(onClick = vm::logout) { Text("Sign out") }
    }
}

@Composable
private fun HomeScreen(vm: MainViewModel) {
    val socket by AgentState.socket.collectAsState()
    val note by AgentState.socketNote.collectAsState()
    val paused by AgentState.paused.collectAsState()
    val log by AgentState.log.collectAsState()
    val phone = vm.phone

    Page {
        Text(phone?.nickname ?: "This phone", style = MaterialTheme.typography.headlineSmall)
        vm.userName?.let { Text("Signed in as $it · ${vm.server ?: ""}", color = MaterialTheme.colorScheme.secondary, fontSize = 13.sp) }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusLine(
                    when (socket) {
                        SocketStatus.CONNECTED -> Ok
                        SocketStatus.CONNECTING -> Warn
                        else -> Bad
                    },
                    socket.label,
                )
                note?.let { Text(it, color = MaterialTheme.colorScheme.secondary, fontSize = 13.sp) }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Pause jobs", fontWeight = FontWeight.Medium)
                        Text(
                            if (paused) "The server sends this phone no new jobs" else "This phone takes jobs",
                            color = MaterialTheme.colorScheme.secondary, fontSize = 13.sp,
                        )
                    }
                    Switch(checked = paused, onCheckedChange = vm::setPaused)
                }
            }
        }

        if (!phone?.sims.isNullOrEmpty()) {
            Text("SIMs", style = MaterialTheme.typography.titleMedium)
            phone?.sims?.forEach { SimCard(it) }
        }

        ErrorText(vm.message)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::reconnect) { Text("Reconnect") }
            OutlinedButton(onClick = vm::refresh, enabled = !vm.busy) { Text("Refresh") }
            TextButton(onClick = vm::logout) { Text("Sign out") }
        }

        Text("Activity", style = MaterialTheme.typography.titleMedium)
        if (log.isEmpty()) {
            Text("Nothing yet.", color = MaterialTheme.colorScheme.secondary)
        } else {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    log.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                }
            }
        }
    }
}

// ── Pieces ────────────────────────────────────────────────────────────

@Composable
private fun SimCard(sim: SimRow) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("SIM ${sim.slot} · ${sim.registered ?: sim.reported ?: "no number"}", fontWeight = FontWeight.Medium)
            Text(
                listOfNotNull(sim.matchLabel, if (sim.usable) "ready for jobs" else "not usable yet").joinToString(" · "),
                color = if (sim.usable) Ok else MaterialTheme.colorScheme.secondary,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun StatusLine(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(text, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ErrorText(message: String?) {
    if (!message.isNullOrBlank()) Text(message, color = Bad)
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
}
