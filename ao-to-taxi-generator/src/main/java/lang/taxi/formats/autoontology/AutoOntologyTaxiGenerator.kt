package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.generators.Message
import lang.taxi.generators.NamingUtils.replaceFirstCharacterIfDigit
import lang.taxi.generators.SchemaWriter
import lang.taxi.messages.Severity
import lang.taxi.packages.TaxiPackageProject
import lang.taxi.services.Operation
import lang.taxi.services.Parameter
import lang.taxi.services.Service
import lang.taxi.services.ServiceMember
import lang.taxi.types.Annotation
import lang.taxi.types.ArrayType
import lang.taxi.types.CompilationUnit
import lang.taxi.types.EnumDefinition
import lang.taxi.types.EnumType
import lang.taxi.types.EnumValue
import lang.taxi.types.Field
import lang.taxi.types.ObjectType
import lang.taxi.types.ObjectTypeDefinition
import lang.taxi.types.PrimitiveType
import lang.taxi.types.QualifiedName
import lang.taxi.types.Type
import lang.taxi.types.TypeKind
import lang.taxi.writers.ConfigWriter
import java.text.Normalizer
import lang.taxi.services.Table as TableMember

/** One Taxi package: [sources] maps a file name, relative to `src/`, to its content. */
data class GeneratedPackage(
   val name: String,
   val version: String,
   val dependencies: Map<String, String>,
   val sources: Map<String, String>
) {
   val taxiConf: String
      get() = ConfigWriter().writeMinimal(TaxiPackageProject(name, version, sourceRoot = "src/", dependencies = dependencies))
}

data class ExportResult(val packages: List<GeneratedPackage>, val messages: List<Message>)

class AutoOntologyExportException(message: String) : RuntimeException(message)

/**
 * Turns an Auto Ontology snapshot into Taxi packages:
 * - the annotations package ([AutoOntologyAnnotations]);
 * - the vocabulary: a semantic type per column attribute, each recording its Auto Ontology term and certification,
 *   a type per metric, and an enum per code list in the profile. Columns the profile says hold one identity share one
 *   type, and a column with a foreign key takes the type of the column it refers to, so joins follow meaning;
 * - the bindings: for each database, a model per table with `@Table`, a `@DatabaseService` with a `table` operation
 *   per table, and an `@SqlQuery` operation per metric at its grain. They use Orbital's JDBC annotations.
 *
 * Vocabulary and bindings are two packages, or one, as the profile's [ImportProfile.packaging] says.
 */
class AutoOntologyTaxiGenerator(private val profile: ImportProfile) {

   fun generate(snapshot: AutoOntologySnapshot): ExportResult = Export(snapshot, profile).run()

   private class Export(private val snapshot: AutoOntologySnapshot, private val profile: ImportProfile) {
      private val messages = mutableListOf<Message>()
      private val catalog = Catalog(snapshot.modelExport, profile.skipDatabases.toSet())

      /** Terms over at least one catalogued table: those over skipped databases are left out. */
      private val terms = snapshot.terms.filter { term ->
         term.detail?.tables.orEmpty().any { it.id in catalog.tableKeyById }
      }
      private val attributeByColumn: Map<String, Pair<AoTerm, AoColumnAttribute>> = buildMap {
         terms.forEach { term ->
            term.columnAttributes.forEach { attribute ->
               val column = attribute.primaryColumn?.id?.let { catalog.columnKeyById[it] }
               if (column != null && column !in this) put(column, term to attribute)
            }
         }
      }
      private val termByTable: Map<String, AoTerm> = buildMap {
         terms.forEach { term ->
            term.detail?.tables.orEmpty().mapNotNull { catalog.tableKeyById[it.id] }.forEach { if (it !in this) put(it, term) }
         }
      }

      private val enumNames = profile.codeLists.flatMap { listOf(it.enum) + it.vocabularies.map { v -> v.enum } }.toSet()
      private val fixedTypes: Map<String, String> = buildMap {
         profile.identities.forEach { identity -> identity.columns.forEach { put(it, identity.type) } }
         putAll(profile.pinned)
         profile.codeLists.forEach { codeList ->
            codeList.canonicalSources.forEach { put(it, codeList.enum) }
            codeList.vocabularies.forEach { vocabulary -> vocabulary.columns.forEach { put(it, vocabulary.enum) } }
         }
      }

      /** Each column's type name, unqualified. */
      private val columnType = mutableMapOf<String, String>()

