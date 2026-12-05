package com.skepterforge.skepterlink

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skepterforge.skepterlink.ancs.AncsManager
import com.skepterforge.skepterlink.store.LinkStore
import com.skepterforge.skepterlink.transport.LinkServer
import com.skepterforge.skepterlink.ui.makeQrBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Skepter Link v1 — Android half.
 * Local Wi-Fi + Bluetooth bridge between the OPPO A15s and the iPhone 7.
 * No account, no cloud, no ads, no analytics, no auth, no payments.
 *
 * ANCS spike status: UNTESTED-ON-DEVICE (no BLE device or working emulator
 * on the build VM). The Diagnostics tab is the proof tool for Adan's phone.
 */
class MainActivity : ComponentActivity() {

    private lateinit var store: LinkStore
    private lateinit var server: LinkServer
    private lateinit var ancs: AncsManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LinkStore(applicationContext)
        server = LinkServer(applicationContext, store)
        ancs = AncsManager(applicationContext, store)
        setContent {
            MaterialTheme(colorScheme = darkScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF010D1B)) {
                    LinkApp(store, server, ancs)
                }
            }
        }
    }

    private fun darkScheme() = androidx.compose.material3.darkColorScheme(
        primary = Color(0xFFE8B84B),
        secondary = Color(0xFF0A84FF),
        background = Color(0xFF010D1B),
        surface = Color(0xFF0A1A2E),
        onBackground = Color.White,
        onSurface = Color.White,
    )
}

private enum class Tab { HOME, FILES, CLIPBOARD, LINKS, BATTERY, SMS, ANCS, GUIDES, LIMITS }

@Composable
fun LinkApp(store: LinkStore, server: LinkServer, ancs: AncsManager) {
    var tab by remember { mutableStateOf(Tab.HOME) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var serviceOn by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Skepter Link", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE8B84B))
        Text("OPPO A15s <-> iPhone 7 · local only · no account, no cloud", fontSize = 13.sp, color = Color.LightGray)
        Spacer(Modifier.height(10.dp))

        // Tab row (two rows of buttons)
        val tabs = listOf(
            Tab.HOME to "Home", Tab.FILES to "Files", Tab.CLIPBOARD to "Clipboard",
            Tab.LINKS to "Links & Notes", Tab.BATTERY to "Battery", Tab.SMS to "SMS",
            Tab.ANCS to "ANCS", Tab.GUIDES to "Guides", Tab.LIMITS to "Limits",
        )
        Column {
            tabs.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { (t, label) ->
                        OutlinedButton(
                            onClick = { tab = t },
                            modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                        ) { Text(label, fontSize = 12.sp, color = if (tab == t) Color(0xFFE8B84B) else Color.White) }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            when (tab) {
                Tab.HOME -> HomeTab(store, server, serviceOn, onServiceToggle = { on ->
                    serviceOn = on
                    if (on) {
                        val perms = mutableListOf<String>()
                        if (Build.VERSION.SDK_INT >= 31) {
                            perms += Manifest.permission.BLUETOOTH_ADVERTISE
                            perms += Manifest.permission.BLUETOOTH_CONNECT
                            perms += Manifest.permission.BLUETOOTH_SCAN
                        }
                        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
                        perms += Manifest.permission.ACCESS_FINE_LOCATION
                        val missing = perms.filter {
                            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                        }
                        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
                        LinkService.start(context)
                    } else {
                        LinkService.stop(context)
                    }
                }, onWhitelist = {
                    // ColorOS battery-whitelist flow
                    try {
                        context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        })
                    } catch (_: Exception) {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                })
                Tab.FILES -> FilesTab(context, store, server, scope)
                Tab.CLIPBOARD -> ClipboardTab(context, store, scope)
                Tab.LINKS -> LinksTab(context, store, scope)
                Tab.BATTERY -> BatteryTab(context, store, server, scope)
                Tab.SMS -> SmsTab(store)
                Tab.ANCS -> AncsTab(ancs, store)
                Tab.GUIDES -> GuidesTab()
                Tab.LIMITS -> LimitsTab()
            }
        }
    }
}

// ---------------- Home / pairing ----------------

