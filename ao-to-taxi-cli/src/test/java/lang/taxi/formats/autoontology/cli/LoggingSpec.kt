package lang.taxi.formats.autoontology.cli

import ch.qos.logback.classic.LoggerContext
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class LoggingSpec : DescribeSpec({
   describe("the log lines of the libraries the tool uses") {
      afterSpec { (LoggerFactory.getILoggerFactory() as LoggerContext).reset() }

      it("prints only warnings and errors, as a level and a message") {
         val err = ByteArrayOutputStream()
         quietLibraryLogging(PrintStream(err, true))
         val logger = LoggerFactory.getLogger("lang.taxi.packages.TaxiPackageLoader")

         logger.debug("Searching for config files")
         logger.info("Reading config")
         logger.warn("The {} is deprecated", "setting")
         logger.error("Couldn't read the file", IllegalStateException("it's locked"))

         err.toString().lines().filter { it.isNotEmpty() } shouldBe listOf(
            "WARN: The setting is deprecated",
            "ERROR: Couldn't read the file (java.lang.IllegalStateException: it's locked)",
         )
      }
   }
})
