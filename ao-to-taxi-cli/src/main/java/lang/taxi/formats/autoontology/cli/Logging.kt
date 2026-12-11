package lang.taxi.formats.autoontology.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.encoder.EncoderBase
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.PrintStream

/**
 * Keeps the log lines of the libraries this tool uses (the Taxi compiler, mostly) out of its output.
 *
 * Left alone, the logging library prints every line, down to debug level, on standard output, in between what the
 * tool itself says. After this, only warnings and errors are printed, on [err], as `WARN: message`: the same way the
 * tool writes its own.
 *
 * Set up in code and not in a logback.xml, as reading that file needs classes found by name, which the native binary
 * would each have to be told about.
 */
fun quietLibraryLogging(err: PrintStream = System.err) {
   val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
   context.reset()
   val appender = OutputStreamAppender<ILoggingEvent>().apply {
      this.context = context
      encoder = LevelAndMessageEncoder().also { it.context = context; it.start() }
      outputStream = err
      start()
   }
   context.getLogger(Logger.ROOT_LOGGER_NAME).apply {
      level = Level.WARN
      addAppender(appender)
   }
}

/** Writes a log line as `WARN: message`, with the cause of a failure after it when there is one. */
private class LevelAndMessageEncoder : EncoderBase<ILoggingEvent>() {
   override fun headerBytes(): ByteArray = ByteArray(0)
   override fun footerBytes(): ByteArray = ByteArray(0)
   override fun encode(event: ILoggingEvent): ByteArray {
      val cause = event.throwableProxy?.let { " (${it.className}: ${it.message})" } ?: ""
      return "${event.level}: ${event.formattedMessage}$cause${System.lineSeparator()}".toByteArray()
   }
}
