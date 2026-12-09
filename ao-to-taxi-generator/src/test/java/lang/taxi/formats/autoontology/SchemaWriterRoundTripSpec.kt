package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.generators.SchemaWriter
import lang.taxi.messages.Severity
import lang.taxi.services.Table
import lang.taxi.types.EnumType
import lang.taxi.types.ObjectType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Phase 0: can Taxi's own SchemaWriter write everything the Python spike (tools/ao2taxi.py) emitted?
 *
 * Compiles the spike's committed packages, writes the compiled document back out with SchemaWriter, compiles that
 * again, and compares the two documents. Anything lost in the round trip is something the exporter can't rely on
 * SchemaWriter for.
 */
class SchemaWriterRoundTripSpec : DescribeSpec({
   val spikePackages = Path.of("../../packages")
   fun taxiSources(pkg: String): List<String> =
      Files.walk(spikePackages.resolve(pkg).resolve("src")).use { paths ->
         paths.filter { it.extension == "taxi" }.sorted().map { it.readText() }.toList()
      }

   val orbitalJdbcStub = SchemaWriterRoundTripSpec::class.java.getResource("/stubs/orbital-jdbc.taxi")!!.readText()
   val originalSources = taxiSources("acme-ontology") + taxiSources("acme-warehouse") + orbitalJdbcStub

   val original: TaxiDocument = compileOrFail(originalSources)
   val written: List<String> = SchemaWriter().generateSchemas(listOf(original))
   val (rewriteErrors, rewritten) = Compiler.forStrings(written).compileWithMessages()

   fun generatedTypes(doc: TaxiDocument) =
      doc.types.filter { it.qualifiedName.startsWith("acme.") }

   describe("the spike's packages, written back out by SchemaWriter") {
      it("compile again without errors") {
         rewriteErrors.filter { it.severity == Severity.ERROR }.map { it.detailMessage }.shouldBeEmpty()
      }

      it("keep every generated type") {
         generatedTypes(rewritten).map { it.qualifiedName }
            .shouldContainExactlyInAnyOrder(generatedTypes(original).map { it.qualifiedName })
      }

      // GAP 1: SchemaWriter writes every enum as `enum`; EnumType.isLenient is never written. Lenient matters: the
      // value-mapping enums (CrmCountryName etc.) rely on it. Fix upstream in taxi-lang's SchemaWriter.
      it("keep lenient on enums").config(enabled = false) {
         val lenient = { doc: TaxiDocument ->
            generatedTypes(doc).filterIsInstance<EnumType>().filter { it.isLenient }.map { it.qualifiedName }.sorted()
         }
         lenient(rewritten) shouldBe lenient(original)
      }

      it("keep enum synonyms") {
         val synonyms = { doc: TaxiDocument ->
            generatedTypes(doc).filterIsInstance<EnumType>().flatMap { enum ->
               enum.values.map { "${enum.qualifiedName}.${it.name} -> ${it.synonyms.map { s -> s.toString() }.sorted()}" }
            }.sorted()
         }
         synonyms(rewritten) shouldBe synonyms(original)
      }

      it("keep the annotations and their arguments on types and fields") {
         val annotations = { doc: TaxiDocument ->
            generatedTypes(doc).flatMap { type ->
               val onType = type.annotations.map { "${type.qualifiedName} @${it.qualifiedName}${it.parameters.toSortedMap()}" }
               val onFields = (type as? ObjectType)?.fields.orEmpty().flatMap { field ->
                  field.annotations.map { "${type.qualifiedName}.${field.name} @${it.qualifiedName}${it.parameters.toSortedMap()}" }
               }
               onType + onFields
            }.sorted()
         }
         annotations(rewritten) shouldBe annotations(original)
      }

      // GAP 2: SchemaWriter indents the continuation lines of a [[ doc ]] and the compiler keeps that indentation, so
      // every round trip adds leading spaces to multi-line docs. Generated output wouldn't be stable across runs.
      it("keep type docs").config(enabled = false) {
         val docs = { doc: TaxiDocument -> generatedTypes(doc).associate { it.qualifiedName to it.typeDoc?.trim() } }
         docs(rewritten) shouldBe docs(original)
      }

      it("keep services, table operations and the @SqlQuery SQL") {
         val services = { doc: TaxiDocument ->
            doc.services.filter { it.qualifiedName.startsWith("acme.") }.flatMap { service ->
               service.members.map { member ->
                  val kind = if (member is Table) "table" else "operation"
                  "${service.qualifiedName} $kind ${member.name} ${member.annotations.map { "@${it.qualifiedName}${it.parameters.toSortedMap()}" }}"
               } + service.annotations.map { "${service.qualifiedName} @${it.qualifiedName}${it.parameters.toSortedMap()}" }
            }.sorted()
         }
         services(rewritten) shouldBe services(original)
      }
   }

   describe("annotation arguments that contain quotes") {
      // Metric SQL routinely holds both kinds of quote: "Billing".invoices WHERE status = 'P'. The Python spike's q()
      // turned double quotes into single ones, silently changing the SQL.
      //
      // Taxi string literals don't process backslash escapes (Literals.stringLiteralValue strips the quotes and keeps
      // the backslashes), so the only literal that can hold both is a triple-quoted one, which the compiler supports.
      val sql = "SELECT SUM(amount) AS total FROM \"Billing\".invoices WHERE status = 'P'"
      val tripleQuote = "\"\"\""
      val source = """
         namespace test {
            annotation SqlQuery { sql : String }
            type Total inherits Decimal
            closed model Revenue { total : Total }
            service Db {
               @SqlQuery(sql = $tripleQuote$sql$tripleQuote)
               operation revenue() : Revenue
            }
         }
      """.trimIndent()

      it("compile from a triple-quoted literal with the SQL unchanged") {
         compileOrFail(listOf(source)).service("test.Db").operation("revenue")
            .annotations.single().parameters["sql"] shouldBe sql
      }

      // GAP 3: SchemaWriter always writes "value" with the content as is, so a value holding a double quote is written
      // as invalid Taxi. It should pick the quoting from the content (", ', then triple quotes).
      it("survive a round trip through SchemaWriter").config(enabled = false) {
         val doc = compileOrFail(listOf(source))
         val (errors, back) = Compiler.forStrings(SchemaWriter().generateSchemas(listOf(doc))).compileWithMessages()
         errors.filter { it.severity == Severity.ERROR }.map { it.detailMessage }.shouldBeEmpty()
         back.service("test.Db").operation("revenue").annotations.single().parameters["sql"] shouldBe sql
      }
   }
})

private fun compileOrFail(sources: List<String>): TaxiDocument {
   val (errors, doc) = Compiler.forStrings(sources).compileWithMessages()
   val fatal = errors.filter { it.severity == Severity.ERROR }
   check(fatal.isEmpty()) { "The input doesn't compile: ${fatal.joinToString("\n") { it.detailMessage }}" }
   return doc
}
