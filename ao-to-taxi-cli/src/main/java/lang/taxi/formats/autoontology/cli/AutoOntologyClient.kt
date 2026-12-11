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
 * What Auto Ontology did with an imported reference ontology's terms and attributes. [removedCertifiedMatches]: how
 * many certified matches went with what was removed.
 */
data class ImportSummary(
   val createdTerms: Int,
   val createdAttributes: Int,
   val updatedTerms: Int,
   val updatedAttributes: Int,
   val skippedTerms: Int,
   val skippedAttributes: Int,
   val removedTerms: Int,
   val removedAttributes: Int,
   val removedCertifiedMatches: Int
) {
   /** In a sentence: what changed when [replace]d, or what was added and left alone when not. */
   fun describe(replace: Boolean): String {
      fun termsAndAttributes(terms: Int, attributes: Int) = "${plural(terms, "term")} and ${plural(attributes, "attribute")}"
      val created = "created ${termsAndAttributes(createdTerms, createdAttributes)}"
      if (!replace) return "$created, and left the ${termsAndAttributes(skippedTerms, skippedAttributes)} it already held as they were"
      val removedMatches = if (removedCertifiedMatches > 0) ", and the ${plural(removedCertifiedMatches, "certified match", "certified matches")} to them" else ""
      return "$created, updated ${termsAndAttributes(updatedTerms, updatedAttributes)}, and removed ${termsAndAttributes(removedTerms, removedAttributes)}$removedMatches"
   }

   private fun plural(count: Int, one: String, many: String = "${one}s") = "$count ${if (count == 1) one else many}"
}

/**
 * Reads an ontology from Auto Ontology's REST API: every term with its column and SQL attributes, and the model
 * export (the catalogue of databases, tables, columns and keys). Authenticates with an API token in `x-api-key`,
 * which Auto Ontology's web front end checks: [baseUrl] is the address people open in a browser.
 *
 * The model export alone would do, but Auto Ontology 1.3.0's leaves out certification, so each term is read too.
 *
 * It also reads the reference ontologies Auto Ontology holds, with their terms, to know what each matched concept
 * requires. An Auto Ontology without them answers 404, which is read as holding none.
 *
 * Also imports a reference ontology, through the model import.
 */
