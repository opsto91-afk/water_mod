package org.levimc.zaphre.ui

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.levimc.zaphre.backup.CompleteBackupManager

/** Local profile, no account, no network. User must confirm replacement after authenticated preview. */
@Composable
fun BackupAccountScreen(vm: MainViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agentBusy by vm.agentBusy.collectAsState()
    val bg by vm.bgSnapshot.collectAsState()
    val mcp by org.levimc.zaphre.mcp.LocalMcp.running.collectAsState()
    val loadedModel by org.levimc.zaphre.ai.LocalLlama.loaded.collectAsState()
    val prefs = remember { context.getSharedPreferences("peta_local_account", android.content.Context.MODE_PRIVATE) }
    var name by remember { mutableStateOf(prefs.getString("name", "") ?: "") }
    var userId by remember { mutableStateOf(prefs.getString("id", "") ?: "") }
    var action by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var selectedPass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<CompleteBackupManager.Preview?>(null) }
    var restartMcp by remember { mutableStateOf(false) }
    val main = remember { Handler(Looper.getMainLooper()) }
    val report: (Long) -> Unit = { bytes -> main.post { progress = "Processed ${bytes / 1048576} MiB" } }
    val canRun = !agentBusy && !bg.status.isActive && !mcp && loadedModel == null
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching { org.levimc.zaphre.files.BackupFolder.choose(context, uri) }
            .onSuccess { result = "Folder access granted" }.onFailure { result = "Could not grant folder access: ${it.message}" }
    }

    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val chars = selectedPass.toCharArray(); selectedPass = ""
        if (uri != null) { busy = true; progress = "Preparing backup…"; scope.launch {
            result = try { withContext(Dispatchers.IO) { CompleteBackupManager.export(context, uri, chars, report) } }
                catch (e: Exception) { "Backup failed: ${e.message}. The chosen file may be incomplete." }
            finally { chars.fill('\u0000'); busy = false; progress = "" }
        } } else chars.fill('\u0000')
    }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val chars = selectedPass.toCharArray(); selectedPass = ""
        if (uri != null) { busy = true; progress = "Authenticating and checking backup…"; scope.launch {
            try { preview = withContext(Dispatchers.IO) { CompleteBackupManager.stage(context, uri, chars, report) } }
            catch (e: Exception) { result = "Cannot open backup: ${e.message}. No data changed." }
            finally { chars.fill('\u0000'); busy = false; progress = "" }
        } } else chars.fill('\u0000')
    }
    preview?.let { p ->
        AlertDialog(onDismissRequest = { CompleteBackupManager.discard(context, p.stagePath); preview = null }, title = { Text("Restore preview") }, text = { Column {
                Text(p.detail)
                androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked = restartMcp, onCheckedChange = { restartMcp = it })
                    Text("Start local MCP after restore (new token)")
                }
            } },
            confirmButton = { TextButton(enabled = !busy && canRun, onClick = {
                busy = true; progress = "Restoring…"; preview = null
                scope.launch {
                    var restored = false
                    result = try { withContext(Dispatchers.IO) { CompleteBackupManager.restore(context, p) }.also {
                        restored = true
                        vm.reloadAfterFullRestore()
                        name = prefs.getString("name", "") ?: ""
                        userId = prefs.getString("id", "") ?: ""
                        if (restartMcp) {
                            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, android.content.Intent(context, org.levimc.zaphre.mcp.McpForegroundService::class.java)) }
                        }
                    } }
                    catch (e: Exception) { "Restore failed: ${e.message}" }
                    finally { if (restored) withContext(Dispatchers.IO) { CompleteBackupManager.discard(context, p.stagePath) }; busy = false; progress = "" }
                }
            }) { Text("Confirm restore") } },
            dismissButton = { TextButton(onClick = { CompleteBackupManager.discard(context, p.stagePath); preview = null }) { Text("Cancel") } })
    }
    action?.let { what ->
        AlertDialog(onDismissRequest = { action = null; password = "" }, title = { Text(if (what == "export") "Set backup password" else "Enter backup password") },
            text = { Column { Text("At least 8 characters. Keep this password private; without it the backup cannot be restored.")
                OutlinedTextField(value = password, onValueChange = { password = it }, visualTransformation = PasswordVisualTransformation(), singleLine = true, label = { Text("Password") }) } },
            confirmButton = { TextButton(enabled = password.length >= 8, onClick = {
                selectedPass = password; password = ""; action = null
                if (what == "export") exportPicker.launch("PETA-full-backup.peta") else importPicker.launch(arrayOf("*/*"))
            }) { Text("Choose file") } },
            dismissButton = { TextButton(onClick = { action = null; password = "" }) { Text("Cancel") } })
    }
    AlertDialog(onDismissRequest = { if (!busy && preview == null) onClose() }, title = { Text("Account · Backup & Restore") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
            Text("Local profile only — no login or internet.")
            OutlinedTextField(value = name, onValueChange = { name = it.take(80) }, label = { Text("Name") }, singleLine = true)
            OutlinedTextField(value = userId, onValueChange = { userId = it.take(80) }, label = { Text("Local ID (optional)") }, singleLine = true)
            TextButton(enabled = !busy, onClick = { prefs.edit().putString("name", name.trim()).putString("id", userId.trim()).commit(); result = "Local profile saved" }) { Text("Save profile") }
            Text("Encrypted backup contains app files, chats, API keys, presets and workspace files. Large models/APKs can make it very large. Free storage needed for restore. Folder permissions cannot be transferred and must be selected again. Keep the original app and backup.")
            TextButton(enabled = !busy, onClick = { folderPicker.launch(null) }) { Text("Select folder / re-grant access") }
            Text("Stop agent, BG runner, MCP and unload local model before export/restore. Currently: " + if (canRun) "ready" else "stop active services first")
            TextButton(enabled = !busy && canRun, onClick = { action = "export" }) { Text("Export full backup") }
            TextButton(enabled = !busy && canRun, onClick = { action = "import" }) { Text("Import full backup") }
            if (busy) { CircularProgressIndicator(); Text(progress) }
            if (result.isNotBlank()) Text(result)
        } }, confirmButton = { TextButton(enabled = !busy && preview == null, onClick = onClose) { Text("Close") } })
}
