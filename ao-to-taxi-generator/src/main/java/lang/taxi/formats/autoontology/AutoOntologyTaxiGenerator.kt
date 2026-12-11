package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.generators.Message
import lang.taxi.generators.SchemaWriter
import lang.taxi.messages.Severity
import lang.taxi.ontology.Cardinality
import lang.taxi.packages.TaxiPackageProject
import lang.taxi.services.Operation
import lang.taxi.services.Parameter
import lang.taxi.services.Service
import lang.taxi.services.ServiceMember
import lang.taxi.types.Annotation
import lang.taxi.types.ArrayType
import lang.taxi.types.CompilationUnit
import lang.taxi.types.Concept
import lang.taxi.types.ConceptDefinition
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
 *   a type per SQL attribute, and an enum per code list in the profile. Columns the profile says hold one identity share one
 *   type, and a column with a foreign key takes the type of the column it refers to, so joins follow meaning;
 * - the bindings: for each database, a model per table with `@Table`, a `@DatabaseService` with a `table` operation
 *   per table, and an `@SqlQuery` operation per SQL attribute, looked up by its key. They use Orbital's JDBC annotations.
 *
 * Vocabulary and bindings are two packages, or one, as the profile's [ImportProfile.packaging] says.
 *
 * Certified matches to a reference ontology written from a Taxi project (see [ReferenceMatches]) reuse that project's
 * types: a column certified as a concept member is typed with the member's type, and no vocabulary type is generated
 * for it; a model whose term is certified as a concept satisfies it, when Taxi would accept that. The bindings then
 * depend on the project's package.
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

      private val matches = ReferenceMatches(snapshot, catalog, terms.map { it.id }.toSet())

      /** Each column certified as a concept member, to that match. */
      private val memberMatch = sortedMapOf<String, ReferenceMatches.Match>()

      /** The types of concept members that columns are certified as, by qualified name, and a match to each. */
      private val externalTypes = mutableMapOf<String, ObjectType>()
      private val externalMatch = mutableMapOf<String, ReferenceMatches.Match>()

      /** The concepts models are written as satisfying, to their members (empty when they couldn't be checked). */
      private val satisfiedConcepts = sortedMapOf<String, List<ConceptMemberStub>>()

      /** The reference ontologies the bindings use, to the version matched: each is a dependency. */
      private val usedOntologies = sortedMapOf<String, String>()

      /** Each column's type name: unqualified for a vocabulary type, qualified for a concept member's type. */
      private val columnType = mutableMapOf<String, String>()

      /** A generated (not fixed) type name, to the columns it was generated from: more than one is a collision. */
      private val generatedFrom = mutableMapOf<String, MutableSet<String>>()

      private val vocabulary = mutableMapOf<String, Type>()

      fun run(): ExportResult {
         checkMatches()
         catalog.columns.keys.forEach { columnType[it] = resolveType(it, mutableSetOf()) }
         checkForCollisions()
         buildExternalTypes()
         buildSemanticTypes()
         val sqlAttributes = buildSqlAttributeTypes()
         buildEnums()

         val vocabularySources = write(TaxiDocument(vocabulary.values.sortedBy { it.qualifiedName }.toSet(), emptySet()))
         val bindingSources = catalog.databases.flatMap { database -> write(bindings(database, sqlAttributes)).toList() }.toMap()
         validate("vocabulary", vocabularySources.values)
         validate("bindings", vocabularySources.values + bindingSources.values + ORBITAL_JDBC_DECLARATIONS + externalDeclarations())
         reportUnpublishedSqlAttributes(sqlAttributes)
         reportMatchesLeftOut()
         return ExportResult(packages(vocabularySources, bindingSources), messages)
      }

      // ---------------------------------------------------------------- vocabulary

      /**
       * A column's type: the one the profile fixes for it; else the concept member's type it's certified as; else the
       * type of the column it refers to (Auto Ontology's
       * inferred reference first, then a declared foreign key); else a name from its term and attribute; else, for
       * a column no term describes, a name from its table and column.
       */
      private fun resolveType(column: String, seen: MutableSet<String>): String {
         columnType[column]?.let { return it }
         fixedTypes[column]?.let { return it }
         memberMatch[column]?.let { return it.memberType }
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

      // ---------------------------------------------------------------- certified matches

      /**
       * Refuses a column the profile and a certified match both give a type, and a column certified as members of
       * different types: either way, it can't tell which is meant.
       */
      private fun checkMatches() {
         val profileSays = buildMap {
            profile.identities.forEach { identity -> identity.columns.forEach { put(it, "the profile's identity ${identity.type} lists it") } }
            profile.pinned.forEach { (column, name) -> put(column, "the profile pins it as $name") }
            profile.codeLists.forEach { codeList ->
               codeList.canonicalSources.forEach { put(it, "the profile's code list ${codeList.enum} holds its values") }
               codeList.vocabularies.forEach { vocabulary -> vocabulary.columns.forEach { put(it, "the profile's code list ${vocabulary.enum} holds its values") } }
            }
         }
         val withProfile = mutableListOf<String>()
         val ofDifferentTypes = mutableListOf<String>()
         matches.byColumn.toSortedMap().forEach { (column, columnMatches) ->
            if (columnMatches.map { it.memberType }.distinct().size > 1) ofDifferentTypes += "- $column: ${columnMatches.joinToString(", ") { it.id }}"
            profileSays[column]?.let { withProfile += "- $column: certified as ${columnMatches.joinToString(" and ") { it.id }}, and $it" }
            memberMatch[column] = columnMatches.first()
         }
         val problems = listOfNotNull(
            withProfile.takeIf { it.isNotEmpty() }?.let {
               "A certified match and the profile both say what type these columns are. Take each out of the profile, or reject its match in Auto Ontology:\n" + it.joinToString("\n")
            },
            ofDifferentTypes.takeIf { it.isNotEmpty() }?.let {
               "These columns are certified as concept members of different types. Reject all but one match of each in Auto Ontology:\n" + it.joinToString("\n")
            }
         )
         if (problems.isNotEmpty()) throw AutoOntologyExportException(problems.joinToString("\n"))
      }

      /**
       * A stand-in for each concept member type a column is certified as, so fields can refer to it. It isn't written:
       * it's declared by the Taxi project the reference ontology came from. Warns when the column's SQL type and the
       * member's datatype in the reference ontology map to different Taxi primitives.
       */
      private fun buildExternalTypes() {
         memberMatch.forEach { (column, match) ->
            val catalogColumn = catalog.columns.getValue(column).column
            val columnPrimitive = primitiveFor(catalogColumn.type)
            val datatype = matches.attribute(match)?.datatype?.removeSuffix("[]").orEmpty()
            val memberPrimitive = datatype.takeIf { it.isNotEmpty() }?.let { primitiveFor(it) }
            if (memberPrimitive != null && memberPrimitive != columnPrimitive) {
               warn(
                  "$column is ${catalogColumn.type}, but ${match.id} is $datatype in ${match.ontology} ${match.version}: they are " +
                     "different Taxi types (${columnPrimitive.declaration} and ${memberPrimitive.declaration}). It's typed ${match.memberType}, as certified; check the match."
               )
            }
            externalTypes.getOrPut(match.memberType) { semanticType(match.memberType, memberPrimitive ?: columnPrimitive, null, emptyList(), qualify = false) }
            externalMatch.putIfAbsent(match.memberType, match)
         }
      }

      /** A member of a concept a model satisfies, as the reference ontology describes it. */
      private data class ConceptMemberStub(val type: String, val cardinality: Cardinality, val primitive: PrimitiveType)

      /**
       * The concepts the model of [table] satisfies: those its term is certified as, where Taxi would accept it. Taxi
       * checks each member of the concept against the model's fields of its type: `T` needs exactly one that can't be
       * empty, `T?` at most one, and `T[]` at least one. Where it would reject the model, it's written without
       * `satisfies`, with a warning. A concept from a reference ontology that wasn't read can't be checked: it's
       * written, with a note.
       */
      private fun conceptsSatisfied(term: AoTerm, table: Catalog.CatalogTable, fields: List<Field>): List<Concept> {
         val where = "${table.key} (term ${term.name})"
         return matches.byTerm[term.id].orEmpty().distinctBy { it.id }.mapNotNull { match ->
            if (matches.ontology(match) == null) {
               info("$where is written as satisfying ${match.id} without checking it has the concept's members, as the reference ontology ${match.ontology} ${match.version} wasn't read from Auto Ontology")
               satisfiedConcepts.putIfAbsent(match.id, emptyList())
               return@mapNotNull concept(match)
            }
            val referenceTerm = matches.term(match) ?: run {
               warn("$where is certified as ${match.id}, which isn't a term of ${match.ontology} ${match.version}, so it isn't written as satisfying it")
               return@mapNotNull null
            }
            val members = referenceTerm.attributes.filter { it.importedId.contains("::") }.map { attribute ->
               val datatype = attribute.datatype.removeSuffix("[]")
               ConceptMemberStub(attribute.importedId.substringAfter("::"), ReferenceMatches.cardinalityOf(attribute), if (datatype.isEmpty()) PrimitiveType.STRING else primitiveFor(datatype))
            }
            val problems = unsatisfiedMembers(members, fields)
            if (problems.isNotEmpty()) {
               warn("$where is certified as ${match.id}, but isn't written as satisfying it, as Taxi would refuse it: ${problems.joinToString("; ")}. Certify the columns it needs in Auto Ontology, or reject the match.")
               return@mapNotNull null
            }
            satisfiedConcepts[match.id] = members
            concept(match)
         }
      }

      /** Why the [fields] don't provide the concept's [members], as Taxi decides it. Empty when they do. */
      private fun unsatisfiedMembers(members: List<ConceptMemberStub>, fields: List<Field>): List<String> {
         val missing = mutableListOf<String>()
         val problems = mutableListOf<String>()
         members.forEach { member ->
            val ofType = fields.filter { it.type.qualifiedName == member.type }
            val usable = ofType.filter { member.cardinality.rejects(Cardinality.of(it.type, it.nullable), collectionOnly = false) == null }
            val described = ReferenceMatches.describe(member.type, member.cardinality)
            when {
               usable.size > 1 && member.cardinality != Cardinality.Many ->
                  problems += "columns ${plainList(usable.map { it.name })} are all ${member.type}, and Taxi can't tell which one is the concept's $described"
               usable.isEmpty() && ofType.isNotEmpty() && member.cardinality == Cardinality.One ->
                  problems += "it needs a value of ${member.type}, and ${plainList(ofType.map { it.name })} can be empty"
               usable.isEmpty() && member.cardinality != Cardinality.ZeroOrOne -> missing += described
            }
         }
         if (missing.isNotEmpty()) problems.add(0, "no column is certified as ${if (missing.size == 1) "its member" else "its members"} ${missing.joinToString(", ")}")
         return problems
      }

      private fun concept(match: ReferenceMatches.Match): Concept {
         usedOntologies.putIfAbsent(match.ontology, match.version)
         return Concept(match.id, ConceptDefinition(compilationUnit = CompilationUnit.unspecified()))
      }

      /**
       * Declarations of the concepts and member types the bindings refer to, but which the Taxi project the reference
       * ontology came from declares. They're only used to compile the bindings here, and never written. A concept is
       * declared with the members the reference ontology gives it, so compiling also checks the model satisfies it.
       */
      private fun externalDeclarations(): List<String> {
         val types = sortedMapOf<String, PrimitiveType>()
         externalTypes.forEach { (name, type) -> types[name] = type.basePrimitive ?: PrimitiveType.STRING }
         satisfiedConcepts.values.flatten().forEach { types.putIfAbsent(it.type, it.primitive) }
         val declarations = types.map { (name, primitive) -> name to "type ${name.substringAfterLast('.')} inherits ${primitive.qualifiedName}" } +
            satisfiedConcepts.map { (name, members) ->
               name to "concept ${name.substringAfterLast('.')} { ${members.joinToString(", ") { ReferenceMatches.describe(it.type, it.cardinality) }} }"
            }
         return declarations.groupBy({ it.first.substringBeforeLast('.', "") }, { it.second }).map { (namespace, lines) ->
            if (namespace.isEmpty()) lines.joinToString("\n") else "namespace $namespace {\n${lines.joinToString("\n") { "   $it" }}\n}"
         }
      }

      private fun reportMatchesLeftOut() {
         matches.unusable.forEach { warn(it) }
         when (val suggested = matches.suggested) {
            0 -> {}
            1 -> info("1 suggested match to a reference ontology isn't used, as only certified ones are: review it in Auto Ontology")
            else -> info("$suggested suggested matches to reference ontologies aren't used, as only certified ones are: review them in Auto Ontology")
         }
      }

      // ---------------------------------------------------------------- semantic types

      private fun buildSemanticTypes() {
         val identities = profile.identities.associateBy { it.type }
         columnType.entries.filter { it.value !in enumNames && it.value !in externalTypes }.groupBy({ it.value }, { it.key }).forEach { (name, columns) ->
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

      /** [databases]: where the SQL attribute's table can be: the database Auto Ontology names, else those of its term's tables. */
      private data class SqlAttribute(val term: AoTerm, val attribute: AoSqlAttribute, val typeName: String, val sql: SqlAttributeQuery, val databases: Set<String>)

      private fun buildSqlAttributeTypes(): List<SqlAttribute> = terms.flatMap { term ->
         term.sqlAttributes.mapNotNull { attribute ->
            val query = attribute.query ?: return@mapNotNull null
            val name = listOf(pascal(attribute.name), pascal(term.name) + pascal(attribute.name)).firstOrNull { it !in vocabulary && it !in enumNames }
               ?: throw AutoOntologyExportException("SQL attribute '${attribute.name}' on ${term.name} would be named ${pascal(attribute.name)} or ${pascal(term.name)}${pascal(attribute.name)}, and both are taken")
            vocabulary[name] = semanticType(
               name, PrimitiveType.DECIMAL, attribute.description,
               listOfNotNull(
                  AutoOntologyAnnotations.concept(term, attribute.id, attribute.name, attribute.certified),
                  AutoOntologyAnnotations.draft.takeIf { !attribute.certified }
               )
            )
            val databases = attribute.databaseName?.let { setOf(it) }
               ?: term.detail?.tables.orEmpty().mapNotNull { catalog.tableKeyById[it.id] }.map { catalog.tables.getValue(it).database }.toSet()
            SqlAttribute(term, attribute, name, SqlAttributeQuery.parse(query), databases)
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

      private fun bindings(database: String, sqlAttributes: List<SqlAttribute>): TaxiDocument {
         val namespace = "${profile.bindingsNamespaceOrDefault}.${identifier(database).lowercase()}"
         val connection = profile.connections[database] ?: database
         val models = mutableListOf<ObjectType>()
         val members = mutableListOf<ServiceMember>()
         catalog.tablesIn(database).forEach { table ->
            val term = termByTable[table.key]
            val base = pascal(term?.name ?: table.table.name)
            val modelName = listOf(base, base + pascal(table.table.name), base + pascal(table.schema) + pascal(table.table.name))
               .first { name -> models.none { it.qualifiedName == "$namespace.$name" } }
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
            fields.forEach { field -> externalMatch[field.type.qualifiedName]?.let { usedOntologies.putIfAbsent(it.ontology, it.version) } }
            val model = model(
               "$namespace.$modelName", fields, term?.description ?: table.table.description,
               listOf(Annotation(ORBITAL_TABLE, mapOf("connection" to connection, "schema" to table.schema, "table" to table.table.name))),
               term?.let { conceptsSatisfied(it, table, fields) }.orEmpty()
            )
            models += model
            members += TableMember(table.table.name, emptyList(), ArrayType.of(model), listOf(CompilationUnit.unspecified()))
         }
         sqlAttributes.forEach { sqlAttribute ->
            val sql = sqlAttribute.sql as? SqlAttributeQuery.Parsed ?: return@forEach
            if (database !in sqlAttribute.databases) return@forEach
            val table = catalog.findTable(database, sql.table) ?: return@forEach
            publishedSqlAttributes += sqlAttribute.attribute.id
            sqlAttributeOperation(sqlAttribute, sql, table, namespace)?.let { (resultModel, operation) ->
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

      private val publishedSqlAttributes = mutableSetOf<String>()

      private fun sqlAttributeOperation(sqlAttribute: SqlAttribute, sql: SqlAttributeQuery.Parsed, table: Catalog.CatalogTable, namespace: String): Pair<ObjectType, Operation>? {
         val keyTypeName = profile.sqlAttributeKeys[sqlAttribute.attribute.name]
         val keyColumnOfType = keyTypeName?.let { type -> table.table.columns.firstOrNull { columnType["${table.key}.${it.name}"] == type }?.name }
         val keyColumn = keyColumnOfType ?: catalog.primaryKey(table.table).firstOrNull()
         if (keyTypeName != null && keyColumnOfType == null) {
            warn("SQL attribute '${sqlAttribute.attribute.name}': ${table.key} has no column of its key type $keyTypeName" + (keyColumn?.let { "; published at its key, $it, instead" } ?: ""))
         }
         if (keyColumn == null) {
            warn("SQL attribute '${sqlAttribute.attribute.name}': ${table.key} has no primary key, and the profile gives no key; not published")
            return null
         }
         val keyType = vocabularyType(columnType.getValue("${table.key}.$keyColumn"))
         val resultModel = model(
            "$namespace.${sqlAttribute.typeName}By${pascal(keyColumn)}",
            listOf(
               Field(keyColumn, keyType, compilationUnit = CompilationUnit.unspecified()),
               Field(sql.alias, vocabularyType(sqlAttribute.typeName), nullable = true, compilationUnit = CompilationUnit.unspecified())
            ),
            sqlAttribute.attribute.description,
            emptyList()
         )
         val operation = Operation(
            name = sqlAttribute.typeName.replaceFirstChar { it.lowercase() } + "For",
            annotations = listOf(Annotation(ORBITAL_SQL_QUERY, mapOf("sql" to taxiWritable(sql.forKey(keyColumn, table.dialect))))),
            parameters = listOf(Parameter(emptyList(), keyType, SqlAttributeQuery.KEY_PARAMETER, emptyList())),
            returnType = resultModel,
            compilationUnits = listOf(CompilationUnit.unspecified())
         )
         return resultModel to operation
      }

      /**
       * Taxi strings don't process escapes, so SQL holding both kinds of quote is written in triple quotes, which
       * can't end with a double quote (`GROUP BY "CustNo"`). A trailing space doesn't change the SQL, and avoids it.
       */
      private fun taxiWritable(sql: String) = if (sql.endsWith('"')) "$sql " else sql

      private fun reportUnpublishedSqlAttributes(sqlAttributes: List<SqlAttribute>) {
         sqlAttributes.filter { it.attribute.id !in publishedSqlAttributes }.forEach { sqlAttribute ->
            val reason = when (val sql = sqlAttribute.sql) {
               is SqlAttributeQuery.Unsupported -> sql.reason
               is SqlAttributeQuery.Parsed -> "its table ${sql.table} isn't in the catalogue"
            }
            warn("SQL attribute '${sqlAttribute.attribute.name}' on ${sqlAttribute.term.name} isn't published as an operation: $reason. Its type ${sqlAttribute.typeName} is still in the vocabulary.")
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
                  GeneratedPackage(it.name, it.version, mapOf(vocabularyPackage.name to vocabularyPackage.version) + usedOntologies, bindingSources)
               }
            )

            Packaging.SINGLE -> {
               if (bindingSources.isNotEmpty()) {
                  info("${vocabularyPackage.name} holds the bindings, which use Orbital's JDBC annotations, so it can't be published to TaxiHub")
               }
               listOf(annotations, GeneratedPackage(vocabularyPackage.name, vocabularyPackage.version, onAnnotations + usedOntologies, vocabularySources + bindingSources))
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

      /** Compiles what's generated, so a package that wouldn't compile is never written. */
      private fun validate(what: String, sources: Collection<String>) {
         val errors = Compiler.forStrings(listOf(AutoOntologyAnnotations.taxi) + sources).validate()
            .filter { it.severity == Severity.ERROR }
         if (errors.isNotEmpty()) {
            throw AutoOntologyExportException("The generated $what doesn't compile:\n" + errors.joinToString("\n") { "- ${it.detailMessage}" })
         }
      }

      // ---------------------------------------------------------------- helpers

      private fun qualified(name: String) = "${profile.namespace}.$name"
      private fun vocabularyType(name: String): Type = vocabulary[name] ?: externalTypes[name] ?: error("No vocabulary type $name")
      private fun warn(message: String) { messages += Message(Level.WARN, message) }
      private fun info(message: String) { messages += Message(Level.INFO, message) }

      private fun semanticType(name: String, inherits: PrimitiveType, doc: String?, annotations: List<Annotation>, qualify: Boolean = true) = ObjectType(
         if (qualify) qualified(name) else name,
         ObjectTypeDefinition(
            inheritsFrom = listOf(inherits),
            annotations = annotations.toSet(),
            typeDoc = doc,
            compilationUnit = CompilationUnit.unspecified()
         )
      )

      private fun model(qualifiedName: String, fields: List<Field>, doc: String?, annotations: List<Annotation>, satisfies: List<Concept> = emptyList()) = ObjectType(
         qualifiedName,
         ObjectTypeDefinition(
            fields = fields.toSet(),
            annotations = annotations.toSet(),
            typeKind = TypeKind.Model,
            typeDoc = doc,
            compilationUnit = CompilationUnit.unspecified(),
            satisfies = satisfies
         )
      )

      /** "a", "a and b", "a, b and c" */
      private fun plainList(items: List<String>): String =
         if (items.size == 1) items.single() else items.dropLast(1).joinToString(", ") + " and " + items.last()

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
      // Orbital's JDBC connector annotations: keep in step with Orbital's JdbcConnectorTaxi.Annotations
      /** Orbital declares these at runtime; a copy lets the bindings be compiled here. */
      private val ORBITAL_JDBC_DECLARATIONS: String by lazy {
         AutoOntologyTaxiGenerator::class.java.getResource("orbital-jdbc.taxi")!!.readText()
      }
      private const val ORBITAL_TABLE = "com.orbitalhq.jdbc.Table"
      private const val ORBITAL_DATABASE_SERVICE = "com.orbitalhq.jdbc.DatabaseService"
      private const val ORBITAL_SQL_QUERY = "com.orbitalhq.jdbc.SqlQuery"
      private val NAMESPACE_DECLARATION = Regex("""(?m)^\s*namespace\s+([\w.]+)""")
   }
}
