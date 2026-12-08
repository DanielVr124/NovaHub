package com.novahub.app

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-app diagnostic log. Every line is mirrored to Logcat and kept in memory so
 * the Quest UI can show what NovaLink attempted without an adb connection.
 * The newest [MAX_LINES] entries are retained; older ones are discarded.
 */
internal object NovaLinkLog {
    private const val MAX_LINES = 200
    private const val MAX_LINE_LENGTH = 160
    private val buffer = ArrayDeque<String>()
    private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Optional live listener, used to push new lines into the WebView. */
    @Volatile
    var sink: ((String) -> Unit)? = null

    fun add(message: String) {
        val trimmed = if (message.length > MAX_LINE_LENGTH) message.take(MAX_LINE_LENGTH) + "…" else message
        val line = format.format(Date()) + "  " + trimmed
        synchronized(buffer) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
        }
        Log.i("NovaLink", trimmed)
        sink?.invoke(line)
    }

    fun error(message: String, cause: Throwable? = null) {
        val detail = cause?.let { ": " + (it.message ?: it.javaClass.simpleName) }.orEmpty().take(200)
        add("ERROR " + message + detail)
        if (cause != null) Log.e("NovaLink", message, cause)
    }

    fun dump(): String = synchronized(buffer) { buffer.joinToString("\n") }

    fun clear() = synchronized(buffer) { buffer.clear() }
}
