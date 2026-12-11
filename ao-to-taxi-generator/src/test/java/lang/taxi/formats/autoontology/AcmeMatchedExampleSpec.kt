package lang.taxi.formats.autoontology

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.types.Concept
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * The round trip: Taxi concepts to Auto Ontology and back. `taxi-to-ao` wrote test-fixtures/acme-concepts as a reference
 * ontology; Auto Ontology matched the Acme databases' terms and columns to it, and a person certified some matches
 * (test-fixtures/acme-matched/ao-snapshot.json). Exporting that, the bindings reuse the acme-concepts types, and the
 * models whose terms are certified as concepts satisfy them: the real Taxi compiler, given the bindings and the
 * acme-concepts project together, agrees.
 *
 * It also writes exactly the packages in test-fixtures/acme-matched/expected. When a change alters them on purpose,
 * rewrite them, and review the diff:
 * `./mvnw test -pl ao-to-taxi-generator -Dtest=AcmeMatchedExampleSpec -Dao2taxi.updateExpected=true`
 */
class AcmeMatchedExampleSpec : DescribeSpec({
   val result = AutoOntologyTaxiGenerator(acmeMatchedProfile()).generate(acmeMatchedSnapshot())
   val written = packageFiles(result.packages)
   val expectedDir = acmeMatchedFixtures.resolve("expected")
   if (System.getProperty("ao2taxi.updateExpected") == "true") {
      expectedDir.toFile().deleteRecursively()
      written.forEach { (path, content) -> expectedDir.resolve(path).also { it.parent.createDirectories() }.writeText(content) }
   }
   val generatedSources = result.packages.flatMap { it.sources.values }

   /** The generated packages and the acme-concepts project, compiled together by the real Taxi compiler. */
   val doc: TaxiDocument = compileOrFail(generatedSources + orbitalJdbcStub() + acmeConceptsSources())
   fun satisfies(model: String, concept: String) = doc.satisfaction.satisfies(doc.objectType(model), doc.type(concept) as Concept)

   describe("compiled with the acme-concepts project") {
      it("compiles without errors") {
         // compileOrFail fails on any error: reaching here is the check
         doc.containsType("acme.ontology.bindings.billing.Customer") shouldBe true
      }

      it("makes the fully matched customers table satisfy Customer, and so Party, as Taxi decides it") {
         satisfies("acme.ontology.bindings.billing.Customer", "acme.party.Customer") shouldBe true
         satisfies("acme.ontology.bindings.billing.Customer", "acme.party.Party") shouldBe true
      }

      it("doesn't declare satisfies for the invoices table, whose term lacks required members, but keeps its certified types") {
         val invoice = doc.objectType("acme.ontology.bindings.billing.Invoice")
         invoice.declaredSatisfies.shouldBeEmpty()
         invoice.field("inv_id").type.qualifiedName shouldBe "acme.billing.InvoiceId"
         invoice.field("amount_usd").type.qualifiedName shouldBe "acme.billing.TotalAmountUsd"
         invoice.field("cust_no").type.qualifiedName shouldBe "acme.party.CustomerId"
         invoice.field("status_cd").type.qualifiedName shouldBe "acme.ontology.InvoiceStatus"
      }

      it("ignores suggested matches: the invoice lines table satisfies nothing and its line id is generated") {
         val lines = doc.objectType("acme.ontology.bindings.billing.InvoiceLineItem")
         lines.declaredSatisfies.shouldBeEmpty()
         lines.field("line_id").type.qualifiedName shouldBe "acme.ontology.InvoiceLineItemLineItemID"
         lines.field("inv_id").type.qualifiedName shouldBe "acme.billing.InvoiceId"
      }

      it("uses an attribute match on a term with no term match") {
         val reps = doc.objectType("acme.ontology.bindings.crm.SalesRepresentative")
         reps.declaredSatisfies.shouldBeEmpty()
         reps.field("full_name").type.qualifiedName shouldBe "acme.sales.FullName"
      }

      it("writes the Account model, which nothing certified is matched to, as the unmatched export does") {
         val unmatched = AutoOntologyTaxiGenerator(acmeProfile()).generate(acmeSnapshot()).packages.flatMap { it.sources.values }
         fun account(sources: List<String>) = sources.single { it.contains("model Account {") }.substringAfter("model Account {").substringBefore("}")
         account(generatedSources) shouldBe account(unmatched)
      }
   }

   describe("the report") {
      it("warns that Invoice isn't written as satisfying its concept, naming the members it lacks") {
         result.messages.filter { it.level == Level.WARN }.map { it.message } shouldContainExactly listOf(
            "billing.billing.invoices (term Invoice) is certified as acme.billing.Invoice, but isn't written as satisfying it, as Taxi would refuse it: " +
               "no column is certified as its members acme.billing.InvoiceStatus, acme.billing.LineItemId[]. Certify the columns it needs in Auto Ontology, or reject the match."
         )
      }

      it("notes the suggested matches it left out") {
         result.messages.filter { it.level == Level.INFO }.map { it.message }.last() shouldBe
            "2 suggested matches to reference ontologies aren't used, as only certified ones are: review them in Auto Ontology"
      }
   }

   describe("the packages") {
      it("makes the bindings depend on acme-concepts, and nothing else on it") {
         result.packages.map { it.name to it.dependencies } shouldContainExactly listOf(
            "org.taxilang/auto-ontology-annotations" to emptyMap(),
            "com.acme/acme-ontology" to mapOf("org.taxilang/auto-ontology-annotations" to AutoOntologyAnnotations.VERSION),
            "com.acme/acme-bindings" to mapOf("com.acme/acme-ontology" to "0.1.0", "com.acme/acme-concepts" to "0.1.0"),
         )
      }

      it("writes exactly the expected packages") {
         val expected = filesUnder(expectedDir)
         written.keys.sorted() shouldBe expected.keys.sorted()
         written.forEach { (path, content) -> withClue(path) { content shouldBe expected[path] } }
      }
   }
})
