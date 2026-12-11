package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.generators.Message
import lang.taxi.messages.Severity
import lang.taxi.ontology.Cardinality
import lang.taxi.ontology.EffectiveMember
import lang.taxi.packages.TaxiPackageProject
import lang.taxi.packages.TaxiSourcesLoader
import lang.taxi.types.Arrays
import lang.taxi.types.Concept
import lang.taxi.types.EnumType
import lang.taxi.types.ObjectType
import lang.taxi.types.Type
import lang.taxi.types.TypeKind
import org.taxilang.packagemanager.DefaultDependencyFetcherProvider
import org.taxilang.packagemanager.DependencyFetcherProvider
import org.taxilang.packagemanager.NoOpDependencyFetcher
import java.nio.file.Path
import kotlin.io.path.isRegularFile

data class ReferenceOntologyResult(val ontology: ReferenceOntology, val messages: List<Message>)

/**
 * Turns a Taxi project into an Auto Ontology reference ontology:
 * - each concept becomes a term, with all its members, its own and those it inherits, as Auto Ontology has no
 *   hierarchy. The term says in its description what the concept is a kind of;
 * - each member that holds data (`T`, `T?` or `T[]`) becomes an attribute of the term, required for `T` and `T[]` (Taxi
 *   needs at least one value for `T[]`), and with `[]` after the datatype of a `T[]`. Its id is the
 *   concept and member type as Taxi writes a concept member (`acme.Customer::acme.CustomerId`), as Auto Ontology needs
 *   every id in an ontology to be unique, and a type is often a member of several concepts.
 *
 * Only the project's own concepts are written, not those of its dependencies, though their members can be types from
 * a dependency. What a reference ontology can't hold is left out, and reported in the messages: relationships,
 * members that are concepts, and semantic types that are members of no concept. Models, services and the rest are
 * simply not part of a reference ontology.
 *
 * Refuses, rather than guesses, when two concepts would get the same term name, or two members of a concept the same
 * attribute name: Auto Ontology needs them to be unique.
 *
 * [dependencyFetcherProvider] fetches the project's dependencies; by default, from the repositories in its taxi.conf.
 */
