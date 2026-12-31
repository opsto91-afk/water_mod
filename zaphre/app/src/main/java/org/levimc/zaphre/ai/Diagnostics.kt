package org.levimc.zaphre.ai

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local crash traces omit exception messages and thread names, which may contain user data. */
object Diagnostics {
    private fun file(context: Context) = File(context.filesDir, "diagnostics/crash.log")
    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val f = file(context); f.parentFile?.mkdirs()
                if (f.length() > 256 * 1024) f.delete()
                val out = StringBuilder("\n--- ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())} ---\n")
                var t: Throwable? = error
                var depth = 0
                while (t != null && depth++ < 8) {
                    out.append(t.javaClass.name).append('\n')
                    t.stackTrace.take(80).forEach { out.append("  at ").append(it.className).append('.').append(it.methodName).append(':').append(it.lineNumber).append('\n') }
                    t = t.cause
                }
                f.appendText(out.toString())
            }
            previous?.uncaughtException(thread, error)
        }
    }
    fun share(context: Context): Boolean {
        val f = file(context)
        if (!f.exists()) return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share crash log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
    fun clear(context: Context) { file(context).delete() }
}
