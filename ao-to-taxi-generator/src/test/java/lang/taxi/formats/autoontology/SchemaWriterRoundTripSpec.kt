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

/**
 * The exporter writes its packages with Taxi's SchemaWriter, so this checks SchemaWriter keeps everything they hold.
 *
 * Compiles the Acme example's expected packages, writes the compiled document back out with SchemaWriter, compiles
 * that again, and compares the two documents. Anything lost in the round trip is something the exporter can't rely
 * on SchemaWriter for.
 */
class SchemaWriterRoundTripSpec : DescribeSpec({
   val originalSources = filesUnder(acmeFixtures.resolve("expected")).filterKeys { it.endsWith(".taxi") }.values.toList() + orbitalJdbcStub()

   val original: TaxiDocument = compileOrFail(originalSources)
   val written: List<String> = SchemaWriter().generateSchemas(listOf(original))
   val (rewriteErrors, rewritten) = Compiler.forStrings(written).compileWithMessages()

   fun generatedTypes(doc: TaxiDocument) =
      doc.types.filter { it.qualifiedName.startsWith("acme.") }

   describe("the Acme example's packages, written back out by SchemaWriter") {
      it("compile again without errors") {
         rewriteErrors.filter { it.severity == Severity.ERROR }.map { it.detailMessage }.shouldBeEmpty()
      }

      it("keep every generated type") {
         generatedTypes(rewritten).map { it.qualifiedName }
            .shouldContainExactlyInAnyOrder(generatedTypes(original).map { it.qualifiedName })
      }

      // The value-mapping enums (CrmCountryName etc.) rely on lenient. SchemaWriter didn't write it before Taxi 1.75.
      it("keep lenient on enums") {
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

      // SchemaWriter used to indent the continuation lines of a [[ doc ]], which the compiler kept, so every round
      // trip added leading spaces to multi-line docs and the output wasn't stable across runs.
      it("keep type docs") {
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
      // SQL attribute queries routinely hold both kinds of quote: "Billing".invoices WHERE status = 'P'.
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

      // SchemaWriter picks the quoting from the content (", ', then triple quotes). Before Taxi 1.75 it always wrote
      // "value", so a value holding a double quote came out as invalid Taxi.
      it("survive a round trip through SchemaWriter") {
         val doc = compileOrFail(listOf(source))
         val (errors, back) = Compiler.forStrings(SchemaWriter().generateSchemas(listOf(doc))).compileWithMessages()
         errors.filter { it.severity == Severity.ERROR }.map { it.detailMessage }.shouldBeEmpty()
         back.service("test.Db").operation("revenue").annotations.single().parameters["sql"] shouldBe sql
      }
   }
})