      /** A generated (not fixed) type name, to the columns it was generated from: more than one is a collision. */
      private val generatedFrom = mutableMapOf<String, MutableSet<String>>()

      private val vocabulary = mutableMapOf<String, Type>()

      fun run(): ExportResult {
         catalog.columns.keys.forEach { columnType[it] = resolveType(it, mutableSetOf()) }
         checkForCollisions()
         buildSemanticTypes()
         val metrics = buildMetricTypes()
         buildEnums()

         val vocabularySources = write(TaxiDocument(vocabulary.values.sortedBy { it.qualifiedName }.toSet(), emptySet()))
         validate(vocabularySources)
         val bindingSources = catalog.databases.flatMap { database -> write(bindings(database, metrics)).toList() }.toMap()
         reportUnpublishedMetrics(metrics)
         return ExportResult(packages(vocabularySources, bindingSources), messages)
      }

      // ---------------------------------------------------------------- vocabulary

      /**
       * A column's type: the one the profile fixes for it; else the type of the column it refers to (Auto Ontology's
       * inferred reference first, then a declared foreign key); else a name from its term and attribute; else, for
       * a column no term describes, a name from its table and column.
       */
      private fun resolveType(column: String, seen: MutableSet<String>): String {
         columnType[column]?.let { return it }
         fixedTypes[column]?.let { return it }
         val attribute = attributeByColumn[column]?.second
         if (seen.add(column)) {
            val references = listOfNotNull(attribute?.let { catalog.semanticForeignKeyTarget[it.id] }) +
               attribute?.referencedColumns.orEmpty().mapNotNull { catalog.columnKeyById[it.id] } +
               listOfNotNull(catalog.foreignKeyTarget[column])
            references.firstOrNull { it != column }?.let { return resolveType(it, seen) }
         }
         val name = attributeByColumn[column]?.let { (term, attr) ->
            val termName = pascal(term.name)
            val attributeName = pascal(attr.name)
            if (attributeName.startsWith(termName)) attributeName else termName + attributeName
         } ?: catalog.columns.getValue(column).let { pascal(it.table.table.name) + pascal(it.column.name) }
         generatedFrom.getOrPut(name) { sortedSetOf() }.add(column)
         return name
      }

      private fun checkForCollisions() {
         val fixedNames = fixedTypes.values.toSet()
         val collisions = generatedFrom.filter { (name, columns) -> columns.size > 1 || name in fixedNames }
         if (collisions.isNotEmpty()) {
            throw AutoOntologyExportException(
               "Different columns would be given the same type name. Give each its own name in the profile's `pinned`, " +
                  "or list them in one of its `identities` if they hold the same thing:\n" +
                  collisions.entries.joinToString("\n") { (name, columns) ->
                     "- $name: ${columns.joinToString(", ")}" + if (name in fixedNames) ", and a type the profile names" else ""
                  }
            )
         }
      }

      private fun buildSemanticTypes() {
         val identities = profile.identities.associateBy { it.type }
         columnType.entries.filter { it.value !in enumNames }.groupBy({ it.value }, { it.key }).forEach { (name, columns) ->
            val primitives = columns.map { primitiveFor(catalog.columns.getValue(it).column.type) }.distinct()
            val primitive = identities[name]?.let { PrimitiveType.fromDeclaration(it.inherits) } ?: primitives.first()
            if (identities[name] == null && primitives.size > 1) {
               warn("$name: its columns have different SQL types (${primitives.joinToString { it.declaration }}); it inherits ${primitive.declaration}")
            }
            val concepts = columns.mapNotNull { attributeByColumn[it] }.distinctBy { it.second.id }
            val doc = identities[name]?.doc
               ?: concepts.firstNotNullOfOrNull { it.second.description }
               ?: columns.firstNotNullOfOrNull { catalog.columns.getValue(it).column.description }
            val annotations = if (concepts.isEmpty()) listOf(AutoOntologyAnnotations.uncatalogued) else {
               concepts.map { (term, attr) -> AutoOntologyAnnotations.concept(term, attr.id, attr.name, attr.certified) } +
                  listOfNotNull(AutoOntologyAnnotations.draft.takeIf { concepts.any { !it.second.certified } })
            }
            vocabulary[name] = semanticType(name, primitive, doc, annotations)
         }
      }

      private data class Metric(val term: AoTerm, val attribute: AoSqlAttribute, val typeName: String, val sql: MetricSql)

