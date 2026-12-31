package org.levimc.zaphre.mcp

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.levimc.zaphre.terminal.ShellExecutor
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Loopback only. Every command requires an explicit, short-lived on-device approval. */
object LocalMcp {
    data class Pending(val id: String, val command: String, val decision: CompletableFuture<Boolean>)
    val pending = MutableStateFlow<Pending?>(null)
    val running = MutableStateFlow(false)
    val error = MutableStateFlow("")
    val lastRequest = MutableStateFlow("No client request received yet")
    fun noTokenMode(context: Context) = context.getSharedPreferences("peta_mcp", Context.MODE_PRIVATE).getBoolean("no_token", false)
    fun setNoTokenMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences("peta_mcp", Context.MODE_PRIVATE).edit().putBoolean("no_token", enabled).apply()
    }
    val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
    private var server: Server? = null
    const val url = "http://127.0.0.1:8788/mcp"
    @Synchronized fun start(context: Context) {
        if (server != null) return
        error.value = ""
        val instance = Server(context.applicationContext)
        instance.start(5000, true)
        server = instance
        running.value = true
    }
    @Synchronized fun stop() {
        pending.value?.decision?.complete(false)
        server?.stop()
        server = null
        running.value = false
    }
    fun decide(allowed: Boolean) { pending.value?.decision?.complete(allowed) }
    private class Server(val context: Context) : NanoHTTPD("127.0.0.1", 8788) {
        override fun serve(session: IHTTPSession): Response {
            fun text(code: Response.Status, body: String): Response {
                lastRequest.value = "${session.method} ${if (session.uri == "/mcp" || session.uri == "/") session.uri else "other path"} → ${code.requestStatus} · auth ${if (session.headers.containsKey("authorization")) "present" else "absent"}"
                return newFixedLengthResponse(code, "application/json", body).apply {
                addHeader("Cache-Control", "no-store")
                // A rejected request can still have an unread body. Never reuse that socket:
                // otherwise its JSON body is parsed as the next HTTP request line.
                    addHeader("Connection", "close")
                }
            }
            if (session.uri != "/mcp" && session.uri != "/") return text(Response.Status.NOT_FOUND, "{\"error\":\"Use /mcp\"}")
            // Reject browser-origin requests to prevent DNS-rebinding/browser cross-origin abuse.
            if (session.headers.containsKey("origin")) return text(Response.Status.FORBIDDEN, "{\"error\":\"Browser Origin not accepted\"}")
            // Streamable HTTP clients may probe an optional SSE GET stream.
            if (session.method != Method.POST) return text(Response.Status.METHOD_NOT_ALLOWED, "{\"error\":\"POST only; SSE not supported\"}")
            val auth = session.headers["authorization"] ?: ""
            val authenticated = MessageDigest.isEqual(auth.toByteArray(), "Bearer $token".toByteArray())
            if (!authenticated && !(auth.isEmpty() && noTokenMode(context)))
                return text(Response.Status.UNAUTHORIZED, "{\"error\":\"MCP authorization required; configure Bearer token or enable local no-token mode in PETA CMD\"}")
            return try {
                val n = session.headers["content-length"]?.toLongOrNull() ?: 0
                require(n in 1..32768) { "Invalid request length" }
                val bytes = ByteArray(n.toInt())
                var read = 0
                while (read < bytes.size) { val r = session.inputStream.read(bytes, read, bytes.size - read); if (r < 0) break; read += r }
                require(read == bytes.size) { "Incomplete request" }
                val request = JSONObject(String(bytes, Charsets.UTF_8))
                val method = request.optString("method")
                if (!request.has("id")) return text(Response.Status.ACCEPTED, "")
                val id = request.get("id")
                val result = when (method) {
                    "server/discover" -> JSONObject().put("resultType", "complete")
                        .put("supportedVersions", JSONArray().put("2026-07-28").put("2025-11-25").put("2025-06-18").put("2025-03-26").put("2024-11-05"))
                        .put("capabilities", JSONObject().put("tools", JSONObject()))
                        .put("_meta", JSONObject().put("io.modelcontextprotocol/serverInfo", JSONObject().put("name", "PETA local bridge").put("version", "1.0")))
                        .put("ttlMs", 0).put("cacheScope", "private")
                    "initialize" -> JSONObject().put("protocolVersion", request.optJSONObject("params")?.optString("protocolVersion")?.takeIf { it in setOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25") } ?: "2025-03-26").put("capabilities", JSONObject().put("tools", JSONObject()))
                        .put("serverInfo", JSONObject().put("name", "PETA local bridge").put("version", "1.0"))
                    "ping" -> JSONObject()
                    "tools/list" -> {
                        val tools = JSONArray()
                        CommandBridge.schemas().forEach { schema -> tools.put(JSONObject().put("name", schema.name)
                            .put("description", schema.description + " Requires approval in PETA.")
                            .put("inputSchema", schema.parametersJson)) }
                        tools.put(JSONObject().put("name", "peta_shell").put("description", "Run a shell command after approval in PETA.")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject().put("command", JSONObject().put("type", "string"))).put("required", JSONArray().put("command"))))
                        JSONObject().put("tools", tools)
                    }
                    "tools/call" -> {
                        val p = request.optJSONObject("params") ?: JSONObject()
                        val requestedName = p.optString("name")
                        val name = if (requestedName == "peta_shell") "run_cmd" else requestedName
                        require(name in CommandBridge.names) { "Unknown tool" }
                        val args = p.optJSONObject("arguments") ?: JSONObject()
                        require(args.toString().length <= 16000) { "Arguments too long" }
                        val call = CommandBridge.Request(name, args)
                        val approval = Pending(UUID.randomUUID().toString(), "$name\n${args.toString(2)}", CompletableFuture())
                        synchronized(LocalMcp) { require(pending.value == null) { "Another request is awaiting approval" }; pending.value = approval }
                        val allowed = try { approval.decision.get(45, TimeUnit.SECONDS) } catch (_: Exception) { false }
                        synchronized(LocalMcp) { if (pending.value?.id == approval.id) pending.value = null }
                        val output = if (!allowed || !running.value) "Denied or approval timed out; command was not run." else
                            runBlocking { CommandBridge.execute(context, call) }
                        JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", output))).put("isError", !allowed || !running.value || output.startsWith("ERROR"))
                    }
                    else -> return text(Response.Status.OK, JSONObject().put("jsonrpc", "2.0").put("id", id)
                        .put("error", JSONObject().put("code", -32601).put("message", "Method not found")).toString())
                }
                if (request.optJSONObject("params")?.optJSONObject("_meta")?.optString("io.modelcontextprotocol/protocolVersion") == "2026-07-28") {
                    result.put("resultType", "complete")
                    if (!result.has("_meta")) result.put("_meta", JSONObject().put("io.modelcontextprotocol/serverInfo", JSONObject().put("name", "PETA local bridge").put("version", "1.0")))
                }
                text(Response.Status.OK, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
            } catch (e: Exception) {
                text(Response.Status.BAD_REQUEST, JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
                    .put("error", JSONObject().put("code", -32600).put("message", e.message ?: "Invalid request")).toString())
            }
        }
    }
}