class AutoOntologyClient(
   baseUrl: String,
   private val apiKey: String,
   // HTTP/1.1 only. Left to choose, Java asks a plain http:// server to upgrade to HTTP/2, and Auto Ontology's API
   // server then drops the body of a POST, so an import arrives empty.
   private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(30)).build()
) {
   private val baseUrl = baseUrl.trimEnd('/')
   private val json = AutoOntologySnapshot.mapper

   fun snapshot(): AutoOntologySnapshot {
      val terms = list("/api/terms", "terms").map { term ->
         val id = term.get("id").asText()
         (term as ObjectNode).apply {
            set<JsonNode>("detail", getJson("/api/terms/$id").get("data"))
            set<JsonNode>("column_attributes", json.valueToTree(list("/api/terms/$id/column-attributes", "data")))
            set<JsonNode>("sql_attributes", json.valueToTree(list("/api/terms/$id/sql-attributes", "data")))
         }
      }
      val export = YAMLMapper().readTree(send("POST", "/api/model/export", """{"format": "auto_ontology"}"""))
      val snapshot = json.createObjectNode().apply {
         put("source", baseUrl)
         put("taken_at", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
         set<JsonNode>("terms", json.valueToTree(terms))
         set<JsonNode>("model_export", export)
         set<JsonNode>("reference_ontologies", json.valueToTree(referenceOntologies()))
      }
      return json.treeToValue(snapshot, AutoOntologySnapshot::class.java)
   }

   /** Each reference ontology, with all its terms. None from an Auto Ontology that has no such routes. */
   private fun referenceOntologies(): List<JsonNode> {
      val ontologies = getJsonUnlessNotFound("/api/reference-ontologies")?.get("data") as? ArrayNode ?: return emptyList()
      return ontologies.map { ontology ->
         (ontology as ObjectNode).apply { set<JsonNode>("terms", json.valueToTree(allPages("/api/reference-ontologies/${ontology.get("id").asText()}/terms"))) }
      }
   }

   /**
    * Every row of a paged list endpoint. Without a `limit` Auto Ontology returns them all, as for the term lists; should
    * a response hold fewer rows than its `total`, the rest are read with `skip`.
    */
   private fun allPages(path: String): List<JsonNode> {
      val rows = mutableListOf<JsonNode>()
      do {
         val page = getJson(if (rows.isEmpty()) path else "$path?skip=${rows.size}")
         val data = (page.get("data") as? ArrayNode)?.toList().orEmpty()
         rows += data
      } while (data.isNotEmpty() && rows.size < page.path("total").asInt(rows.size))
      return rows
   }

   /**
    * Imports a reference ontology document (YAML, see `ReferenceOntology.toYaml`). Without [replace], adds the terms and
    * attributes Auto Ontology doesn't hold yet, and leaves those it does as they are. With it, the document is the new
    * version: Auto Ontology updates what changed and removes what the document no longer holds, with its matches.
    */
   fun importReferenceOntology(yaml: String, replace: Boolean = false): ImportSummary {
      val response = http.send(request("POST", "/api/model/import?replace=$replace", yaml, "application/yaml"), HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() != 200) {
         throw AutoOntologyException("Auto Ontology refused the reference ontology (${response.statusCode()})${tokenHint(response.statusCode())}: ${detailOf(response.body())}")
      }
      val summary = json.readTree(response.body()).path("summary")
      fun count(vararg path: String) = path.fold(summary) { node, field -> node.path(field) }.asInt(0)
      return ImportSummary(
         createdTerms = count("created", "reference_terms"),
         createdAttributes = count("created", "reference_attributes"),
         updatedTerms = count("updated", "reference_terms"),
         updatedAttributes = count("updated", "reference_attributes"),
         skippedTerms = count("skipped", "reference_terms"),
         skippedAttributes = count("skipped", "reference_attributes"),
         removedTerms = count("reference_ontology", "removed", "reference_terms"),
         removedAttributes = count("reference_ontology", "removed", "reference_attributes"),
         removedCertifiedMatches = summary.path("reference_ontology").path("removed_certified_matches").size()
      )
   }

   /** The `detail` of an error response: a sentence, or the validation errors as JSON. Else the start of the body. */
   private fun detailOf(body: String): String {
      val detail = runCatching { json.readTree(body).get("detail") }.getOrNull() ?: return body.take(300)
      return if (detail.isTextual) detail.asText() else detail.toString()
   }

   /** Every row of a list endpoint: with no `limit`, Auto Ontology returns them all in one response. */
   private fun list(path: String, itemsField: String): List<JsonNode> =
      (getJson(path).get(itemsField) as? ArrayNode)?.toList().orEmpty()

   private fun getJson(path: String): JsonNode = json.readTree(send("GET", path, null))

   /** Null when Auto Ontology answers 404: it doesn't have that route. */
   private fun getJsonUnlessNotFound(path: String): JsonNode? {
      val response = http.send(request("GET", path, null, "application/json"), HttpResponse.BodyHandlers.ofString())
      return if (response.statusCode() == 404) null else json.readTree(checked(response, "GET", path))
   }

   private fun send(method: String, path: String, body: String?): String =
      checked(http.send(request(method, path, body, "application/json"), HttpResponse.BodyHandlers.ofString()), method, path)

   private fun checked(response: HttpResponse<String>, method: String, path: String): String {
      if (response.statusCode() !in 200..299) {
         throw AutoOntologyException("$method $path returned ${response.statusCode()}${tokenHint(response.statusCode())}: ${response.body().take(300)}")
      }
      return response.body()
   }

   private fun request(method: String, path: String, body: String?, contentType: String): HttpRequest =
      HttpRequest.newBuilder(URI.create(baseUrl + path))
         .header("x-api-key", apiKey)
         .header("Accept", "application/json, application/x-yaml")
         .timeout(Duration.ofMinutes(2))
         .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
         .apply { if (body != null) header("Content-Type", contentType) }
         .build()

   private fun tokenHint(status: Int) = if (status == 401 || status == 403) " (is the API token right?)" else ""
}
