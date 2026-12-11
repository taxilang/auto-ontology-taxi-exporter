package lang.taxi.formats.autoontology

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigRenderOptions
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Everything the exporter needs that Auto Ontology has no field for. Read from a HOCON file, eg:
 *
 * ```
 * namespace: "acme.ontology"
 * packages {
 *    vocabulary { name: "com.acme/acme-ontology", version: "0.1.0" }
 * }
 * identities: [
 *    { type: CustomerId, inherits: Int, columns: ["crm.crm.accounts.account_id", "billing.billing.customers.cust_no"] }
 * ]
 * ```
 *
 * Columns are named `database.schema.table.column`, as Auto Ontology catalogues them.
 */
data class ImportProfile(
   /** The namespace of the vocabulary: semantic types and enums. */
   val namespace: String,
   val packages: PackageNames,
   val packaging: Packaging = Packaging.SPLIT,
   /** The bindings for each database go in `<bindingsNamespace>.<database>`. Defaults to `<namespace>.bindings`. */
   val bindingsNamespace: String? = null,
   /** The Orbital connection for each Auto Ontology database. A database not listed uses its own name. */
   val connections: Map<String, String> = emptyMap(),
   /** Catalogued databases to leave out. */
   val skipDatabases: List<String> = emptyList(),
   /** Columns in different tables or databases that hold the same identity, and so share one type. */
   val identities: List<Identity> = emptyList(),
   /** Type names chosen by a person for columns, in place of the generated ones. */
   val pinned: Map<String, String> = emptyMap(),
   val codeLists: List<CodeList> = emptyList(),
   /**
    * The key each SQL attribute (by its Auto Ontology name) is published for: the type of the column it's looked up
    * and grouped by. Without one, it's published for its table's primary key.
    */
   val sqlAttributeKeys: Map<String, String> = emptyMap(),
) {
   val bindingsNamespaceOrDefault: String get() = bindingsNamespace ?: "$namespace.bindings"

   companion object {
      private val mapper = JsonMapper.builder()
         .addModule(kotlinModule())
         .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
         .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
         .build()

      fun parse(hocon: String): ImportProfile {
         val json = ConfigFactory.parseString(hocon).resolve().root().render(ConfigRenderOptions.concise())
         return mapper.readValue(json)
      }

      fun load(path: Path): ImportProfile = parse(path.readText())
   }
}

enum class Packaging {
   /** Vocabulary and bindings as two packages; the bindings depend on the vocabulary. */
   SPLIT,

   /** Vocabulary and bindings in one package, which can't be published to TaxiHub, as it uses Orbital's annotations. */
   SINGLE
}

data class PackageNames(
   val vocabulary: PackageCoordinates,
   /** Defaults to `<vocabulary name>-bindings`, at the vocabulary's version. */
   val bindings: PackageCoordinates? = null
) {
   val bindingsOrDefault: PackageCoordinates
      get() = bindings ?: PackageCoordinates("${vocabulary.name}-bindings", vocabulary.version)
}

data class PackageCoordinates(val name: String, val version: String)

data class Identity(
   val type: String,
   val inherits: String,
   val doc: String? = null,
   val columns: List<String>
)

/**
 * A code list: a canonical enum, and the other vocabularies that say the same thing, each a lenient enum whose values
 * are synonyms of the canonical ones ("USA" in the CRM is `Country.US`).
 *
 * The canonical values come from exactly one of [values] or [valuesWithCodes].
 */
data class CodeList(
   val enum: String,
   val doc: String? = null,
   val values: List<String>? = null,
   /** Enum value name to the code stored in the database, eg Paid to "P". */
   val valuesWithCodes: Map<String, String>? = null,
   /** Columns that hold the canonical values. */
   val canonicalSources: List<String> = emptyList(),
   val vocabularies: List<Vocabulary> = emptyList()
) {
   init {
      require((values == null) != (valuesWithCodes == null)) { "Code list $enum needs exactly one of values or valuesWithCodes" }
   }
}

data class Vocabulary(
   val enum: String,
   val doc: String? = null,
   /** Columns that hold this vocabulary's values. */
   val columns: List<String> = emptyList(),
   /** This vocabulary's value to the canonical value name. */
   val map: Map<String, String>
)