@Composable
fun HomeTab(store: LinkStore, server: LinkServer, serviceOn: Boolean, onServiceToggle: (Boolean) -> Unit, onWhitelist: () -> Unit) {
    val context = LocalContext.current
    val ip = server.localIp() ?: "not on Wi-Fi yet"
    val qrText = "skepterlink://pair?ip=$ip&port=${LinkServer.PORT}&fp=${store.deviceFingerprint}&pin=${store.pairPin}"
    val qr = remember(qrText) { makeQrBitmap(qrText) }
    Section("Connection") {
        Text("Status: " + if (serviceOn) "RUNNING — server on port ${LinkServer.PORT}, ANCS advertising on" else "STOPPED", fontWeight = FontWeight.Bold)
        Text("This phone's Wi-Fi IP: $ip")
        Text("Pairing PIN: ${store.pairPin}")
        Text("Fingerprint: ${store.deviceFingerprint.take(16)}…")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onServiceToggle(!serviceOn) }) {
                Text(if (serviceOn) "Stop Link" else "Start Link")
            }
            OutlinedButton(onClick = onWhitelist) { Text("Battery whitelist") }
        }
        Text("Battery whitelist: Settings -> Battery -> App battery management -> Skepter Link -> Allow background activity. ColorOS kills the ANCS advertiser without it.", fontSize = 12.sp, color = Color.LightGray)
    }
    Section("Pair the iPhone — scan this QR in the Skepter Link iOS app") {
        if (qr != null) {
            Image(bitmap = qr.asImageBitmap(), contentDescription = "Pairing QR code", modifier = Modifier.size(240.dp))
        } else {
            Text("QR code could not be generated.")
        }
        Text("QR carries: IP $ip, port ${LinkServer.PORT}, fingerprint, PIN ${store.pairPin}.", fontSize = 12.sp)
        Text("No iPhone app yet? Open http://$ip:${LinkServer.PORT}/ in iPhone Safari instead — the PWA fallback (files, links, notes, ring while open).", fontSize = 12.sp, color = Color.LightGray)
    }
    Section("Peer (iPhone)") {
        var peerIp by remember { mutableStateOf(store.peerIp ?: "") }
        var peerPin by remember { mutableStateOf("") }
        OutlinedTextField(value = peerIp, onValueChange = { peerIp = it }, label = { Text("iPhone IP address") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = peerPin, onValueChange = { peerPin = it }, label = { Text("iPhone pairing PIN") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            store.peerIp = peerIp
            Toast.makeText(context, "Peer saved: $peerIp", Toast.LENGTH_SHORT).show()
        }) { Text("Save peer") }
        Text("Peer fingerprint (stored after first pairing): ${store.peerFingerprint?.take(16) ?: "none yet"}…", fontSize = 12.sp)
    }
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0A1A2E))) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color(0xFFE8B84B))
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

// ---------------- Files ----------------

@Composable
fun FilesTab(context: Context, store: LinkStore, server: LinkServer, scope: kotlinx.coroutines.CoroutineScope) {
    var status by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                status = uploadFile(context, store, uri)
            }
        }
    }
    Section("Send a file to the iPhone") {
        Text("Files go over local Wi-Fi to the iPhone app (or its PWA page). Chunked streaming — big videos will not blow the 4 GB RAM.", fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Button(onClick = { picker.launch("*/*") }) { Text("Pick a file to send") }
        if (status.isNotBlank()) Text(status, fontSize = 13.sp)
    }
    Section("Received files") {
        val files = remember(refreshTick) {
            server.receivedDir().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        }
        if (files.isEmpty()) Text("Nothing received yet.")
        files.forEach { f ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${f.name} (${f.length() / 1024} KB)", modifier = Modifier.weight(1f), fontSize = 13.sp)
                OutlinedButton(onClick = {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.fromFile(f), "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try { context.startActivity(Intent.createChooser(intent, "Open ${f.name}")) } catch (_: Exception) {}
                }) { Text("Open", fontSize = 12.sp) }
            }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { refreshTick++ }) { Text("Refresh list") }
    }
}

