package lang.taxi.formats.autoontology.cli

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import lang.taxi.Compiler
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import lang.taxi.messages.Severity
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val spikeRoot = Path.of("../..")
private val snapshotFile = spikeRoot.resolve("evidence/ao-snapshot-3-after-drift-and-route-c.json")
private val profileFile = Path.of("../ao-to-taxi-generator/src/test/resources/acme-profile.conf")
private const val API_KEY = "test-key"

/**
 * A stand-in for Auto Ontology's REST API, serving the spike's snapshot the way the real endpoints do: term lists
 * (every row when no `limit` is given), term details and attributes wrapped in `data`, and the model export as YAML.
 */
private fun fakeAutoOntology(): HttpServer {
   val snapshot = AutoOntologySnapshot.mapper.readTree(snapshotFile.toFile())
   val terms = snapshot.get("terms").toList()
   val json = AutoOntologySnapshot.mapper
   fun page(items: List<JsonNode>, query: String?, field: String): String {
      val params = query.orEmpty().split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
      val skip = params["skip"]?.toInt() ?: 0
      val limit = params["limit"]?.toInt() ?: items.size
      return json.writeValueAsString(mapOf(field to items.drop(skip).take(limit), "total" to items.size, "count" to items.size))
   }
   return HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/api") { exchange ->
         val path = exchange.requestURI.path
         val query = exchange.requestURI.rawQuery
         val termId = Regex("/api/terms/([^/]+)").find(path)?.groupValues?.get(1)
         val term = terms.firstOrNull { it.get("id").asText() == termId }
         val (status, body) = when {
            exchange.requestHeaders.getFirst("x-api-key") != API_KEY -> 401 to """{"detail": "Not authenticated"}"""
            path == "/api/terms" -> 200 to page(terms.map { (it.deepCopy<JsonNode>() as com.fasterxml.jackson.databind.node.ObjectNode).apply { remove(listOf("detail", "column_attributes", "sql_attributes")) } }, query, "terms")
            path.endsWith("/column-attributes") && term != null -> 200 to page(term.get("column_attributes").toList(), query, "data")
            path.endsWith("/sql-attributes") && term != null -> 200 to page(term.get("sql_attributes").toList(), query, "data")
            term != null -> 200 to json.writeValueAsString(mapOf("data" to term.get("detail")))
            path == "/api/model/export" && exchange.requestMethod == "POST" -> 200 to YAMLMapper().writeValueAsString(snapshot.get("model_export"))
            else -> 404 to "{}"
         }
         val bytes = body.toByteArray()
         exchange.sendResponseHeaders(status, bytes.size.toLong())
         exchange.responseBody.use { it.write(bytes) }
      }
      start()
   }
}

private data class Run(val exitCode: Int, val out: String, val err: String)

private fun ao2taxi(vararg args: String, env: Map<String, String> = emptyMap()): Run {
   val out = ByteArrayOutputStream()
   val err = ByteArrayOutputStream()
   val code = run(arrayOf(*args), env, PrintStream(out), PrintStream(err))
   return Run(code, out.toString(), err.toString())
}

private fun compileErrors(dir: Path): List<String> {
   val sources = Files.walk(dir).use { paths -> paths.filter { it.toString().endsWith(".taxi") }.map { it.readText() }.toList() }
   val stub = Path.of("../ao-to-taxi-generator/src/main/resources/lang/taxi/formats/autoontology/orbital-jdbc.taxi").readText()
   return Compiler.forStrings(sources + stub).validate().filter { it.severity == Severity.ERROR }.map { it.detailMessage }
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

   describe("writing packages") {
      it("writes each package to its own directory, with its taxi.conf") {
         val output = Files.createTempDirectory("ao-to-taxi")
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile").exitCode shouldBe 0
         output.resolve("acme-warehouse/taxi.conf").readText() shouldContain "com.acme/acme-ontology"
         output.resolve("auto-ontology-annotations/src/lang.taxi.formats.autoontology.taxi").exists() shouldBe true
         compileErrors(output).shouldBeEmpty()
      }

      it("replaces a previous export, so nothing dropped from Auto Ontology is left behind") {
         val output = Files.createTempDirectory("ao-to-taxi")
         ao2taxi("--profile", "$profileFile", "--output", "$output", "--snapshot", "$snapshotFile")
         val stale = output.resolve("acme-warehouse/src/acme.warehouse.dropped.taxi").also { it.writeText("namespace acme.warehouse.dropped { type Gone inherits String }") }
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
         output.resolve("acme-warehouse").toFile().mkdirs()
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
