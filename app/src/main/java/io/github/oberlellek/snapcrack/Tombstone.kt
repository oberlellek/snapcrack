package io.github.oberlellek.snapcrack

/**
 * Reads Android's native crash report ("tombstone", a protobuf since Android 12) far enough to
 * show what matters: the signal, the cause, the backtrace of the thread that crashed and the
 * last log lines of the app. Field numbers from system/core/debuggerd/proto/tombstone.proto.
 */
object Tombstone {
    private class Reader(private val bytes: ByteArray, private var pos: Int = 0, private val end: Int = bytes.size) {
        fun hasMore() = pos < end

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = bytes[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }

        fun tag(): Pair<Int, Int> = varint().let { (it ushr 3).toInt() to (it and 7).toInt() }

        fun sub(): Reader {
            val length = varint().toInt()
            return Reader(bytes, pos, pos + length).also { pos += length }
        }

        fun string(): String {
            val length = varint().toInt()
            return String(bytes, pos, length, Charsets.UTF_8).also { pos += length }
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> {
                    val length = varint().toInt() // read before pos is used: varint() moves it
                    pos += length
                }
                5 -> pos += 4
                else -> error("unknown wire type $wire")
            }
        }
    }

    private class Frame(val relPc: Long, val function: String, val offset: Long, val file: String, val buildId: String) {
        /** Libraries inside the APK all show up as "base.apk"; their build ID tells them apart. */
        val location: String
            get() = file.substringAfterLast('/') + if (file.endsWith(".apk") && buildId.isNotEmpty()) "[${buildId.take(8)}]" else ""
    }
    private class Thread(val id: Long, val name: String, val frames: List<Frame>)
    private class Log(val tid: Long, val priority: Int, val tag: String, val message: String)

    /** Human-readable summary, or null if this does not look like a tombstone. */
    fun summarize(bytes: ByteArray, logLines: Int = 60): String? = runCatching { parse(bytes, logLines) }.getOrNull()

    /** Like [summarize], but throws if the bytes are not a tombstone. */
    internal fun parse(bytes: ByteArray, logLines: Int = 60): String? {
        val r = Reader(bytes)
        var tid = 0L
        var signal = ""
        var abort = ""
        val causes = mutableListOf<String>()
        val threads = mutableListOf<Thread>()
        val logs = mutableListOf<Log>()
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            when {
                field == 6 && wire == 0 -> tid = r.varint()
                field == 10 && wire == 2 -> signal = signal(r.sub())
                field == 14 && wire == 2 -> abort = r.string()
                field == 15 && wire == 2 -> cause(r.sub())?.let(causes::add)
                field == 16 && wire == 2 -> threadEntry(r.sub())?.let(threads::add)
                field == 18 && wire == 2 -> logs += logBuffer(r.sub())
                else -> r.skip(wire)
            }
        }
        if (threads.isEmpty() && signal.isEmpty()) return null
        val crashed = threads.firstOrNull { it.id == tid }
        return buildString {
            appendLine("Signal: $signal")
            if (abort.isNotBlank()) appendLine("Abbruch-Meldung: $abort")
            causes.forEach { appendLine("Ursache: $it") }
            appendLine("Abgestürzter Thread: ${crashed?.name ?: "?"} ($tid)")
            crashed?.frames?.take(40)?.forEachIndexed { i, f ->
                val fn = if (f.function.isNotEmpty()) " (${f.function}+${f.offset})" else ""
                appendLine("  #%02d pc %016x  %s%s".format(i, f.relPc, f.location, fn))
            }
            if (logs.isNotEmpty()) {
                appendLine("Letzte Log-Zeilen:")
                logs.takeLast(logLines).forEach { appendLine("  ${"VDIWEF".getOrElse(it.priority - 2) { '?' }} ${it.tag}: ${it.message.take(400)}") }
            }
        }
    }

    private fun signal(r: Reader): String {
        var name = ""
        var codeName = ""
        var fault: Long? = null
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            when {
                field == 2 && wire == 2 -> name = r.string()
                field == 4 && wire == 2 -> codeName = r.string()
                field == 9 && wire == 0 -> fault = r.varint()
                else -> r.skip(wire)
            }
        }
        return "$name ($codeName)" + (fault?.let { " an Adresse 0x%x".format(it) } ?: "")
    }

    private fun cause(r: Reader): String? {
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            if (field == 1 && wire == 2) return r.string() else r.skip(wire)
        }
        return null
    }

    private fun threadEntry(r: Reader): Thread? {
        var thread: Thread? = null
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            if (field == 2 && wire == 2) thread = thread(r.sub()) else r.skip(wire)
        }
        return thread
    }

    private fun thread(r: Reader): Thread {
        var id = 0L
        var name = ""
        val frames = mutableListOf<Frame>()
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            when {
                field == 1 && wire == 0 -> id = r.varint()
                field == 2 && wire == 2 -> name = r.string()
                field == 4 && wire == 2 -> frames += frame(r.sub())
                else -> r.skip(wire)
            }
        }
        return Thread(id, name, frames)
    }

    private fun frame(r: Reader): Frame {
        var relPc = 0L
        var function = ""
        var offset = 0L
        var file = ""
        var buildId = ""
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            when {
                field == 1 && wire == 0 -> relPc = r.varint()
                field == 4 && wire == 2 -> function = r.string()
                field == 5 && wire == 0 -> offset = r.varint()
                field == 6 && wire == 2 -> file = r.string()
                field == 8 && wire == 2 -> buildId = r.string()
                else -> r.skip(wire)
            }
        }
        return Frame(relPc, function, offset, file, buildId)
    }

    private fun logBuffer(r: Reader): List<Log> {
        val logs = mutableListOf<Log>()
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            if (field == 2 && wire == 2) logs += log(r.sub()) else r.skip(wire)
        }
        return logs
    }

    private fun log(r: Reader): Log {
        var tid = 0L
        var priority = 0
        var tag = ""
        var message = ""
        while (r.hasMore()) {
            val (field, wire) = r.tag()
            when {
                field == 3 && wire == 0 -> tid = r.varint()
                field == 4 && wire == 0 -> priority = r.varint().toInt()
                field == 5 && wire == 2 -> tag = r.string()
                field == 6 && wire == 2 -> message = r.string()
                else -> r.skip(wire)
            }
        }
        return Log(tid, priority, tag, message)
    }
}
