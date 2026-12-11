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
import kotlin.io.path.readText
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
   val imports = Imports()
   val server = fakeAutoOntology(imports)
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

   it("reads certified matches and reference ontologies over the API, and writes the matched example") {
      val matchedServer = fakeAutoOntology(snapshotPath = matchedSnapshotFile)
      try {
         val output = Files.createTempDirectory("ao-to-taxi-smoke")
         val saved = output.resolve("snapshot.json")
         val matchedUrl = "http://127.0.0.1:${matchedServer.address.port}"
         ao2taxiProcess("--profile", "$matchedProfileFile", "--output", "$output/from-server", "--url", matchedUrl, "--save-snapshot", "$saved", env = mapOf("AO_API_KEY" to API_KEY)).let {
            it.exitCode shouldBe 0
            it.err shouldContain "INFO: 2 suggested matches to reference ontologies aren't used"
         }
         val expected = AutoOntologySnapshot.read(matchedSnapshotFile)
         AutoOntologySnapshot.read(saved).copy(source = expected.source, takenAt = expected.takenAt) shouldBe expected
         ao2taxiProcess("--profile", "$matchedProfileFile", "--output", "$output/from-snapshot", "--snapshot", "$matchedSnapshotFile").exitCode shouldBe 0
         files(output.resolve("from-snapshot")) shouldBe files(matchedExpected)
      } finally {
         matchedServer.stop(0)
      }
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

   describe("taxi-to-ao") {
      it("prints help") {
         ao2taxiProcess("taxi-to-ao", "--help").let {
            it.exitCode shouldBe 0
            it.out shouldContain "--project"
         }
      }

      it("writes the same reference ontology as it does in-process, and as expected") {
         val output = Files.createTempDirectory("taxi-to-ao-smoke")
         ao2taxiProcess("taxi-to-ao", "--project", "$acmeConceptsProject", "--output", "$output/process.yaml").let {
            it.exitCode shouldBe 0
            it.err shouldContain "WARN: acme.party.Customer: relationship acme.sales.managedBy"
            // Nothing but what the tool itself says: no log lines from the libraries it uses, and no Java warnings
            it.out.lines().filter { line -> line.isNotEmpty() }.single() shouldStartWith "Wrote com.acme/acme-concepts 0.1.0"
            it.err.lines().filter { line -> line.isNotEmpty() }.map { line -> line.substringBefore(":") } shouldBe listOf("WARN", "INFO")
         }
         run(arrayOf("taxi-to-ao", "--project", "$acmeConceptsProject", "--output", "$output/in-process.yaml"), emptyMap(), PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())) shouldBe 0
         output.resolve("process.yaml").readText() shouldBe output.resolve("in-process.yaml").readText()
         output.resolve("process.yaml").readText() shouldBe acmeConceptsExpected.readText()
      }

      it("imports it into Auto Ontology, with the API token from --api-key-env") {
         imports.received.clear()
         val run = ao2taxiProcess("taxi-to-ao", "--project", "$acmeConceptsProject", "--url", url, "--api-key-env", "ACME_AO_TOKEN", env = mapOf("ACME_AO_TOKEN" to API_KEY))
         run.exitCode shouldBe 0
         run.out shouldContain "Auto Ontology added com.acme/acme-concepts 0.1.0: created 5 terms and 26 attributes"
         imports.received.single().body shouldBe acmeConceptsExpected.readText()
      }

      it("says when Auto Ontology refuses it") {
         imports.refusal = """{"detail": "Cannot import reference ontology 'com.acme/acme-concepts': more than one reference term is named 'Customer'"}"""
         try {
            ao2taxiProcess("taxi-to-ao", "--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).let {
               it.exitCode shouldBe 1
               it.err shouldContain "more than one reference term is named 'Customer'"
            }
         } finally {
            imports.refusal = null
         }
      }

      it("replaces the reference ontology Auto Ontology holds, given --replace") {
         imports.received.clear()
         val run = ao2taxiProcess("taxi-to-ao", "--project", "$acmeConceptsProject", "--url", url, "--replace", env = mapOf("AO_API_KEY" to API_KEY))
         run.exitCode shouldBe 0
         run.out shouldContain "Auto Ontology replaced its copy of com.acme/acme-concepts with 0.1.0"
         imports.received.single().query shouldBe "replace=true"
      }

      it("exits with 2 on a usage error") {
         ao2taxiProcess("taxi-to-ao", "--project", "$acmeConceptsProject").exitCode shouldBe 2
      }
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

