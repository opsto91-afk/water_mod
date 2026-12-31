package org.levimc.zaphre.backup

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.levimc.zaphre.ai.ExtraKeyStore
import org.levimc.zaphre.mc.ZaphkielConfig
import java.io.*
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Offline encrypted streaming archive. Staging is private to this app, and never imported before authentication. */
object CompleteBackupManager {
    private val magic = "PETA-FULL-2\n".toByteArray(Charsets.US_ASCII)
    private const val CHUNK = 1024 * 1024
    private const val MAX_ENTRY_COUNT = 50000
    private const val MAX_RESTORE_BYTES = 40L * 1024 * 1024 * 1024
    private fun key(pass: CharArray, salt: ByteArray): SecretKeySpec {
        require(pass.size >= 8) { "Password must contain at least 8 characters" }
        val spec = PBEKeySpec(pass, salt, 210_000, 256)
        return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }
    private fun cipher(mode: Int, key: SecretKeySpec, prefix: ByteArray, index: Int, length: Int): Cipher {
        val iv = java.nio.ByteBuffer.allocate(12).put(prefix).putInt(index).array()
        val aad = java.nio.ByteBuffer.allocate(magic.size + 8).put(magic).putInt(index).putInt(length).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)); updateAAD(aad) }
    }
    private class EncryptedOutput(val sink: DataOutputStream, val key: SecretKeySpec, val nonce: ByteArray, val report: (Long) -> Unit) : OutputStream() {
        private val buffer = ByteArray(CHUNK); private var used = 0; private var index = 0; private var total = 0L; private var finished = false
        override fun write(b: Int) { buffer[used++] = b.toByte(); if (used == CHUNK) flushChunk() }
        override fun write(b: ByteArray, off: Int, len: Int) { var p = off; var n = len; while (n > 0) { val x = minOf(n, CHUNK-used); System.arraycopy(b,p,buffer,used,x); p += x; used += x; n -= x; if (used == CHUNK) flushChunk() } }
        private fun emit(length: Int) {
            check(index >= 0) { "Archive too large" }
            sink.writeInt(length); sink.write(cipher(Cipher.ENCRYPT_MODE, key, nonce, index, length).doFinal(buffer,0,length)); index++
        }
        private fun flushChunk() { if (used > 0) { emit(used); total += used; report(total); used = 0 } }
        override fun close() { if (!finished) { flushChunk(); emit(0); sink.flush(); finished = true; sink.close() } }
    }
    private fun decrypt(input: DataInputStream, dest: File, password: CharArray, report: (Long) -> Unit) {
        val actual = ByteArray(magic.size); input.readFully(actual); require(actual.contentEquals(magic)) { "Not a full backup; for older PETA encrypted backups use Restore data in the Chat menu, or Import chats for JSON" }
        val salt = ByteArray(16); val nonce = ByteArray(8); input.readFully(salt); input.readFully(nonce)
        val key = key(password, salt); var idx = 0; var total = 0L
        dest.outputStream().buffered().use { out ->
            while (true) {
                val n = input.readInt(); require(n in 0..CHUNK && idx >= 0) { "Invalid backup chunk" }
                val ct = ByteArray(n + 16); input.readFully(ct)
                val plain = try { cipher(Cipher.DECRYPT_MODE, key, nonce, idx, n).doFinal(ct) } catch (_: Exception) { throw IllegalArgumentException("Wrong password or damaged backup") }
                idx++; if (n == 0) { require(input.read() == -1) { "Extra data after backup" }; break }
                total += n; require(total <= MAX_RESTORE_BYTES) { "Backup too large" }; out.write(plain); report(total)
            }
        }
    }
    private fun prefValue(value: Any?): JSONObject = when (value) {
        is String -> JSONObject().put("t", "s").put("v", value)
        is Int -> JSONObject().put("t", "i").put("v", value)
        is Long -> JSONObject().put("t", "l").put("v", value)
        is Float -> JSONObject().put("t", "f").put("v", value.toDouble())
        is Boolean -> JSONObject().put("t", "b").put("v", value)
        is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(value.toList()))
        else -> throw IOException("Unsupported preferences type")
    }
    private fun snapshotSettings(context: Context): JSONObject {
        val prefsObj = JSONObject(); val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        dir.listFiles().orEmpty().filter { it.name.endsWith(".xml") }.forEach { f ->
            val name = f.name.removeSuffix(".xml")
            if (name == "peta_secret_keys" || name == "peta_backup_folder" || name == "peta_agent_control" || name == "zaphre_workspace_prefs") return@forEach
            val json = JSONObject(); context.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k,v) -> json.put(k, prefValue(v)) }; prefsObj.put(name, json)
        }
        val secrets = JSONObject()
        context.getSharedPreferences("peta_secret_keys", Context.MODE_PRIVATE).all.keys.forEach { secrets.put(it, JSONArray(ExtraKeyStore.load(context, it))) }
        val folder = context.getSharedPreferences("peta_backup_folder", Context.MODE_PRIVATE).getString("tree", "") ?: ""
        return JSONObject().put("format", 2).put("createdAt", System.currentTimeMillis()).put("sourcePackage", context.packageName)
            .put("prefs", prefsObj).put("secrets", secrets).put("selectedFolderHint", folder)
            .put("workspaceMode", ZaphkielConfig.getWorkspaceMode(context).name)
    }
    fun export(context: Context, uri: Uri, pass: CharArray, report: (Long) -> Unit): String {
        val settings = snapshotSettings(context).toString().toByteArray(Charsets.UTF_8)
        require(settings.size <= 8 * 1024 * 1024) { "Settings exceed 8 MiB" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }; val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val secret = key(pass, salt)
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot write selected file")
        var count = 0
        out.use { raw ->
            val sink = DataOutputStream(raw.buffered()); sink.write(magic); sink.write(salt); sink.write(nonce)
            ZipOutputStream(EncryptedOutput(sink, secret, nonce, report)).use { zip ->
                zip.setLevel(1); zip.putNextEntry(ZipEntry("metadata/settings.json")); zip.write(settings); zip.closeEntry()
                fun addTree(base: File, prefix: String) {
                    if (!base.isDirectory) return
                    val root = base.canonicalFile
                    base.walkTopDown().maxDepth(64).onEnter {
                            require(it.canonicalFile == root || (it.canonicalFile.path.startsWith(root.path + File.separator) && it.canonicalFile.path == it.absoluteFile.path)) { "Symbolic-link directories are not supported: ${it.name}" }
                            require(it.relativeTo(base).invariantSeparatorsPath.split('/').size < 64 || it.listFiles().isNullOrEmpty()) { "Folder depth exceeds backup limit" }
                            true
                        }
                        .onFail { file, error -> throw IOException("Cannot read ${file.name}", error) }.forEach { file ->
                        if (file.isDirectory && file != base) {
                            require(++count <= MAX_ENTRY_COUNT) { "Too many entries" }
                            zip.putNextEntry(ZipEntry("$prefix/${file.relativeTo(base).invariantSeparatorsPath}/")); zip.closeEntry()
                        } else if (file.isFile) {
                            val c = file.canonicalFile
                            if (c.path != file.absoluteFile.path || !c.path.startsWith(root.path + File.separator)) throw IOException("Refusing symbolic link: ${file.name}")
                            val name = "$prefix/${file.relativeTo(base).invariantSeparatorsPath}"
                            require(++count <= MAX_ENTRY_COUNT) { "Too many files" }
                            val beforeSize = file.length(); val beforeTime = file.lastModified()
                            zip.putNextEntry(ZipEntry(name)); val copied = file.inputStream().buffered().use { it.copyTo(zip, 128 * 1024) }; zip.closeEntry()
                            if (copied != beforeSize || file.length() != beforeSize || file.lastModified() != beforeTime) throw IOException("File changed during backup: ${file.name}; stop active jobs and retry")
                        }
                    }
                }
                addTree(context.filesDir, "files")
                addTree(ZaphkielConfig.getWorkspaceDir(context), "workspace")
                // No databases exist in current PETA; future SQLite databases need a consistent snapshot API.
            }
        }
        return "Encrypted backup saved at: $uri. $count entries. Folder permissions must be re-granted on the new app."
    }
    data class Preview(val stagePath: String, val detail: String)
    fun stage(context: Context, uri: Uri, pass: CharArray, report: (Long) -> Unit): Preview {
        val dir = File(context.cacheDir, "peta-restore-${UUID.randomUUID()}"); check(dir.mkdirs())
        try {
            val zipFile = File(dir, "authenticated.zip")
            context.contentResolver.openInputStream(uri)?.buffered()?.use { decrypt(DataInputStream(it), zipFile, pass, report) } ?: throw IOException("Cannot open backup")
            var meta: JSONObject? = null; var count = 0; var chats = 0; var size = 0L; val seen = HashSet<String>()
            ZipFile(zipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement(); require(++count <= MAX_ENTRY_COUNT) { "Too many archive entries" }
                    val path = e.name.removeSuffix("/")
                    require(path.length <= 1024 && !path.startsWith('/') && !path.contains('\\') && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." } && seen.add(path)) { "Invalid archive path" }
                    require(path == "metadata/settings.json" || path.startsWith("files/") || path.startsWith("workspace/")) { "Unknown archive entry" }
                    if (!e.isDirectory && path.startsWith("files/chat_sessions/") && path.endsWith(".json")) chats++
                    require(e.size in 0..MAX_RESTORE_BYTES && size + e.size <= MAX_RESTORE_BYTES) { "Archive too large" }; size += e.size
                    if (path == "metadata/settings.json") {
                        require(!e.isDirectory && e.size <= 8 * 1024 * 1024)
                        val data = zip.getInputStream(e).use { it.readBytes() }; require(data.size.toLong() == e.size)
                        val crc = java.util.zip.CRC32().apply { update(data) }; require(crc.value == e.crc) { "Damaged metadata" }
                        meta = JSONObject(String(data, Charsets.UTF_8))
                    }
                    else if (e.isDirectory) { check(File(dir, "data/$path").mkdirs() || File(dir, "data/$path").isDirectory) }
                    else {
                        val f = File(dir, "data/$path"); check(f.canonicalPath.startsWith(File(dir, "data").canonicalPath + File.separator)); f.parentFile?.mkdirs()
                        zip.getInputStream(e).use { src -> f.outputStream().buffered().use { dst ->
                            val buf = ByteArray(128 * 1024); var n = 0L; val crc = java.util.zip.CRC32()
                            while (true) { val r = src.read(buf); if (r < 0) break; n += r; require(n <= e.size) { "Entry exceeds declared size" }; crc.update(buf, 0, r); dst.write(buf, 0, r) }
                            require(n == e.size && crc.value == e.crc) { "Incomplete or damaged entry" }
                        } }
                    }
                }
            }
            val metadata = meta ?: throw IOException("Backup metadata missing"); require(metadata.optInt("format") == 2) { "Unsupported backup version" }
            val settings = metadata.getJSONObject("prefs"); val secretValues = metadata.getJSONObject("secrets")
            val names = settings.keys()
            while (names.hasNext()) {
                val name = names.next(); require(name.matches(Regex("[A-Za-z0-9_.-]{1,120}")) && name !in setOf("peta_secret_keys", "peta_backup_folder", "peta_agent_control", "zaphre_workspace_prefs")) { "Invalid settings" }
                val entries = settings.getJSONObject(name); val keys = entries.keys()
                while (keys.hasNext()) {
                    val entry = entries.getJSONObject(keys.next()); val value = entry.get("v")
                    when (entry.getString("t")) {
                        "s" -> require(value is String); "b" -> require(value is Boolean); "i", "l", "f" -> require(value is Number)
                        "set" -> { val a = entry.getJSONArray("v"); for (i in 0 until a.length()) require(a.get(i) is String) }
                        else -> throw IOException("Unsupported settings value")
                    }
                }
            }
            val secretNames = secretValues.keys(); while (secretNames.hasNext()) { val name = secretNames.next(); require(name.length <= 200); val a = secretValues.getJSONArray(name); require(a.length() <= 100); for (i in 0 until a.length()) require(a.get(i) is String) }
            File(dir, "settings.json").writeText(metadata.toString())
            zipFile.delete()
            val detail = "Source: ${metadata.optString("sourcePackage")}\nEntries: ${count - 1} · chats: $chats\nSaved API profiles and keys: ${secretValues.length()} encrypted key groups plus primary keys in settings\nUnpacked size: ${size / 1048576} MiB\nSaved folder: ${metadata.optString("selectedFolderHint").ifBlank { "none" }}\n\nRestore replaces matching app settings and files. Folder permissions must be granted again. MCP is not started automatically."
            return Preview(dir.absolutePath, detail)
        } catch (e: Exception) { dir.deleteRecursively(); throw e }
    }
    fun discard(context: Context, path: String) {
        val f = File(path); if (f.parentFile?.canonicalFile == context.cacheDir.canonicalFile && f.name.startsWith("peta-restore-")) f.deleteRecursively()
    }
    private fun applyPrefs(context: Context, all: JSONObject, clear: Boolean = false) {
        val names = all.keys()
        while (names.hasNext()) {
            val name = names.next(); require(name.matches(Regex("[A-Za-z0-9_.-]{1,120}")) && name !in setOf("peta_secret_keys", "peta_backup_folder", "peta_agent_control", "zaphre_workspace_prefs"))
            val obj = all.getJSONObject(name); val edit = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit(); if (clear) edit.clear(); val entries = obj.keys()
            while (entries.hasNext()) {
                val k = entries.next(); val v = obj.getJSONObject(k)
                when (v.getString("t")) {
                    "s" -> edit.putString(k, v.getString("v")); "i" -> edit.putInt(k, v.getInt("v")); "l" -> edit.putLong(k, v.getLong("v")); "f" -> edit.putFloat(k, v.getDouble("v").toFloat()); "b" -> edit.putBoolean(k, v.getBoolean("v"))
                    "set" -> { val a = v.getJSONArray("v"); edit.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
                    else -> throw IOException("Unsupported settings type")
                }
            }
            check(edit.commit()) { "Failed to write preferences" }
        }
    }
    fun restore(context: Context, preview: Preview): String {
        val dir = File(preview.stagePath)
        require(dir.parentFile?.canonicalFile == context.cacheDir.canonicalFile && dir.name.startsWith("peta-restore-") && dir.isDirectory) { "Restore preview expired" }
        val metadata = JSONObject(File(dir, "settings.json").readText())
        val oldSettings = snapshotSettings(context)
        val rollback = File(dir, "rollback"); val changes = mutableListOf<Pair<File,File?>>()
        val createdDirs = mutableListOf<File>()
        val workspace = ZaphkielConfig.getWorkspaceDir(context).canonicalFile
        try {
            fun applyFiles(prefix: String, destRoot: File) {
                val source = File(dir, "data/$prefix"); if (!source.exists()) return
                source.walkTopDown().filter { it != source }.forEach { f ->
                    val rel = f.relativeTo(source).invariantSeparatorsPath; val dest = File(destRoot, rel)
                    require(dest.canonicalPath.startsWith(destRoot.canonicalPath + File.separator)) { "Destination escapes folder" }
                    if (f.isDirectory) {
                        if (!dest.exists()) { check(dest.mkdirs()) { "Cannot create directory" }; createdDirs.add(dest) }
                        else require(dest.isDirectory) { "A file blocks directory restore" }
                        return@forEach
                    }
                    val prev = if (dest.exists()) File(rollback, "$prefix/$rel").also { it.parentFile?.mkdirs(); dest.copyTo(it, overwrite = false) } else null
                    changes.add(dest to prev); dest.parentFile?.mkdirs()
                    val temp = File(dest.parentFile, ".peta-${UUID.randomUUID()}.tmp")
                    try { f.copyTo(temp); if (!temp.renameTo(dest)) throw IOException("Could not replace ${dest.name}"); if (dest.extension.equals("so", true) || dest.extension.equals("apk", true)) check(dest.setReadOnly()) { "Cannot secure ${dest.name}" } } finally { temp.delete() }
                }
            }
            applyFiles("files", context.filesDir); applyFiles("workspace", workspace)
            applyPrefs(context, metadata.getJSONObject("prefs"), clear = true)
            val secrets = metadata.getJSONObject("secrets"); val keys = secrets.keys()
            while (keys.hasNext()) { val k = keys.next(); val a = secrets.getJSONArray(k); require(a.length() <= 100); ExtraKeyStore.save(context, k, (0 until a.length()).map { a.getString(it) }) }
            return "Restored. Re-select the saved folder to grant permission again; restart PETA and start MCP manually."
        } catch (e: Exception) {
            var rollbackError = false
            changes.asReversed().forEach { (dest, prev) -> runCatching { if (prev != null) prev.copyTo(dest, overwrite = true) else if (dest.exists()) check(dest.delete()) }.onFailure { rollbackError = true } }
            createdDirs.asReversed().forEach { dir -> if (dir.exists() && !dir.delete()) rollbackError = true }
            runCatching {
                val affected = metadata.getJSONObject("prefs"); val names = affected.keys()
                while (names.hasNext()) context.getSharedPreferences(names.next(), Context.MODE_PRIVATE).edit().clear().commit()
                applyPrefs(context, oldSettings.getJSONObject("prefs"), clear = true)
                check(context.getSharedPreferences("peta_secret_keys", Context.MODE_PRIVATE).edit().clear().commit())
                val sec = oldSettings.getJSONObject("secrets"); val it = sec.keys(); while (it.hasNext()) { val k = it.next(); val a = sec.getJSONArray(k); ExtraKeyStore.save(context, k, (0 until a.length()).map { a.getString(it) }) } }.onFailure { rollbackError = true }
            if (rollbackError) {
                runCatching { File(dir, "RECOVERY_REQUIRED").writeText("Restore rollback incomplete. Preserve this directory and original backup.") }
                throw IOException("Restore failed; rollback incomplete. Keep the original app and backup. ${e.message}")
            }
            throw IOException("Restore failed; changed files rolled back. ${e.message}")
        }
    }
}