      private fun buildMetricTypes(): List<Metric> = terms.flatMap { term ->
         term.sqlAttributes.mapNotNull { attribute ->
            val query = attribute.query ?: return@mapNotNull null
            val name = pascal(attribute.name).let { if (it in vocabulary || it in enumNames) pascal(term.name) + it else it }
            vocabulary[name] = semanticType(
               name, PrimitiveType.DECIMAL, attribute.description,
               listOfNotNull(
                  AutoOntologyAnnotations.concept(term, attribute.id, attribute.name, attribute.certified),
                  AutoOntologyAnnotations.draft.takeIf { !attribute.certified }
               )
            )
            Metric(term, attribute, name, MetricSql.parse(query))
         }
      }

      private fun buildEnums() {
         profile.codeLists.forEach { codeList ->
            val canonical = qualified(codeList.enum)
            // Canonical values are names as the profile writes them, eg Country.GB or SettlementOutcome.settled
            val values = codeList.values?.map { enumValue(canonical, it, it) }
               ?: codeList.valuesWithCodes!!.map { (name, code) -> enumValue(canonical, name, code) }
            vocabulary[codeList.enum] = lenientEnum(canonical, values, docWithColumns(codeList.doc, codeList.canonicalSources))
            val canonicalNames = values.map { it.name }.toSet()
            codeList.vocabularies.forEach { other ->
               val qualifiedName = qualified(other.enum)
               val synonyms = other.map.map { (value, canonicalValue) ->
                  if (canonicalValue !in canonicalNames) {
                     throw AutoOntologyExportException("${other.enum} maps '$value' to '$canonicalValue', which isn't a value of ${codeList.enum}")
                  }
                  enumValue(qualifiedName, pascal(value), value, synonymOf = "$canonical.$canonicalValue")
               }
               vocabulary[other.enum] = lenientEnum(qualifiedName, synonyms, docWithColumns(other.doc, other.columns))
            }
         }
      }

      private fun docWithColumns(doc: String?, columns: List<String>): String? =
         listOfNotNull(doc, columns.takeIf { it.isNotEmpty() }?.let { "Columns: ${it.joinToString(", ")}." }).joinToString("\n").ifEmpty { null }

      // ---------------------------------------------------------------- bindings

      private fun bindings(database: String, metrics: List<Metric>): TaxiDocument {
         val namespace = "${profile.bindingsNamespaceOrDefault}.${identifier(database).lowercase()}"
         val connection = profile.connections[database] ?: database
         val models = mutableListOf<ObjectType>()
         val members = mutableListOf<ServiceMember>()
         catalog.tablesIn(database).forEach { table ->
            val term = termByTable[table.key]
            val modelName = pascal(term?.name ?: table.table.name).let { name ->
               if (models.any { it.qualifiedName == "$namespace.$name" }) name + pascal(table.table.name) else name
            }
            val key = catalog.primaryKey(table.table)
            if (table.table.pk.isEmpty() && key.isNotEmpty()) info("${table.key}: no primary key in the export; took ${key.single()} as the key")
            val fields = table.table.columns.map { column ->
               val isKey = column.name in key
               Field(
                  name = column.name,
                  type = vocabularyType(columnType.getValue("${table.key}.${column.name}")),
                  nullable = column.isNullable && !isKey,
                  annotations = if (isKey) listOf(Annotation("Id")) else emptyList(),
                  compilationUnit = CompilationUnit.unspecified()
               )
            }
            val model = model(
               "$namespace.$modelName", fields, term?.description ?: table.table.description,
               listOf(Annotation(ORBITAL_TABLE, mapOf("connection" to connection, "schema" to table.schema, "table" to table.table.name)))
            )
            models += model
            members += TableMember(table.table.name, emptyList(), ArrayType.of(model), listOf(CompilationUnit.unspecified()))
         }
         metrics.forEach { metric ->
            val sql = metric.sql as? MetricSql.Parsed ?: return@forEach
            val table = catalog.findTable(database, sql.table) ?: return@forEach
            publishedMetrics += metric.attribute.id
            metricOperation(metric, sql, table, namespace)?.let { (resultModel, operation) ->
               models += resultModel
               members += operation
            }
         }
         val service = Service(
            "$namespace.${pascal(database)}Database", members,
            listOf(Annotation(ORBITAL_DATABASE_SERVICE, mapOf("connection" to connection))),
            listOf(CompilationUnit.unspecified())
         )
         return TaxiDocument(models.toSet(), setOf(service))
      }

      private val publishedMetrics = mutableSetOf<String>()

