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
internal val spikeRoot: Path = Path.of("../..")
internal val snapshotFile: Path = spikeRoot.resolve("evidence/ao-snapshot-3-after-drift-and-route-c.json")
internal val profileFile: Path = Path.of("../ao-to-taxi-generator/src/test/resources/acme-profile.conf")
internal const val API_KEY = "test-key"

/**
 * A stand-in for Auto Ontology's REST API, serving the spike's snapshot the way the real endpoints do: term lists
 * (every row when no `limit` is given), term details and attributes wrapped in `data`, and the model export as YAML.
 */
internal fun fakeAutoOntology(): HttpServer {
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
            path == "/api/terms" -> 200 to page(terms.map { (it.deepCopy<JsonNode>() as ObjectNode).apply { remove(listOf("detail", "column_attributes", "sql_attributes")) } }, query, "terms")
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

/** Compiles every package written under [dir], with Orbital's JDBC annotations, and returns the errors. */
internal fun compileErrors(dir: Path): List<String> {
   val sources = Files.walk(dir).use { paths -> paths.filter { it.toString().endsWith(".taxi") }.map { it.readText() }.toList() }
   val stub = Path.of("../ao-to-taxi-generator/src/main/resources/lang/taxi/formats/autoontology/orbital-jdbc.taxi").readText()
   return Compiler.forStrings(sources + stub).validate().filter { it.severity == Severity.ERROR }.map { it.detailMessage }
}
