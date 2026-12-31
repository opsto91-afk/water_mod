package org.levimc.zaphre.ai

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.levimc.zaphre.mc.ZaphkielConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password-protected portable settings/chat archive. Android URI grants and Keystore keys are not portable. */
object PortableBackup {
    private const val MAX = 16 * 1024 * 1024
    private const val MAX_FILE = 512 * 1024
    private val prefs = listOf("zaphre_ai_settings", "peta_key_labels", "peta_github", "local_llama_options", "web_search")
    private val magic = "PETA-BACKUP-1\n".toByteArray(Charsets.US_ASCII)
    private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, 210_000, 256)
        return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }
    private fun bounded(input: java.io.InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (true) { val n = input.read(buf); if (n < 0) break; require(out.size() + n <= limit) { "Backup exceeds size limit" }; out.write(buf, 0, n) }
        return out.toByteArray()
    }
    fun export(context: Context, uri: Uri, pass: CharArray): String {
        require(pass.size >= 8) { "Password must be at least 8 characters" }
        val root = JSONObject().put("format", "peta-portable-1")
        val prefObj = JSONObject()
        for (name in prefs) {
            val all = JSONObject()
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) ->
                val item = when (v) {
                    is String -> JSONObject().put("t", "s").put("v", v)
                    is Boolean -> JSONObject().put("t", "b").put("v", v)
                    is Int -> JSONObject().put("t", "i").put("v", v)
                    is Long -> JSONObject().put("t", "l").put("v", v)
                    is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                    is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(v.toList()))
                    else -> throw IllegalStateException("Unsupported settings type")
                }
                all.put(k, item)
            }
            prefObj.put(name, all)
        }
        root.put("prefs", prefObj)
        val secrets = JSONObject()
        context.getSharedPreferences("peta_secret_keys", Context.MODE_PRIVATE).all.keys.forEach { provider ->
            // Fail rather than silently export missing encrypted keys.
            secrets.put(provider, JSONArray(ExtraKeyStore.load(context, provider)))
        }
        root.put("secrets", secrets)
        val sessions = JSONArray()
        ChatHistoryStore.listSessions(context).forEach { s -> sessions.put(JSONObject().put("title", s.title).put("updatedAtMs", s.updatedAtMs).put("messages", JSONArray(s.messages.map { it.toJson() }))) }
        root.put("sessions", sessions)
        val workspace = ZaphkielConfig.getWorkspaceDir(context).canonicalFile
        val files = JSONArray(); var total = 0; var skipped = 0
        val allowed = setOf("txt", "json", "md", "c", "h", "cpp", "hpp", "py", "xml", "yaml", "yml", "csv", "ini", "cfg", "log", "js", "kt", "java")
        workspace.walkTopDown().maxDepth(12).onEnter { dir -> dir.canonicalFile == workspace || (dir.canonicalFile.path.startsWith(workspace.path + File.separator) && dir.canonicalFile.path == dir.absoluteFile.path) }.forEach { file ->
            if (file.isFile) {
                val canonical = file.canonicalFile
                val ext = file.extension.lowercase()
                if (!canonical.path.startsWith(workspace.path + File.separator) || ext !in allowed || file.length() > MAX_FILE || total + file.length() > 4 * 1024 * 1024) { skipped++ }
                else {
                    val bytes = file.inputStream().use { bounded(it, MAX_FILE) }; total += bytes.size
                    files.put(JSONObject().put("path", file.relativeTo(workspace).invariantSeparatorsPath).put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)))
                }
            }
        }
        root.put("workspace", files).put("workspaceSkipped", skipped)
        val plain = root.toString().toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX) { "Chats and settings exceed 16 MiB; use chat export separately" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }; val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(pass, salt), GCMParameterSpec(128, iv)); updateAAD(magic) }
        context.contentResolver.openOutputStream(uri, "wt")?.use { out -> out.write(magic); out.write(salt); out.write(iv); out.write(cipher.doFinal(plain)) } ?: error("Cannot write backup")
        return "Backup saved. $skipped workspace files skipped; models, imported APKs and folder permissions are not included."
    }
    fun restore(context: Context, uri: Uri, pass: CharArray): String {
        val bytes = context.contentResolver.openInputStream(uri)?.use { bounded(it, MAX + 1024) } ?: error("Cannot open backup")
        require(bytes.size > magic.size + 44 && bytes.copyOfRange(0, magic.size).contentEquals(magic)) { "Not a PETA portable backup" }
        val salt = bytes.copyOfRange(magic.size, magic.size + 16); val iv = bytes.copyOfRange(magic.size + 16, magic.size + 28)
        val plain = try { Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key(pass, salt), GCMParameterSpec(128, iv)); updateAAD(magic); doFinal(bytes, magic.size + 28, bytes.size - magic.size - 28) } }
            catch (_: Exception) { throw IllegalArgumentException("Wrong password or damaged backup") }
        val root = JSONObject(String(plain, Charsets.UTF_8)); require(root.getString("format") == "peta-portable-1")
        val prefObj = root.getJSONObject("prefs"); val secrets = root.getJSONObject("secrets"); val sessions = root.getJSONArray("sessions"); val files = root.getJSONArray("workspace")
        require(sessions.length() <= 500 && files.length() <= 5000 && secrets.length() <= 100)
        // Validate and stage all entries before changing user data.
        val decoded = (0 until files.length()).map { i ->
            val f = files.getJSONObject(i); val path = f.getString("path")
            require(path.isNotBlank() && !path.startsWith("/") && path.split('/').all { it.isNotBlank() && it != "." && it != ".." } && !path.contains('\\')) { "Invalid workspace path" }
            val data = Base64.decode(f.getString("data"), Base64.NO_WRAP); require(data.size <= MAX_FILE); path to data
        }
        val chats = (0 until sessions.length()).map { i ->
            val o = sessions.getJSONObject(i); val msgs = o.getJSONArray("messages"); require(msgs.length() <= 5000)
            ChatSession(title = o.getString("title").take(160), updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis()), messages = (0 until msgs.length()).map { ChatUiMessage.fromJson(msgs.getJSONObject(it)).copy(id = UUID.randomUUID().toString()) })
        }
        val settings = prefs.associateWith { name ->
            val p = prefObj.optJSONObject(name) ?: JSONObject()
            p.keys().asSequence().associateWith { k ->
                val item = p.getJSONObject(k); when (item.getString("t")) {
                    "s" -> item.getString("v"); "b" -> item.getBoolean("v"); "i" -> item.getInt("v"); "l" -> item.getLong("v"); "f" -> item.getDouble("v").toFloat()
                    "set" -> item.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                    else -> throw IllegalArgumentException("Invalid preference type")
                }
            }
        }
        val keys = secrets.keys().asSequence().associateWith { provider -> secrets.getJSONArray(provider).let { a -> require(a.length() <= 100); (0 until a.length()).map { a.getString(it) } } }
        val target = File(ZaphkielConfig.getWorkspaceDir(context), "restored-${UUID.randomUUID().toString().take(8)}")
        if (decoded.isNotEmpty()) {
            check(target.mkdirs()) { "Cannot create restore folder" }
            decoded.forEach { (path, data) -> val file = File(target, path); file.parentFile?.mkdirs(); file.writeBytes(data) }
        }
        chats.forEach { ChatHistoryStore.saveSession(context, it) }
        settings.forEach { (name, values) ->
            val edit = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
            values.forEach { (k, v) -> when (v) { is String -> edit.putString(k, v); is Boolean -> edit.putBoolean(k, v); is Int -> edit.putInt(k, v); is Long -> edit.putLong(k, v); is Float -> edit.putFloat(k, v); is Set<*> -> edit.putStringSet(k, v.filterIsInstance<String>().toSet()) } }
            check(edit.commit()) { "Could not save settings; restore may be partial" }
        }
        keys.forEach { (provider, values) -> ExtraKeyStore.save(context, provider, values) }
        return "Restored ${chats.size} chat copies and settings. ${decoded.size} files saved under ${target.name}; reselect folder and Minecraft APK. Restart app."
    }
}
