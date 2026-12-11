package lang.taxi.formats.autoontology.cli

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import com.sun.net.httpserver.HttpServer
import lang.taxi.Compiler
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import lang.taxi.messages.Severity
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

// Paths are relative to ao-to-taxi-cli, where Maven runs the tests
internal val snapshotFile: Path = Path.of("../test-fixtures/acme/ao-snapshot.json")
internal val profileFile: Path = Path.of("../ao-to-taxi-generator/src/test/resources/acme-profile.conf")
internal const val API_KEY = "test-key"
internal val acmeConceptsProject: Path = Path.of("../test-fixtures/acme-concepts")
internal val acmeConceptsExpected: Path = acmeConceptsProject.resolve("expected/reference-ontology.yaml")
internal val matchedSnapshotFile: Path = Path.of("../test-fixtures/acme-matched/ao-snapshot.json")
internal val matchedProfileFile: Path = Path.of("../ao-to-taxi-generator/src/test/resources/acme-matched-profile.conf")
internal val matchedExpected: Path = Path.of("../test-fixtures/acme-matched/expected")

/** An import the stand-in received: its query string, content type and body. */
internal data class ReceivedImport(val query: String?, val contentType: String?, val body: String)

/**
 * What the stand-in received at `POST /api/model/import`. Set [refusal] to a response body to refuse imports with a 422,
 * or [summary] to answer with that summary instead of one counting everything as created.
 */
internal class Imports {
   val received = mutableListOf<ReceivedImport>()
   @Volatile var refusal: String? = null
   @Volatile var summary: String? = null
}

/**
 * A stand-in for Auto Ontology's REST API, serving the Acme example's snapshot the way the real endpoints do: term lists
 * (every row when no `limit` is given), term details and attributes wrapped in `data`, and the model export as YAML.
 * It takes a model import as the real one takes a new reference ontology: it records it in [imports], and answers with
 * a summary counting its terms and attributes as created.
 *
 * When the snapshot holds reference ontologies, it serves them as the real routes do, but at most two terms per
 * response, so a client must page through them; when it doesn't, those routes answer 404, as a stock Auto Ontology does.
 */
internal fun fakeAutoOntology(imports: Imports = Imports(), snapshotPath: Path = snapshotFile): HttpServer {
   val snapshot = AutoOntologySnapshot.mapper.readTree(snapshotPath.toFile())
   val terms = snapshot.get("terms").toList()
   val ontologies = snapshot.get("reference_ontologies")?.toList()
   val json = AutoOntologySnapshot.mapper
   fun page(items: List<JsonNode>, query: String?, field: String): String {
      val params = query.orEmpty().split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
      val skip = params["skip"]?.toInt() ?: 0
      val limit = params["limit"]?.toInt() ?: items.size
      return json.writeValueAsString(mapOf(field to items.drop(skip).take(limit), "total" to items.size, "count" to items.size))
   }
   fun referenceTerms(ontology: JsonNode, query: String?): String {
      val skip = query.orEmpty().removePrefix("skip=").toIntOrNull() ?: 0
      val items = ontology.get("terms").toList()
      val shown = items.drop(skip).take(2)
      return json.writeValueAsString(mapOf("data" to shown, "count" to shown.size, "total" to items.size))
   }
   return HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/api") { exchange ->
         val path = exchange.requestURI.path
         val query = exchange.requestURI.rawQuery
         val termId = Regex("/api/terms/([^/]+)").find(path)?.groupValues?.get(1)
         val term = terms.firstOrNull { it.get("id").asText() == termId }
         val (status, body) = when {
            exchange.requestHeaders.getFirst("x-api-key") != API_KEY -> 401 to """{"detail": "Not authenticated"}"""
            path == "/api/terms" -> 200 to page(terms.map { (it.deepCopy<JsonNode>() as ObjectNode).apply { remove(listOf("detail", "column_attributes", "sql_attributes")) } }, query, "terms")
            path.endsWith("/column-attributes") && term != null -> 200 to page(term.get("column_attributes").toList(), query, "data")
            path.endsWith("/sql-attributes") && term != null -> 200 to page(term.get("sql_attributes").toList(), query, "data")
            term != null -> 200 to json.writeValueAsString(mapOf("data" to term.get("detail")))
            path == "/api/model/export" && exchange.requestMethod == "POST" -> 200 to YAMLMapper().writeValueAsString(snapshot.get("model_export"))
            path == "/api/reference-ontologies" && ontologies != null -> 200 to json.writeValueAsString(
               mapOf("data" to ontologies.map { (it.deepCopy<JsonNode>() as ObjectNode).apply { remove("terms") } }, "count" to ontologies.size)
            )
            path.startsWith("/api/reference-ontologies/") && path.endsWith("/terms") && ontologies != null ->
               ontologies.firstOrNull { path == "/api/reference-ontologies/${it.get("id").asText()}/terms" }
                  ?.let { 200 to referenceTerms(it, query) } ?: (404 to """{"detail": "Reference ontology not found"}""")
            path == "/api/model/import" && exchange.requestMethod == "POST" -> {
               val body = exchange.requestBody.readAllBytes().decodeToString()
               imports.received += ReceivedImport(query, exchange.requestHeaders.getFirst("content-type"), body)
               imports.refusal?.let { 422 to it } ?: (200 to (imports.summary ?: importSummary(YAMLMapper().readTree(body).path("reference_ontology"))))
            }
            else -> 404 to "{}"
         }
         val bytes = body.toByteArray()
         exchange.sendResponseHeaders(status, bytes.size.toLong())
         exchange.responseBody.use { it.write(bytes) }
      }
      start()
   }
}

/** The summary Auto Ontology answers an import with, for a reference ontology it didn't hold before. */
private fun importSummary(ontology: JsonNode): String {
   val terms = ontology.path("terms").size()
   val attributes = ontology.path("terms").sumOf { it.path("attributes").size() }
   val none = mapOf("reference_terms" to 0, "reference_attributes" to 0)
   return AutoOntologySnapshot.mapper.writeValueAsString(
      mapOf(
         "success" to true,
         "summary" to mapOf(
            "created" to mapOf("reference_terms" to terms, "reference_attributes" to attributes, "terms" to 0),
            "skipped" to none,
            "updated" to none,
            "reference_ontology" to mapOf("name" to ontology.path("name").asText(), "created" to true, "removed" to none, "removed_certified_matches" to emptyList<Any>())
         )
      )
   )
}

/** Compiles every package written under [dir], with Orbital's JDBC annotations, and returns the errors. */
internal fun compileErrors(dir: Path): List<String> {
   val sources = Files.walk(dir).use { paths -> paths.filter { it.toString().endsWith(".taxi") }.map { it.readText() }.toList() }
   val stub = Path.of("../ao-to-taxi-generator/src/main/resources/lang/taxi/formats/autoontology/orbital-jdbc.taxi").readText()
   return Compiler.forStrings(sources + stub).validate().filter { it.severity == Severity.ERROR }.map { it.detailMessage }
}