private suspend fun uploadFile(context: Context, store: LinkStore, uri: Uri): String = withContext(Dispatchers.IO) {
    val peerIp = store.peerIp ?: return@withContext "Set the iPhone IP on the Home tab first."
    val name = queryFileName(context, uri) ?: "file-${System.currentTimeMillis()}"
    return@withContext try {
        val conn = (URL("http://$peerIp:${LinkServer.PORT}/files").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("X-Filename", Uri.encode(name))
            setRequestProperty("X-Skepter-Pin", store.pairPin)
            setChunkedStreamingMode(64 * 1024)
            connectTimeout = 10_000
            readTimeout = 120_000
        }
        context.contentResolver.openInputStream(uri)?.use { input ->
            conn.outputStream.use { out ->
                val buf = ByteArray(64 * 1024)
                var n: Int
                while (input.read(buf).also { n = it } > 0) out.write(buf, 0, n)
            }
        }
        val code = conn.responseCode
        if (code == 200) "Sent: $name" else "Send failed (HTTP $code)"
    } catch (e: Exception) {
        "Send failed: ${e.message}"
    }
}

private fun queryFileName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else null
        }
    } catch (_: Exception) { null }
}

// ---------------- Clipboard ----------------

@Composable
fun ClipboardTab(context: Context, store: LinkStore, scope: kotlinx.coroutines.CoroutineScope) {
    var status by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    Section("Shared clipboard — manual push, text only") {
        Text("Tap to push. There is no auto-sync: iOS only lets an app read the clipboard while it is open in the foreground, so the iPhone side needs a foreground tap every time too.", fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
            text = clip
            if (clip.isBlank()) { status = "Clipboard is empty."; return@Button }
            scope.launch { status = postJson(store, "/clipboard", JSONObject().put("text", clip).toString()) }
        }) { Text("Send clipboard to iPhone") }
        if (status.isNotBlank()) Text(status, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        Text("Last received clipboard:", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Text(store.lastClipboard ?: "(nothing received yet)", fontSize = 13.sp)
        OutlinedButton(onClick = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Skepter Link", store.lastClipboard ?: ""))
            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        }) { Text("Copy received text to my clipboard") }
    }
}

// ---------------- Links & notes ----------------

@Composable
fun LinksTab(context: Context, store: LinkStore, scope: kotlinx.coroutines.CoroutineScope) {
    var url by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    Section("Send a link") {
        OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("https://…") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            scope.launch {
                status = postJson(store, "/link", JSONObject().put("url", url).toString())
                url = ""
            }
        }) { Text("Send link to iPhone") }
        if (status.isNotBlank()) Text(status, fontSize = 13.sp)
    }
    Section("Send a note") {
        OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("Note text") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            scope.launch {
                status = postJson(store, "/note", JSONObject().put("text", note).toString())
                note = ""
            }
        }) { Text("Send note to iPhone") }
    }
    Section("Received links — tap to open") {
        val links = store.links()
        if (links.isEmpty()) Text("Nothing received yet.")
        links.take(20).forEach { entry ->
            val parts = entry.split("|")
            if (parts.size >= 3) {
                val linkUrl = parts[2]
                OutlinedButton(onClick = {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(linkUrl))) } catch (_: Exception) {}
                }, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Text(linkUrl, fontSize = 12.sp)
                }
            }
        }
    }
    Section("Received notes") {
        val notes = store.notes()
        if (notes.isEmpty()) Text("Nothing received yet.")
        notes.take(20).forEach { entry ->
            val text = entry.substringAfter("|", entry)
            Text(text, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp))
        }
    }
}

private suspend fun postJson(store: LinkStore, path: String, body: String): String = withContext(Dispatchers.IO) {
    val peerIp = store.peerIp ?: return@withContext "Set the iPhone IP on the Home tab first."
    return@withContext try {
        val conn = (URL("http://$peerIp:${LinkServer.PORT}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-Skepter-Pin", store.pairPin)
            connectTimeout = 10_000
            readTimeout = 30_000
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code == 200) "Sent." else "Failed (HTTP $code)"
    } catch (e: Exception) {
        "Failed: ${e.message}"
    }
}

// ---------------- Battery ----------------

