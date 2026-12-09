package lang.taxi.formats.autoontology.cli

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

class AutoOntologyException(message: String) : RuntimeException(message)

/**
 * Reads an ontology from Auto Ontology's REST API: every term with its column and SQL attributes, and the model
 * export (the catalogue of databases, tables, columns and keys). Authenticates with an API token in `x-api-key`.
 *
 * The model export alone would do, but Auto Ontology 1.3.0's leaves out certification, so each term is read too.
 */
class AutoOntologyClient(
   baseUrl: String,
   private val apiKey: String,
   private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
) {
   private val baseUrl = baseUrl.trimEnd('/')
   private val json = AutoOntologySnapshot.mapper

   fun snapshot(): AutoOntologySnapshot {
      val terms = paged("/api/terms", "terms").map { term ->
         val id = term.get("id").asText()
         (term as ObjectNode).apply {
            set<JsonNode>("detail", getJson("/api/terms/$id").get("data"))
            set<JsonNode>("column_attributes", json.valueToTree(paged("/api/terms/$id/column-attributes", "data")))
            set<JsonNode>("sql_attributes", json.valueToTree(paged("/api/terms/$id/sql-attributes", "data")))
         }
      }
      val export = YAMLMapper().readTree(send("POST", "/api/model/export", """{"format": "auto_ontology"}"""))
      val snapshot = json.createObjectNode().apply {
         put("source", baseUrl)
         put("taken_at", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
         set<JsonNode>("terms", json.valueToTree(terms))
         set<JsonNode>("model_export", export)
      }
      return json.treeToValue(snapshot, AutoOntologySnapshot::class.java)
   }

   private fun paged(path: String, itemsField: String): List<JsonNode> {
      val items = mutableListOf<JsonNode>()
      while (true) {
         val page = getJson("$path?skip=${items.size}&limit=$PAGE_SIZE")
         val pageItems = (page.get(itemsField) as? ArrayNode)?.toList().orEmpty()
         items += pageItems
         if (pageItems.isEmpty() || items.size >= page.path("total").asInt(0)) return items
      }
   }

   private fun getJson(path: String): JsonNode = json.readTree(send("GET", path, null))

   private fun send(method: String, path: String, body: String?): String {
      val request = HttpRequest.newBuilder(URI.create(baseUrl + path))
         .header("x-api-key", apiKey)
         .header("Accept", "application/json, application/x-yaml")
         .timeout(Duration.ofMinutes(2))
         .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
         .apply { if (body != null) header("Content-Type", "application/json") }
         .build()
      val response = http.send(request, HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() !in 200..299) {
         val hint = if (response.statusCode() == 401 || response.statusCode() == 403) " (is the API token right?)" else ""
         throw AutoOntologyException("$method $path returned ${response.statusCode()}$hint: ${response.body().take(300)}")
      }
      return response.body()
   }

   private companion object {
      const val PAGE_SIZE = 100
   }
}
