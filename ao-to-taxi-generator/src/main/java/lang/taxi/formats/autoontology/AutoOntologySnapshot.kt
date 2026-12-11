package lang.taxi.formats.autoontology

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.KotlinFeature
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * What the exporter reads from Auto Ontology: its terms (with their column and SQL attributes) and its model export
 * (the catalogue of databases, tables, columns and keys). Only the fields the exporter uses are kept; the rest of
 * Auto Ontology's API responses are ignored.
 *
 * The JSON keeps the shape of Auto Ontology 1.3.0's REST API responses. `ao-to-taxi --save-snapshot` writes one.
 */
data class AutoOntologySnapshot(
   /** The Auto Ontology server the snapshot was taken from. */
   val source: String,
   val takenAt: String,
   val terms: List<AoTerm>,
   val modelExport: AoModelExport,
   /**
    * The reference ontologies Auto Ontology holds, with their terms: what a matched concept requires. Empty in a
    * snapshot from before they were read, and from an Auto Ontology without them.
    */
   val referenceOntologies: List<AoReferenceOntology> = emptyList()
) {
   companion object {
      /** Reads Auto Ontology's JSON: a null where a field has a default (a name, a list) takes the default. */
      val mapper: ObjectMapper = JsonMapper.builder()
         .addModule(KotlinModule.Builder().enable(KotlinFeature.NullIsSameAsDefault).build())
         .build()
         .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
         .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

      fun read(json: String): AutoOntologySnapshot = mapper.readValue(json)
      fun read(path: Path): AutoOntologySnapshot = read(path.readText())
   }
}

data class AoTerm(
   val id: String,
   /** Optional in Auto Ontology's API: without one, the id stands in. */
   val name: String = id,
   val description: String? = null,
   /** certified, partial or pending */
   val certification: String? = null,
   val detail: AoTermDetail? = null,
   val columnAttributes: List<AoColumnAttribute> = emptyList(),
   val sqlAttributes: List<AoSqlAttribute> = emptyList()
)

data class AoTermDetail(val tables: List<AoTableRef> = emptyList())

data class AoTableRef(val id: String)

data class AoColumnAttribute(
   val id: String,
   /** Optional in Auto Ontology's API: without one, the id stands in. */
   val name: String = id,
   val description: String? = null,
   val certified: Boolean = false,
   val primaryColumn: AoColumnRef? = null,
   val referencedColumns: List<AoColumnRef> = emptyList()
)

data class AoColumnRef(val id: String)

/** A SQL attribute: a SQL query a person wrote or reviewed, returning one aggregate value. */
data class AoSqlAttribute(
   val id: String,
   /** Optional in Auto Ontology's API: without one, the id stands in. */
   val name: String = id,
   val description: String? = null,
   val certified: Boolean = false,
   val sql: String? = null,
   val expression: String? = null,
   /** The database the SQL runs against, when Auto Ontology records it. */
   val databaseName: String? = null
) {
   val query: String? get() = sql ?: expression
}

data class AoModelExport(
   val dataLayer: AoDataLayer,
   val semanticLayer: AoSemanticLayer = AoSemanticLayer()
)

data class AoDataLayer(
   val databases: List<AoDatabase>,
   val foreignKeys: List<AoForeignKey> = emptyList()
)

data class AoDatabase(val id: String, val dialect: String? = null, val schemas: List<AoSchema>)

data class AoSchema(val name: String, val databaseName: String? = null, val tables: List<AoTable>)

data class AoTable(
   val id: String,
   val name: String,
   val description: String? = null,
   /** Auto Ontology 1.3.0 leaves this empty even where the database declares a key. */
   val pk: List<String> = emptyList(),
   val columns: List<AoColumn>
)

data class AoColumn(
   val id: String,
   val name: String,
   val type: String? = null,
   val description: String? = null,
   val isNullable: Boolean = true,
   val isUnique: Boolean = false
)

data class AoForeignKey(val sourceColumnId: String, val targetColumnId: String)

data class AoSemanticLayer(
   val semanticFks: List<AoSemanticFk> = emptyList(),
   /** The terms again, as the model export has them: only read for their matches to reference ontologies. */
   val terms: List<AoModelTerm> = emptyList()
)

data class AoModelTerm(
   val id: String,
   val matches: List<AoReferenceMatch> = emptyList(),
   val columnsAttributes: List<AoModelColumnAttribute> = emptyList()
)

data class AoModelColumnAttribute(
   val id: String,
   val columnId: String? = null,
   val matches: List<AoReferenceMatch> = emptyList()
)

/**
 * A link from a term or column attribute to a term or attribute of a reference ontology, by the ontology's name and
 * the id its document gave the term or attribute. [status] is `suggested` (the match step's guess), or a person's
 * decision: `certified` or `rejected`.
 */
data class AoReferenceMatch(val ontology: String, val version: String = "", val id: String, val status: String) {
   @get:JsonIgnore val certified: Boolean get() = status == "certified"
   @get:JsonIgnore val suggested: Boolean get() = status == "suggested"
}

/** A reference ontology: a named, versioned vocabulary, such as one `taxi-to-ao` wrote from a Taxi project. */
data class AoReferenceOntology(
   val id: String,
   val name: String,
   val version: String = "",
   val terms: List<AoReferenceTerm> = emptyList()
)

/** [importedId] is the id the ontology's document gave the term; [id] is Auto Ontology's own. */
data class AoReferenceTerm(
   val id: String,
   val importedId: String,
   val name: String = importedId,
   val attributes: List<AoReferenceAttribute> = emptyList()
)

/** [required]: whether something matched to the term must have this attribute. */
data class AoReferenceAttribute(
   val id: String,
   val importedId: String,
   val name: String = importedId,
   val datatype: String = "",
   val required: Boolean = false
)

/** Auto Ontology's own inference that a column attribute refers to another column. */
data class AoSemanticFk(val columnAttributeId: String, val columnId: String)
