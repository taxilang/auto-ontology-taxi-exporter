package lang.taxi.formats.autoontology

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
   val modelExport: AoModelExport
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

data class AoSemanticLayer(val semanticFks: List<AoSemanticFk> = emptyList())

/** Auto Ontology's own inference that a column attribute refers to another column. */
data class AoSemanticFk(val columnAttributeId: String, val columnId: String)