@Composable
fun BatteryTab(context: Context, store: LinkStore, server: LinkServer, scope: kotlinx.coroutines.CoroutineScope) {
    var peerStatus by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    val own = remember(refreshTick) { server.batteryJson() }
    val ownJson = runCatching { JSONObject(own) }.getOrNull()
    Section("Battery + status dashboard") {
        Text("This phone (OPPO): ${ownJson?.optInt("level", -1)}% ${if (ownJson?.optBoolean("charging") == true) "· charging" else "· not charging"}", fontWeight = FontWeight.Bold)
        val peerLevel = store.peerBattery
        if (peerLevel >= 0) {
            Text("iPhone: $peerLevel% ${if (store.peerBatteryCharging) "· charging" else "· not charging"}")
            val ago = (System.currentTimeMillis() - store.peerLastSeen) / 1000
            Text("Last seen ${ago}s ago — online state is only known while connected.", fontSize = 12.sp, color = Color.LightGray)
        } else {
            Text("iPhone: not reported yet. The iPhone reports its battery when its app is open and connected.")
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { refreshTick++ }) { Text("Refresh mine") }
            OutlinedButton(onClick = {
                scope.launch {
                    peerStatus = fetchPeerBattery(store)
                }
            }) { Text("Ask iPhone") }
            OutlinedButton(onClick = {
                scope.launch {
                    peerStatus = postJson(store, "/ring", "{}")
                }
            }) { Text("Ring iPhone") }
        }
        if (peerStatus.isNotBlank()) Text(peerStatus, fontSize = 13.sp)
        Text("Ring works while the iPhone app (or PWA page) is open on the same Wi-Fi. It cannot wake a sleeping iPhone.", fontSize = 12.sp, color = Color.LightGray)
    }
}

private suspend fun fetchPeerBattery(store: LinkStore): String = withContext(Dispatchers.IO) {
    val peerIp = store.peerIp ?: return@withContext "Set the iPhone IP on the Home tab first."
    return@withContext try {
        val conn = (URL("http://$peerIp:${LinkServer.PORT}/battery").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 10_000
        }
        val body = conn.inputStream.bufferedReader().readText()
        val json = JSONObject(body)
        store.peerBattery = json.optInt("level", -1)
        store.peerBatteryCharging = json.optBoolean("charging", false)
        store.peerLastSeen = System.currentTimeMillis()
        "iPhone battery: ${json.optInt("level", -1)}%"
    } catch (e: Exception) {
        "Could not reach iPhone: ${e.message}"
    }
}

// ---------------- SMS ----------------

@Composable
fun SmsTab(store: LinkStore) {
    Section("SMS forwarding — one-way only") {
        Text("New iPhone SMS arrive here when the iPhone's Shortcuts Message automation posts them to this phone (POST /sms). One-way: you cannot reply as SMS from here, and there is no message history — new messages only. On iOS 15.8.8 the automation may need a tap per message; verify on the device.", fontSize = 12.sp)
        Text("Endpoint: POST http://<this-phone-ip>:${LinkServer.PORT}/sms  with header X-Skepter-Pin: ${store.pairPin} and JSON {\"from\": \"…\", \"body\": \"…\"}", fontSize = 12.sp, color = Color.LightGray)
    }
    Section("Received SMS") {
        val list = store.sms()
        if (list.isEmpty()) Text("No SMS received yet.")
        list.take(30).forEach { entry ->
            val parts = entry.split("|")
            if (parts.size >= 3) {
                Text("From ${parts[1]}: ${parts[2]}", fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp))
            }
        }
    }
}

// ---------------- ANCS diagnostics ----------------

@Composable
fun AncsTab(ancs: AncsManager, store: LinkStore) {
    val status by ancs.status.collectAsState()
    val context = LocalContext.current
    Section("ANCS — iPhone notifications on this phone") {
        Text("UNTESTED-ON-DEVICE: this spike is implemented per the Apple ANCS spec but has never run against a real iPhone. This screen is the proof tool — pair from the iPhone and watch these lines change.", fontSize = 12.sp, color = Color(0xFFE8B84B))
        Spacer(Modifier.height(6.dp))
        Text("Bluetooth on: ${status.bluetoothOn}")
        Text("Multiple advertisement supported: ${status.multipleAdvertisementSupported}")
        Text("Advertiser available: ${status.advertiserAvailable}")
        Text("Advertising: ${status.advertising} (${status.advertiseResult})")
        Text("Bonded iPhone: ${status.bondedIphone ?: "none — pair from iPhone Settings → Bluetooth"}")
        Text("GATT state: ${status.gattState}")
        Text("Subscribed to ANCS: ${status.subscribed}")
        Text("ANCS events received: ${status.eventsReceived}")
        Text("Last event: ${status.lastEvent}")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { ancs.startAdvertising() }) { Text("Start advertising") }
            OutlinedButton(onClick = { ancs.connectToIphone() }) { Text("Connect to iPhone") }
        }
        Spacer(Modifier.height(6.dp))
        Text("Pairing steps: 1) Start Link on the Home tab. 2) On the iPhone: Settings → Bluetooth, find this phone, pair. 3) Tap “Share Notifications” when iOS asks. 4) Come back here and tap “Connect to iPhone”.", fontSize = 12.sp)
        Text("What ANCS can do: title + body + the notification's two actions only (e.g. accept/decline). No reply text, no dismiss, no marking read.", fontSize = 12.sp, color = Color.LightGray)
    }
    Section("ANCS log") {
        val log = store.ancsLog()
        if (log.isEmpty()) Text("No ANCS events logged yet.")
        log.take(30).forEach { Text(it, fontSize = 12.sp) }
    }
}

