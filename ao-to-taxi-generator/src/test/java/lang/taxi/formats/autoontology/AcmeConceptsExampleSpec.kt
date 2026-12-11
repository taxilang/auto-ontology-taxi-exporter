package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import lang.taxi.generators.Level
import lang.taxi.generators.Message
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The Acme concepts example end to end: the Taxi project in test-fixtures/acme-concepts writes exactly the reference
 * ontology in test-fixtures/acme-concepts/expected/reference-ontology.yaml.
 *
 * When a change alters the output on purpose, rewrite it, and review the diff:
 * `./mvnw test -pl ao-to-taxi-generator -Dtest=AcmeConceptsExampleSpec -Dao2taxi.updateExpected=true`
 */
class AcmeConceptsExampleSpec : DescribeSpec({
   val result = ReferenceOntologyGenerator().generate(acmeConceptsFixtures)
   val expectedFile = acmeConceptsFixtures.resolve("expected/reference-ontology.yaml")
   if (System.getProperty("ao2taxi.updateExpected") == "true") {
      expectedFile.parent.createDirectories()
      expectedFile.writeText(result.ontology.toYaml())
   }

   it("writes a term for each concept") {
      result.ontology.terms.map { it.name } shouldContainExactly listOf("Invoice", "Invoice Line Item", "Customer", "Party", "Sales Representative")
   }

   it("reports the relationship it left out, and the semantic types in no concept") {
      result.messages shouldContainExactly listOf(
         Message(Level.WARN, "acme.party.Customer: relationship acme.sales.managedBy -> acme.sales.SalesRepresentative isn't written, as a reference term can't link to another term"),
         Message(Level.INFO, "3 semantic types aren't members of any concept, so aren't written: acme.billing.SettlementReference, acme.sales.RecognisedRevenue, acme.sales.WorldRegion"),
      )
   }

   it("writes exactly the expected reference ontology") {
      result.ontology.toYaml() shouldBe expectedFile.readText()
   }
})