class ReferenceOntologyGenerator(
   private val dependencyFetcherProvider: DependencyFetcherProvider = DefaultDependencyFetcherProvider
) {
   /** Reads the Taxi project in [projectDir] (the directory holding its taxi.conf) and its dependencies. */
   fun generate(projectDir: Path): ReferenceOntologyResult {
      val dir = projectDir.toAbsolutePath().normalize()
      if (!dir.resolve("taxi.conf").isRegularFile()) throw AutoOntologyExportException("No taxi.conf in $projectDir")
      // A project with no dependencies needs no repositories
      val sources = TaxiSourcesLoader.loadPackageAndDependencies(dir) { project ->
         if (project.dependencies.isEmpty()) NoOpDependencyFetcher else dependencyFetcherProvider(project)
      }
      val (compilerMessages, document) = Compiler(sources).compileWithMessages()
      val errors = compilerMessages.filter { it.severity == Severity.ERROR }
      if (errors.isNotEmpty()) {
         throw AutoOntologyExportException("${sources.project.name} doesn't compile:\n" + errors.joinToString("\n") { "- ${it.sourceName}: ${it.detailMessage}" })
      }
      val sourceRoot = dir.resolve(sources.project.sourceRoot).normalize()
      val ownSources = sources.sources
         .filter { it.path?.toAbsolutePath()?.normalize()?.startsWith(sourceRoot) == true }
         .map { it.normalizedSourceName }
         .toSet()
      return Conversion(document, sources.project) { type -> type.compilationUnits.any { it.source.normalizedSourceName in ownSources } }.run()
   }

   private class Conversion(
      private val document: TaxiDocument,
      private val project: TaxiPackageProject,
      private val isDeclaredInProject: (Type) -> Boolean
   ) {
      private val messages = mutableListOf<Message>()
      private val concepts = document.types.filterIsInstance<Concept>().filter(isDeclaredInProject).sortedBy { it.qualifiedName }

      fun run(): ReferenceOntologyResult {
         val terms = concepts.map { term(it) }
         checkNames(terms)
         reportSemanticTypesInNoConcept()
         return ReferenceOntologyResult(ReferenceOntology(project.name, project.version, "", terms), messages)
      }

      private fun term(concept: Concept): ReferenceTerm {
         val attributes = document.satisfaction.effectiveMembers(concept).members.mapNotNull { attribute(concept, it) }
         concept.restrictions.forEach { restriction ->
            val target = Arrays.unwrapPossibleArrayType(restriction.targetType).qualifiedName + suffix(Cardinality.of(restriction.targetType, restriction.nullable))
            warn("${concept.qualifiedName}: relationship ${restriction.relationship.qualifiedName} -> $target isn't written, as a reference term can't link to another term")
         }
         concept.participations.forEach { participation ->
            warn("${concept.qualifiedName}: relationship ${participation.relationship.qualifiedName} isn't written, as a reference term can't link to another term")
         }
         val kindOf = concept.inheritsFrom.takeIf { it.isNotEmpty() }?.let { parents -> "A kind of ${plainList(parents.map { nameOf(it) })}." }
         return ReferenceTerm(concept.qualifiedName, nameOf(concept), sentences(concept.typeDoc, kindOf), emptyList(), attributes)
      }

      private fun attribute(concept: Concept, member: EffectiveMember): ReferenceAttribute? {
         val type = member.type
         if (type is Concept) {
            warn("${concept.qualifiedName}: member ${type.qualifiedName}${suffix(member.cardinality)} is a concept, and isn't written, as a reference term can't hold another term")
            return null
         }
         val datatype = type.basePrimitive?.let { datatypeFor(it) } ?: run {
            info("${concept.qualifiedName}: member ${type.qualifiedName} has no primitive type, so its datatype is left empty")
            ""
         }
         val many = member.cardinality == Cardinality.Many
         return ReferenceAttribute(
            id = "${concept.qualifiedName}::${type.qualifiedName}",
            name = nameOf(type),
            description = sentences(memberDoc(concept, type) ?: type.typeDoc, (type as? EnumType)?.let { valuesOf(it) }),
            // A SQL array type name (integer[]), so the export can tell a T[] member from a T member
            datatype = if (many && datatype.isNotEmpty()) "$datatype[]" else datatype,
            required = member.cardinality != Cardinality.ZeroOrOne
         )
      }

      /** The docs written on the member in the concept, or the nearest concept it inherits the member from. */
      private fun memberDoc(concept: Concept, type: Type): String? = lineage(concept).firstNotNullOfOrNull { declaring ->
         declaring.members.firstOrNull { Arrays.unwrapPossibleArrayType(it.type).qualifiedName == type.qualifiedName && !it.typeDoc.isNullOrBlank() }?.typeDoc
      }

      /** The concept, then its parents, then theirs. */
      private fun lineage(concept: Concept): List<Concept> {
         val seen = linkedMapOf(concept.qualifiedName to concept)
         var index = 0
         while (index < seen.size) {
            seen.values.elementAt(index++).inheritsFrom.forEach { seen.putIfAbsent(it.qualifiedName, it) }
         }
         return seen.values.toList()
      }

      /** An enum's values, as a reference attribute has no field for them: "One of: Paid (P), Open (O), Void (V)." */
      private fun valuesOf(enum: EnumType): String =
         "One of: " + enum.values.joinToString(", ") { if (it.value.toString() == it.name) it.name else "${it.name} (${it.value})" } + "."

      private fun checkNames(terms: List<ReferenceTerm>) {
         val termClashes = terms.groupBy { it.name }.filterValues { it.size > 1 }
            .map { (name, clashing) -> "- $name: ${clashing.joinToString(", ") { it.id }}" }
         val attributeClashes = terms.flatMap { term ->
            term.attributes.groupBy { it.name }.filterValues { it.size > 1 }
               .map { (name, clashing) -> "- ${term.id}, $name: ${clashing.joinToString(", ") { it.id.substringAfter("::") }}" }
         }
         val problems = listOfNotNull(
            termClashes.takeIf { it.isNotEmpty() }?.let {
               "Different concepts would be given the same term name, and Auto Ontology needs term names to be unique. Rename one of each:\n" + it.joinToString("\n")
            },
            attributeClashes.takeIf { it.isNotEmpty() }?.let {
               "Different members of a concept would be given the same attribute name, and Auto Ontology needs a term's attribute names to be unique. Rename one of each:\n" + it.joinToString("\n")
            }
         )
         if (problems.isNotEmpty()) throw AutoOntologyExportException(problems.joinToString("\n"))
      }

      /** One line for all of them: a vocabulary can have many. */
      private fun reportSemanticTypesInNoConcept() {
         val members = concepts.flatMap { document.satisfaction.effectiveMembers(it).members }.map { it.type.qualifiedName }.toSet()
         val unused = document.types.filter(isDeclaredInProject)
            .filter { it is EnumType || (it is ObjectType && it.typeKind == TypeKind.Type && it.fields.isEmpty()) }
            .map { it.qualifiedName }
            .filter { it !in members }
            .sorted()
         if (unused.isEmpty()) return
         val shown = unused.take(SHOWN_NAMES).joinToString(", ") + if (unused.size > SHOWN_NAMES) " and ${unused.size - SHOWN_NAMES} more" else ""
         info(
            if (unused.size == 1) "1 semantic type isn't a member of any concept, so isn't written: $shown"
            else "${unused.size} semantic types aren't members of any concept, so aren't written: $shown"
         )
      }

      private fun nameOf(type: Type) = displayName(type.toQualifiedName().typeName)
      private fun suffix(cardinality: Cardinality) = when (cardinality) {
         Cardinality.One -> ""
         Cardinality.ZeroOrOne -> "?"
         Cardinality.Many -> "[]"
      }

      private fun warn(message: String) { messages += Message(Level.WARN, message) }
      private fun info(message: String) { messages += Message(Level.INFO, message) }
   }

   private companion object {
      const val SHOWN_NAMES = 5

      /** The parts that aren't empty, as sentences: "A party that buys from us. A kind of Party." */
      fun sentences(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(" ") { it!!.trim() }

      /** "A", "A and B", "A, B and C" */
      fun plainList(items: List<String>): String =
         if (items.size == 1) items.single() else items.dropLast(1).joinToString(", ") + " and " + items.last()
   }
}
