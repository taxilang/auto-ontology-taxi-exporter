package lang.taxi.formats.autoontology.cli

import io.kotest.assertions.throwables.shouldThrow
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
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private data class Run(val exitCode: Int, val out: String, val err: String)

private fun ao2taxi(vararg args: String, env: Map<String, String> = emptyMap()): Run {
   val out = ByteArrayOutputStream()
   val err = ByteArrayOutputStream()
   val code = run(arrayOf(*args), env, PrintStream(out), PrintStream(err))
   return Run(code, out.toString(), err.toString())
}

class CliSpec : DescribeSpec({
   describe("reading Auto Ontology over its API") {
      val server = fakeAutoOntology()
      afterSpec { server.stop(0) }
      val url = "http://127.0.0.1:${server.address.port}"

      it("reads the same ontology as the saved snapshot") {
         val read = AutoOntologyClient(url, API_KEY).snapshot()
         val saved = AutoOntologySnapshot.read(snapshotFile)
         read.copy(source = saved.source, takenAt = saved.takenAt) shouldBe saved
         read.source shouldBe url
      }

      it("reads no reference ontologies from an Auto Ontology without those routes, rather than failing") {
         AutoOntologyClient(url, API_KEY).snapshot().referenceOntologies.shouldBeEmpty()
      }

      it("says when the API token is wrong") {
         shouldThrow<AutoOntologyException> { AutoOntologyClient(url, "wrong").snapshot() }.message shouldContain "is the API token right?"
      }

      it("writes the packages from a server, and can save what it read to rerun without it") {
         val output = Files.createTempDirectory("ao-to-taxi")
         val saved = output.resolve("snapshot.json")
         val run = ao2taxi("--profile", "$profileFile", "--output", "$output/packages", "--url", url, "--save-snapshot", "$saved", env = mapOf("AO_API_KEY" to API_KEY))
         run.exitCode shouldBe 0
         run.out shouldContain "Wrote com.acme/acme-ontology 0.1.0"
         compileErrors(output.resolve("packages")).shouldBeEmpty()
         ao2taxi("--profile", "$profileFile", "--output", "$output/again", "--snapshot", "$saved").exitCode shouldBe 0
      }
   }

   describe("certified matches to a reference ontology") {
      val server = fakeAutoOntology(snapshotPath = matchedSnapshotFile)
      afterSpec { server.stop(0) }
      val url = "http://127.0.0.1:${server.address.port}"

      it("reads the matches and the reference ontologies, paging through the reference terms") {
         val read = AutoOntologyClient(url, API_KEY).snapshot()
         val saved = AutoOntologySnapshot.read(matchedSnapshotFile)
         read.copy(source = saved.source, takenAt = saved.takenAt) shouldBe saved
         read.referenceOntologies.single().terms.size shouldBe 5
      }

      it("writes the matched example's packages, from a server or a saved snapshot") {
         val output = Files.createTempDirectory("ao-to-taxi")
         val saved = output.resolve("snapshot.json")
         val run = ao2taxi("--profile", "$matchedProfileFile", "--output", "$output/from-server", "--url", url, "--save-snapshot", "$saved", env = mapOf("AO_API_KEY" to API_KEY))
         run.exitCode shouldBe 0
         run.err shouldContain "WARN: billing.billing.invoices (term Invoice) is certified as acme.billing.Invoice, but isn't written as satisfying it"
         ao2taxi("--profile", "$matchedProfileFile", "--output", "$output/from-saved", "--snapshot", "$saved").exitCode shouldBe 0
         files(output.resolve("from-saved")) shouldBe files(output.resolve("from-server"))
         ao2taxi("--profile", "$matchedProfileFile", "--output", "$output/from-fixture", "--snapshot", "$matchedSnapshotFile").exitCode shouldBe 0
         files(output.resolve("from-fixture")) shouldBe files(matchedExpected)
      }
   }

   describe("writing packages") {
      it("writes each package to its own directory, with its taxi.conf") {
         val output = Files.createTempDirectory("ao-to-taxi")
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile").exitCode shouldBe 0
         output.resolve("acme-bindings/taxi.conf").readText() shouldContain "com.acme/acme-ontology"
         output.resolve("auto-ontology-annotations/src/lang.taxi.formats.autoontology.taxi").exists() shouldBe true
         compileErrors(output).shouldBeEmpty()
      }

      it("replaces a previous export, so nothing dropped from Auto Ontology is left behind") {
         val output = Files.createTempDirectory("ao-to-taxi")
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile")
         val stale = output.resolve("acme-bindings/src/acme.ontology.bindings.dropped.taxi").also { it.writeText("namespace acme.ontology.bindings.dropped { type Gone inherits String }") }
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile").exitCode shouldBe 0
         stale.exists() shouldBe false
      }

      it("won't overwrite a directory that isn't a previous export of the same package") {
         val output = Files.createTempDirectory("ao-to-taxi")
         output.resolve("acme-ontology").toFile().mkdirs()
         output.resolve("acme-ontology/notes.md").writeText("mine")
         val run = ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile")
         run.exitCode shouldBe 1
         run.err shouldContain "isn't a previous export of com.acme/acme-ontology"
         output.resolve("acme-ontology/notes.md").readText() shouldBe "mine"
      }
   }

   describe("refusing to write") {
      it("doesn't follow a symbolic link when replacing a previous export") {
         val output = Files.createTempDirectory("ao-to-taxi")
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile")
         val elsewhere = Files.createTempDirectory("elsewhere").also { it.resolve("precious.txt").writeText("keep") }
         val src = output.resolve("acme-ontology/src")
         src.toFile().deleteRecursively()
         Files.createSymbolicLink(src, elsewhere)
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile").exitCode shouldBe 0
         elsewhere.resolve("precious.txt").readText() shouldBe "keep"
      }

      it("writes nothing when one package can't be written") {
         val output = Files.createTempDirectory("ao-to-taxi")
         output.resolve("acme-bindings").toFile().mkdirs()
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile").exitCode shouldBe 1
         output.resolve("acme-ontology").exists() shouldBe false
      }

      it("refuses two packages that would share a directory") {
         val output = Files.createTempDirectory("ao-to-taxi")
         val profile = output.resolve("profile.conf").also {
            it.writeText(profileFile.readText() + "\npackages.bindings { name: \"org.other/acme-ontology\", version: \"0.1.0\" }\n")
         }
         ao2taxi("--profile", "$profile", "--output", "$output/out", "--snapshot", "$snapshotFile").let {
            it.exitCode shouldBe 1
            it.err shouldContain "would be written to the same directory"
         }
      }
   }

   describe("errors") {
      it("says in plain words when the snapshot is missing, or the server can't be reached") {
         ao2taxi("--profile", "$profileFile", "--output", "out", "--snapshot", "nope.json").err.trim() shouldBe "No such file: nope.json"
         ao2taxi("--profile", "$profileFile", "--output", "out", "--url", "http://127.0.0.1:9", env = mapOf("AO_API_KEY" to "k")).let {
            it.exitCode shouldBe 1
            it.err shouldStartWith "Couldn't connect to Auto Ontology"
         }
      }

      it("says when the profile isn't valid") {
         val profile = Files.createTempFile("profile", ".conf").also { it.writeText("namespace: [") }
         ao2taxi("--profile", "$profile", "--output", "out", "--snapshot", "$snapshotFile").err shouldStartWith "The profile isn't valid HOCON"
      }
   }

   describe("usage") {
      it("needs exactly one of --url or --snapshot") {
         ao2taxi("--profile", "p.conf", "--output", "out").let { it.exitCode shouldBe 2; it.err shouldContain "one of --url or --snapshot" }
      }

      it("needs the API token for a server") {
         ao2taxi("--profile", "$profileFile", "--output", "out", "--url", "http://127.0.0.1:1").let {
            it.exitCode shouldBe 1
            it.err shouldContain "Set AO_API_KEY"
         }
      }

      it("prints help") {
         ao2taxi("--help").let { it.exitCode shouldBe 0; it.out shouldContain "--profile" }
      }
   }
})

/** Every file under [dir], by its path relative to it. */
internal fun files(dir: Path): Map<String, String> = Files.walk(dir).use { paths ->
   paths.filter { Files.isRegularFile(it) }.toList().associate { dir.relativize(it).joinToString("/") to it.readText() }
}
