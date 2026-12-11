package lang.taxi.formats.autoontology

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper

/**
 * A reference ontology: a named, versioned vocabulary that Auto Ontology imports and matches the terms it finds
 * against. Its terms belong to no table, and their attributes to no column.
 *
 * Auto Ontology needs every id in an ontology (of terms and attributes together) to be unique, each term's name to
 * be unique, and each attribute's name to be unique within its term.
 */
data class ReferenceOntology(
   val name: String,
   val version: String,
   val description: String,
   val terms: List<ReferenceTerm>
) {
   /** The document Auto Ontology imports (`POST /api/model/import`): this ontology under `reference_ontology`. */
   fun toYaml(): String {
      val nodes = JsonNodeFactory.instance
      val ontology = nodes.objectNode()
         .put("name", name)
         .put("version", version)
         .put("description", description)
      val termNodes = ontology.putArray("terms")
      terms.forEach { term ->
         val termNode = termNodes.addObject()
            .put("id", term.id)
            .put("name", term.name)
            .put("description", term.description)
         val synonyms = termNode.putArray("synonyms")
         term.synonyms.forEach { synonyms.add(it) }
         val attributeNodes = termNode.putArray("attributes")
         term.attributes.forEach { attribute ->
            attributeNodes.addObject()
               .put("id", attribute.id)
               .put("name", attribute.name)
               .put("description", attribute.description)
               .put("datatype", attribute.datatype)
               .put("required", attribute.required)
         }
      }
      return YAML.writeValueAsString(nodes.objectNode().set<ObjectNode>("reference_ontology", ontology))
   }

   companion object {
      // Quotes only where YAML needs them, and always around a version like 1.0, which YAML would read as a number
      private val YAML = YAMLMapper(
         YAMLFactory.builder()
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .disable(YAMLGenerator.Feature.SPLIT_LINES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .enable(YAMLGenerator.Feature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
            .enable(YAMLGenerator.Feature.LITERAL_BLOCK_STYLE)
            .enable(YAMLGenerator.Feature.INDENT_ARRAYS_WITH_INDICATOR)
            .build()
      )
   }
}

/** A business concept in a reference ontology. */
data class ReferenceTerm(
   val id: String,
   val name: String,
   val description: String,
   val synonyms: List<String>,
   val attributes: List<ReferenceAttribute>
)

/** A property of a reference term. [required]: whether something matched to the term must have it. */
data class ReferenceAttribute(
   val id: String,
   val name: String,
   val description: String,
   val datatype: String,
   val required: Boolean
)