      private fun metricOperation(metric: Metric, sql: MetricSql.Parsed, table: Catalog.CatalogTable, namespace: String): Pair<ObjectType, Operation>? {
         val grainType = profile.metricGrains[metric.attribute.name]
         val grainOfType = grainType?.let { type -> table.table.columns.firstOrNull { columnType["${table.key}.${it.name}"] == type }?.name }
         val grainColumn = grainOfType ?: catalog.primaryKey(table.table).firstOrNull()
         if (grainType != null && grainOfType == null) {
            warn("Metric '${metric.attribute.name}': ${table.key} has no column of its grain $grainType" + (grainColumn?.let { "; published at its key, $it, instead" } ?: ""))
         }
         if (grainColumn == null) {
            warn("Metric '${metric.attribute.name}': ${table.key} has no key, and the profile gives no grain; not published")
            return null
         }
         val grain = vocabularyType(columnType.getValue("${table.key}.$grainColumn"))
         val resultModel = model(
            "$namespace.${metric.typeName}By${pascal(grainColumn)}",
            listOf(
               Field(grainColumn, grain, compilationUnit = CompilationUnit.unspecified()),
               Field(sql.alias, vocabularyType(metric.typeName), nullable = true, compilationUnit = CompilationUnit.unspecified())
            ),
            metric.attribute.description,
            emptyList()
         )
         val operation = Operation(
            name = metric.typeName.replaceFirstChar { it.lowercase() } + "For",
            annotations = listOf(Annotation(ORBITAL_SQL_QUERY, mapOf("sql" to sql.atGrain(grainColumn)))),
            parameters = listOf(Parameter(emptyList(), grain, MetricSql.KEY_PARAMETER, emptyList())),
            returnType = resultModel,
            compilationUnits = listOf(CompilationUnit.unspecified())
         )
         return resultModel to operation
      }

      private fun reportUnpublishedMetrics(metrics: List<Metric>) {
         metrics.filter { it.attribute.id !in publishedMetrics }.forEach { metric ->
            val reason = when (val sql = metric.sql) {
               is MetricSql.Unsupported -> sql.reason
               is MetricSql.Parsed -> "its table ${sql.table} isn't in the catalogue"
            }
            warn("Metric '${metric.attribute.name}' on ${metric.term.name} isn't published as an operation: $reason. Its type ${metric.typeName} is still in the vocabulary.")
         }
      }

      // ---------------------------------------------------------------- packages

      private fun packages(vocabularySources: Map<String, String>, bindingSources: Map<String, String>): List<GeneratedPackage> {
         val annotations = GeneratedPackage(
            AutoOntologyAnnotations.PACKAGE, AutoOntologyAnnotations.VERSION, emptyMap(),
            mapOf("${AutoOntologyAnnotations.NAMESPACE}.taxi" to AutoOntologyAnnotations.taxi)
         )
         val onAnnotations = mapOf(AutoOntologyAnnotations.PACKAGE to AutoOntologyAnnotations.VERSION)
         val vocabularyPackage = profile.packages.vocabulary
         return when (profile.packaging) {
            Packaging.SPLIT -> listOfNotNull(
               annotations,
               GeneratedPackage(vocabularyPackage.name, vocabularyPackage.version, onAnnotations, vocabularySources),
               profile.packages.bindingsOrDefault.takeIf { bindingSources.isNotEmpty() }?.let {
                  GeneratedPackage(it.name, it.version, mapOf(vocabularyPackage.name to vocabularyPackage.version), bindingSources)
               }
            )

            Packaging.SINGLE -> {
               if (bindingSources.isNotEmpty()) {
                  info("${vocabularyPackage.name} holds the bindings, which use Orbital's JDBC annotations, so it can't be published to TaxiHub")
               }
               listOf(annotations, GeneratedPackage(vocabularyPackage.name, vocabularyPackage.version, onAnnotations, vocabularySources + bindingSources))
            }
         }
      }

      /** One file per namespace, named after it. */
      private fun write(document: TaxiDocument): Map<String, String> {
         val header = "// Generated from Auto Ontology (${snapshot.source}, snapshot ${snapshot.takenAt}). Do not edit: regenerate instead.\n"
         return SchemaWriter().generateSchemas(listOf(document), SchemaWriter.ImportLocation.WriteImportsInline)
            .associate { source ->
               val namespace = NAMESPACE_DECLARATION.find(source)?.groupValues?.get(1) ?: error("Generated Taxi has no namespace")
               "$namespace.taxi" to header + source
            }
      }

