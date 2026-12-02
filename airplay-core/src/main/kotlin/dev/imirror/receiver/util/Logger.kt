package dev.imirror.receiver.util

/**
 * Logger — Lightweight cross-platform logger for iMirror.
 *
 * Defaults to a standard-error logger on plain JVM/Windows; Android wires Timber
 * via [sink] in `MirrorApp.onCreate()`.
 */
object Logger {

    enum class Level { VERBOSE, DEBUG, INFO, WARN, ERROR }

    fun interface LogSink {
        fun log(level: Level, message: String, throwable: Throwable?)
    }

    /** Optional hook invoked for every log entry (e.g. Timber on Android, UI log buffer on desktop). */
    @Volatile
    var sink: LogSink = LogSink { level, message, throwable ->
        val prefix = when (level) {
            Level.VERBOSE -> "V"
            Level.DEBUG   -> "D"
            Level.INFO    -> "I"
            Level.WARN    -> "W"
            Level.ERROR   -> "E"
        }
        System.err.println("[iMirror/$prefix] $message")
        throwable?.printStackTrace(System.err)
    }

    fun v(message: String) = sink.log(Level.VERBOSE, message, null)

    fun d(message: String) = sink.log(Level.DEBUG, message, null)

    fun i(message: String) = sink.log(Level.INFO, message, null)

    fun w(message: String) = sink.log(Level.WARN, message, null)

    fun e(message: String, throwable: Throwable? = null) =
        sink.log(Level.ERROR, message, throwable)
}
