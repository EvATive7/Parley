package io.github.evative7.parley.debug

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application logger writing leveled entries to Android logcat and a bounded set of rotating
 * files under the app's own files directory on a single background writer.
 */
object AppLog {
    enum class Level(val priority: Int, val code: Char) {
        Debug(Log.DEBUG, 'D'),
        Info(Log.INFO, 'I'),
        Warn(Log.WARN, 'W'),
        Error(Log.ERROR, 'E'),
    }

    enum class ExportResult { Exported, Empty, Failed }

    private sealed interface Command {
        data class Entry(
            val wallMs: Long,
            val level: Level,
            val tag: String,
            val message: String,
            val throwable: Throwable?,
        ) : Command

        data class Flush(val ack: CompletableDeferred<Unit>) : Command
    }

    private const val TAG_PREFIX = "Parley/"
    private const val DEFAULT_MAX_FILE_BYTES = 1L * 1024 * 1024
    private const val DEFAULT_MAX_FILES = 3
    private const val CHANNEL_CAPACITY = 1024

    private val androidLogAvailable: Boolean by lazy {
        try {
            Log.isLoggable("Parley", Log.VERBOSE)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writerDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + writerDispatcher)
    private val channel = Channel<Command>(
        capacity = CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    @Volatile private var logDir: File? = null
    @Volatile private var maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES
    @Volatile private var maxFiles: Int = DEFAULT_MAX_FILES
    @Volatile private var writerStarted = false
    @Volatile private var testObserver: ((Level, String, String, Throwable?) -> Unit)? = null

    fun init(context: Context) {
        initDir(File(context.filesDir, "logs"))
    }

    internal fun initDir(
        dir: File,
        maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
        maxFiles: Int = DEFAULT_MAX_FILES,
    ) {
        this.maxFileBytes = maxFileBytes.coerceAtLeast(128L)
        this.maxFiles = maxFiles.coerceAtLeast(1)
        this.logDir = dir
        if (!writerStarted) {
            synchronized(this) {
                if (!writerStarted) {
                    writerStarted = true
                    scope.launch { runWriter() }
                }
            }
        }
    }

    inline fun d(tag: String, throwable: Throwable? = null, message: () -> String) =
        log(Level.Debug, tag, throwable, message)

    inline fun i(tag: String, throwable: Throwable? = null, message: () -> String) =
        log(Level.Info, tag, throwable, message)

    inline fun w(tag: String, throwable: Throwable? = null, message: () -> String) =
        log(Level.Warn, tag, throwable, message)

    inline fun e(tag: String, throwable: Throwable? = null, message: () -> String) =
        log(Level.Error, tag, throwable, message)

    inline fun log(level: Level, tag: String, throwable: Throwable? = null, message: () -> String) {
        emit(level, tag, message(), throwable)
    }

    /** Callback sink for components decoupled from [AppLog]. */
    fun sink(tag: String, level: Level = Level.Debug): (String) -> Unit = { msg ->
        emit(level, tag, msg, null)
    }

    internal fun observeForTest(observer: ((Level, String, String, Throwable?) -> Unit)?) {
        testObserver = observer
    }

    @PublishedApi
    internal fun emit(level: Level, tag: String, message: String, throwable: Throwable?) {
        runCatching { testObserver?.invoke(level, tag, message, throwable) }
        val now = System.currentTimeMillis()
        if (androidLogAvailable) {
            val full = if (throwable == null) message else "$message\n${Log.getStackTraceString(throwable).trimEnd()}"
            Log.println(level.priority, "$TAG_PREFIX$tag", full)
        }
        if (logDir != null) {
            channel.trySend(Command.Entry(now, level, tag, message, throwable))
        }
    }

    /** Flushes pending buffered entries and writes all rotating logs (oldest first) to [output]. */
    suspend fun exportTo(output: OutputStream): ExportResult {
        val dir = logDir ?: return ExportResult.Empty
        val ack = CompletableDeferred<Unit>()
        channel.send(Command.Flush(ack))
        ack.await()
        return withContext(writerDispatcher) {
            runCatching {
                val files = (maxFiles - 1 downTo 0)
                    .map { File(dir, fileName(it)) }
                    .filter { it.isFile && it.length() > 0L }
                if (files.isEmpty()) return@withContext ExportResult.Empty
                files.forEach { file ->
                    file.inputStream().use { input -> input.copyTo(output) }
                }
                output.flush()
                ExportResult.Exported
            }.getOrElse { ExportResult.Failed }
        }
    }

    internal suspend fun flushForTest() {
        val ack = CompletableDeferred<Unit>()
        channel.send(Command.Flush(ack))
        ack.await()
    }

    private suspend fun runWriter() {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        var currentDir: File? = null
        var writer: BufferedWriter? = null
        var currentBytes = 0L

        fun closeWriter() {
            runCatching { writer?.flush() }
            runCatching { writer?.close() }
            writer = null
            currentBytes = 0L
        }

        fun ensureWriter(dir: File): BufferedWriter? {
            if (currentDir != dir) {
                closeWriter()
                currentDir = dir
            }
            writer?.let { return it }
            return runCatching {
                dir.mkdirs()
                val active = File(dir, fileName(0))
                currentBytes = if (active.exists()) active.length() else 0L
                BufferedWriter(OutputStreamWriter(FileOutputStream(active, true), Charsets.UTF_8)).also {
                    writer = it
                }
            }.getOrNull()
        }

        fun rotate(dir: File) {
            closeWriter()
            for (index in maxFiles - 2 downTo 0) {
                val src = File(dir, fileName(index))
                val dst = File(dir, fileName(index + 1))
                if (src.exists()) {
                    if (dst.exists()) dst.delete()
                    src.renameTo(dst)
                }
            }
            if (maxFiles == 1) File(dir, fileName(0)).delete()
        }

        fun writeEntry(entry: Command.Entry) {
            val dir = logDir ?: return
            val out = ensureWriter(dir) ?: return
            val line = buildString {
                append(dateFormat.format(Date(entry.wallMs)))
                append(' ')
                append(entry.level.code)
                append('/')
                append(entry.tag)
                append(": ")
                append(entry.message)
                entry.throwable?.let {
                    append('\n')
                    append(it.stackTraceToString().trimEnd())
                }
                append('\n')
            }
            val bytes = line.toByteArray(Charsets.UTF_8).size.toLong()
            runCatching {
                out.write(line)
                currentBytes += bytes
                if (currentBytes >= maxFileBytes) rotate(dir)
            }.onFailure { closeWriter() }
        }

        while (true) {
            val first = channel.receive()
            var pendingFlush: CompletableDeferred<Unit>? = null
            when (first) {
                is Command.Entry -> writeEntry(first)
                is Command.Flush -> pendingFlush = first.ack
            }
            while (true) {
                val next = channel.tryReceive().getOrNull() ?: break
                when (next) {
                    is Command.Entry -> writeEntry(next)
                    is Command.Flush -> {
                        runCatching { writer?.flush() }
                        next.ack.complete(Unit)
                    }
                }
            }
            runCatching { writer?.flush() }
            pendingFlush?.complete(Unit)
        }
    }

    private fun fileName(index: Int) = "parley-$index.log"
}
