package org.levimc.zaphre.mcp

import android.content.Context
import org.json.JSONObject
import org.levimc.zaphre.ai.ReTools
import org.levimc.zaphre.ai.ToolCallSpec
import org.levimc.zaphre.terminal.ShellExecutor
import java.util.UUID

/** Only tools with an explicit external approval boundary are exposed. */
object CommandBridge {
    val names = setOf("get_env_status", "mc_bg_control", "zaphkiel_run", "zaphkiel_sig", "zaphkiel_configure", "elf_static_scan", "fs_list", "fs_read", "fs_search", "fs_write", "selected_list", "selected_read", "run_cmd")
    fun schemas() = ReTools.schemas().filter { it.name in names }
    fun help(): String = buildString {
        appendLine("PETA manual command bridge: paste ONE block below into CMD and press Run; paste Copy for AI result back. Never assume an operation ran until result arrives.")
        appendLine("Shell example: <cmd>{\"op\":\"shell\",\"cmd\":\"pwd; ls -la\"}</cmd>")
        appendLine("PETA tool example: <cmd>{\"op\":\"peta\",\"tool\":\"get_env_status\",\"args\":{}}</cmd>")
        appendLine("A raw shell command or a single Markdown code fence is also accepted. One block per run. Review actions before running.")
        appendLine("Each shell command starts in the workspace with WORKSPACE, HEADERS and MC_LIB variables. Android shell is not Termux: Python and compilers require the configured Termux bridge; no root implied. CMD runs in separate shell processes; cd and variables do not persist. Output can be truncated, and commands can time out.")
        appendLine("Use PETA tools below to operate the RE workspace and background runner. Minecraft APK and Zaphkiel imports still require the Android file picker; not all app/UI functions are remotely controllable. Tool output is evidence, not proof.")
        schemas().forEach { appendLine("\n${it.name}: ${it.description}\nargs schema: ${it.parametersJson}") }
    }
    data class Request(val name: String, val args: JSONObject)
    fun parse(input: String): Request {
        var text = input.trim()
        if (text.startsWith("```")) {
            require(text.endsWith("```") && text.count { it == '`' } == 6) { "Paste one complete code fence" }
            text = text.substringAfter('\n', "").dropLast(3).trim()
        }
        if (text.contains("<cmd>")) {
            require(text.indexOf("<cmd>") == text.lastIndexOf("<cmd>") && text.indexOf("</cmd>") == text.lastIndexOf("</cmd>") && text.contains("</cmd>")) { "Paste exactly one complete <cmd> block" }
            text = text.substringAfter("<cmd>").substringBefore("</cmd>").trim()
        } else if (!text.startsWith("{")) {
            require(!text.contains("</cmd>")) { "Incomplete cmd block" }
            return Request("run_cmd", JSONObject().put("command", text))
        }
        val json = JSONObject(text)
        return when (json.optString("op")) {
            "shell" -> Request("run_cmd", JSONObject().put("command", json.getString("cmd")))
            "peta", "tool" -> Request(json.getString("tool"), json.optJSONObject("args") ?: JSONObject())
            else -> throw IllegalArgumentException("Use op=shell or op=peta; see CMD Help")
        }
    }
    suspend fun execute(context: Context, request: Request, engine: ShellExecutor.Engine = ShellExecutor.getPreferredEngine(context)): String {
        require(request.name in names) { "Unsupported tool; see CMD Help" }
        if (request.name == "run_cmd") {
            val command = request.args.optString("command")
            require(command.isNotBlank() && command.length <= 16000) { "Command empty or too long" }
            return ShellExecutor.execute(context, command, engine, request.args.optInt("timeout_secs", 45)).formattedOutput(16000)
        }
        return ReTools.execute(context, ToolCallSpec(UUID.randomUUID().toString(), request.name, request.args)).take(16000)
    }
}