// ---------------- Guides ----------------

@Composable
fun GuidesTab() {
    Section("Contacts + calendar — DAVx5 + iCloud (settings setup)") {
        Text("This is a settings trick, not an app feature. It syncs your iCloud contacts and calendar into the normal Android apps, two-way.", fontSize = 12.sp)
        Text("1) On the iPhone: appleid.apple.com → Sign-In and Security → App-Specific Passwords → create one called “DAVx5” and copy it.", fontSize = 13.sp)
        Text("2) On this phone: install DAVx5 (from F-Droid or Play). Add account → Login with URL and user name.", fontSize = 13.sp)
        Text("3) Base URL: https://caldav.icloud.com  ·  User name: your Apple ID email  ·  Password: the app-specific password from step 1.", fontSize = 13.sp)
        Text("4) In DAVx5, enable CardDAV (contacts) and CalDAV (calendar). Your iCloud contacts and calendar now appear in the Android Contacts and Calendar apps.", fontSize = 13.sp)
        Text("Warning: this is two-way — edits on Android write back to iCloud.", fontSize = 12.sp, color = Color(0xFFE8B84B))
    }
    Section("SMS forwarding — iPhone Shortcuts setup") {
        Text("On the iPhone, in Shortcuts → Automation → + → Personal Automation → Message → When I receive a message from Anyone → Add Action → Get Contents of URL:", fontSize = 13.sp)
        Text("URL: http://<this-phone-IP>:${LinkServer.PORT}/sms  ·  Method: POST  ·  Headers: X-Skepter-Pin: <PIN from the Home tab>  ·  Body (JSON): {\"from\": \"<sender>\", \"body\": \"<message text>\"} — use the Message shortcut inputs for sender and text.", fontSize = 13.sp)
        Text("Turn off “Ask Before Running” if iOS offers it. On iOS 15.8.8 the automation may still need a tap per message — that is an iOS limit, not a bug in this app.", fontSize = 12.sp, color = Color.LightGray)
    }
}

// ---------------- Limitations ----------------

@Composable
fun LimitsTab() {
    Section("What Skepter Link CANNOT do — stated plainly") {
        val items = listOf(
            "Send or read iPhone SMS / iMessage from this phone — no public API exists; Text Message Forwarding only works to Apple devices.",
            "Reply to iPhone messages (SMS, iMessage, WhatsApp) from this phone — no reply channel exists anywhere in ANCS or iOS.",
            "See iPhone notifications from an app on the iPhone itself — only ANCS over Bluetooth (this app) can bring them here.",
            "OPPO notifications on the iPhone over local Wi-Fi/Bluetooth — no local mechanism exists; it would need a cloud relay + Apple push, which this app does not have.",
            "Control iPhone settings, toggle its Wi-Fi/Bluetooth, or remote-control its screen.",
            "Screen mirroring OPPO → iPhone — iOS has no AirPlay-receiver API for third-party apps.",
            "Unlock one phone from the other.",
            "AirDrop with the iPhone — AirDrop is Apple-proprietary; LocalSend-style transfer is the replacement.",
            "iPhone call audio on this phone — would need a hidden system Bluetooth role a normal app cannot use.",
            "Clipboard auto-sync — iOS only allows clipboard access while the app is open in the foreground, on both sides it is a manual tap.",
            "PWA fallback limits: no notifications, no battery reporting, nothing in the background, ring only while the page is open.",
        )
        items.forEach { Text("• $it", fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp)) }
    }
    Section("About") {
        Text("Skepter Link v1.0 · com.skepterforge.skepterlink · Local Wi-Fi (port ${LinkServer.PORT}) + Bluetooth LE ANCS · No account, no cloud, no ads, no analytics, no auth, no payments.", fontSize = 12.sp)
    }
}