      private fun validate(vocabularySources: Map<String, String>) {
         val errors = Compiler.forStrings(listOf(AutoOntologyAnnotations.taxi) + vocabularySources.values).validate()
            .filter { it.severity == Severity.ERROR }
         if (errors.isNotEmpty()) {
            throw AutoOntologyExportException("The generated vocabulary doesn't compile:\n" + errors.joinToString("\n") { "- ${it.detailMessage}" })
         }
      }

      // ---------------------------------------------------------------- helpers

      private fun qualified(name: String) = "${profile.namespace}.$name"
      private fun vocabularyType(name: String): Type = vocabulary[name] ?: error("No vocabulary type $name")
      private fun warn(message: String) { messages += Message(Level.WARN, message) }
      private fun info(message: String) { messages += Message(Level.INFO, message) }

      private fun semanticType(name: String, inherits: PrimitiveType, doc: String?, annotations: List<Annotation>) = ObjectType(
         qualified(name),
         ObjectTypeDefinition(
            inheritsFrom = listOf(inherits),
            annotations = annotations.toSet(),
            typeDoc = doc,
            compilationUnit = CompilationUnit.unspecified()
         )
      )

      private fun model(qualifiedName: String, fields: List<Field>, doc: String?, annotations: List<Annotation>) = ObjectType(
         qualifiedName,
         ObjectTypeDefinition(
            fields = fields.toSet(),
            annotations = annotations.toSet(),
            typeKind = TypeKind.Model,
            typeDoc = doc,
            compilationUnit = CompilationUnit.unspecified()
         )
      )

      private fun enumValue(enumName: String, name: String, value: String, synonymOf: String? = null) = EnumValue(
         name = name,
         value = value,
         enumValueQualifiedName = EnumValue.enumValueQualifiedName(QualifiedName.from(enumName), name),
         synonyms = listOfNotNull(synonymOf)
      )

      private fun lenientEnum(qualifiedName: String, values: List<EnumValue>, doc: String?): EnumType {
         val duplicates = values.groupBy { it.name }.filterValues { it.size > 1 }.keys
         if (duplicates.isNotEmpty()) {
            throw AutoOntologyExportException("$qualifiedName would have the same value name more than once: ${duplicates.joinToString()}")
         }
         return EnumType(
            qualifiedName,
            EnumDefinition(
               values = values,
               compilationUnit = CompilationUnit.unspecified(),
               isLenient = true,
               valueType = PrimitiveType.STRING,
               typeDoc = doc
            )
         )
      }
   }

   companion object {
      private const val ORBITAL_TABLE = "com.orbitalhq.jdbc.Table"
      private const val ORBITAL_DATABASE_SERVICE = "com.orbitalhq.jdbc.DatabaseService"
      private const val ORBITAL_SQL_QUERY = "com.orbitalhq.jdbc.SqlQuery"
      private val NAMESPACE_DECLARATION = Regex("""(?m)^\s*namespace\s+([\w.]+)""")

      /** A Taxi type name from Auto Ontology's prose name: "Côte d'Ivoire" becomes CoteDIvoire. */
      internal fun pascal(text: String): String = identifier(text).replaceFirstCharacterIfDigit()

      private fun identifier(text: String): String =
         Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            .split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
            .joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }

      /** The Taxi primitive for a SQL column type. */
      internal fun primitiveFor(sqlType: String?): PrimitiveType {
         val type = sqlType.orEmpty().lowercase().trim()
         return when {
            type.startsWith("bigint") || type.startsWith("int8") || type.startsWith("bigserial") -> PrimitiveType.LONG
            Regex("^(smallint|int|integer|serial|smallserial|tinyint|mediumint)").containsMatchIn(type) -> PrimitiveType.INTEGER
            Regex("^(numeric|decimal|money|number)").containsMatchIn(type) -> PrimitiveType.DECIMAL
            Regex("^(double|float|real)").containsMatchIn(type) -> PrimitiveType.DOUBLE
            type.startsWith("timestamp") && (type.contains("with time zone") || type.startsWith("timestamptz")) -> PrimitiveType.INSTANT
            type.startsWith("timestamp") || type.startsWith("datetime") -> PrimitiveType.DATE_TIME
            type.startsWith("date") -> PrimitiveType.LOCAL_DATE
            type.startsWith("time") -> PrimitiveType.TIME
            type.startsWith("bool") -> PrimitiveType.BOOLEAN
            else -> PrimitiveType.STRING
         }
      }
   }
}
