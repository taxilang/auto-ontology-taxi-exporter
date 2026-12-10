package lang.taxi.formats.autoontology.cli

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText

/**
 * Runs the built ao-to-taxi as its own process: the jar (target/ao-to-taxi.jar) by default, or the native
 * binary when `ao2taxi.executable` names it (the `native` profile does). The native binary can fail where
 * the jar works, when something is only reached by reflection and the native build doesn't know about it
 * (see src/main/resources/META-INF/native-image), and the unit tests, which run on the JVM, won't catch that.
 *
 * Setting `ao2taxi.agentOutput` to a directory runs the jar under GraalVM's tracing agent, which records
 * what it reaches by reflection there: that's how the native build's metadata is made (see the README).
 */
class CliSmokeIT : DescribeSpec({
   val server = fakeAutoOntology()
   afterSpec { server.stop(0) }
   val url = "http://127.0.0.1:${server.address.port}"

   it("prints help") {
      ao2taxiProcess("--help").let {
         it.exitCode shouldBe 0
         it.out shouldContain "--profile"
      }
   }

   it("writes the same packages from a saved snapshot as it does in-process") {
      val output = Files.createTempDirectory("ao-to-taxi-smoke")
      ao2taxiProcess("--profile", "$profileFile", "--output", "$output/process", "--snapshot", "$snapshotFile").exitCode shouldBe 0
      run(arrayOf("--profile", "$profileFile", "--output", "$output/in-process", "--snapshot", "$snapshotFile"), emptyMap(), PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())) shouldBe 0
      files(output.resolve("process")) shouldBe files(output.resolve("in-process"))
      compileErrors(output.resolve("process")).shouldBeEmpty()
   }

   it("reads Auto Ontology over its API, and saves what it read") {
      val output = Files.createTempDirectory("ao-to-taxi-smoke")
      val saved = output.resolve("snapshot.json")
      val run = ao2taxiProcess("--profile", "$profileFile", "--output", "$output/packages", "--url", url, "--save-snapshot", "$saved", env = mapOf("AO_API_KEY" to API_KEY))
      run.exitCode shouldBe 0
      run.out shouldContain "Wrote com.acme/acme-ontology 0.1.0"
      val expected = AutoOntologySnapshot.read(snapshotFile)
      AutoOntologySnapshot.read(saved).copy(source = expected.source, takenAt = expected.takenAt) shouldBe expected
   }

   it("says when the API token is wrong") {
      ao2taxiProcess("--profile", "$profileFile", "--output", "out", "--url", url, env = mapOf("AO_API_KEY" to "wrong")).let {
         it.exitCode shouldBe 1
         it.err shouldContain "is the API token right?"
      }
   }

   it("says when the profile isn't valid") {
      val profile = Files.createTempFile("profile", ".conf").also { it.writeText("namespace: [") }
      ao2taxiProcess("--profile", "$profile", "--output", "out", "--snapshot", "$snapshotFile").let {
         it.exitCode shouldBe 1
         it.err shouldStartWith "The profile isn't valid HOCON"
      }
   }

   it("exits with 2 on a usage error") {
      ao2taxiProcess("--profile", "p.conf", "--output", "out").exitCode shouldBe 2
   }
})

private data class ProcessRun(val exitCode: Int, val out: String, val err: String)

private fun ao2taxiProcess(vararg args: String, env: Map<String, String> = emptyMap()): ProcessRun {
   val native = System.getProperty("ao2taxi.executable")
   val command = if (native != null) listOf(native) else {
      val java = ProcessHandle.current().info().command().orElse("java")
      val agent = System.getProperty("ao2taxi.agentOutput")?.let { listOf("-agentlib:native-image-agent=config-merge-dir=$it") }.orEmpty()
      listOf(java) + agent + listOf("-jar", "target/ao-to-taxi.jar")
   }
   val outFile = Files.createTempFile("ao-to-taxi", ".out")
   val errFile = Files.createTempFile("ao-to-taxi", ".err")
   val process = ProcessBuilder(command + args).apply {
      environment().remove("AO_API_KEY")
      environment().putAll(env)
      redirectOutput(outFile.toFile())
      redirectError(errFile.toFile())
   }.start()
   check(process.waitFor(2, TimeUnit.MINUTES)) { "ao-to-taxi didn't finish within 2 minutes: ${command + args}" }
   return ProcessRun(process.exitValue(), outFile.readText(), errFile.readText())
}

private fun files(dir: Path): Map<String, String> = Files.walk(dir).use { paths ->
   paths.filter { it.isRegularFile() }.toList().associate { "${it.relativeTo(dir)}" to it.readText() }
}
