package lang.taxi.formats.autoontology

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * The Acme example end to end: test-fixtures/acme/ao-snapshot.json, exported with src/test/resources/acme-profile.conf,
 * writes exactly the packages in test-fixtures/acme/expected.
 *
 * When a change to the generator changes its output on purpose, rewrite them, and review the diff:
 * `./mvnw test -pl ao-to-taxi-generator -Dtest=AcmeExampleSpec -Dao2taxi.updateExpected=true`
 */
class AcmeExampleSpec : DescribeSpec({
   val result = AutoOntologyTaxiGenerator(acmeProfile()).generate(acmeSnapshot())
   val written = packageFiles(result.packages)
   val expectedDir = acmeFixtures.resolve("expected")
   if (System.getProperty("ao2taxi.updateExpected") == "true") {
      expectedDir.toFile().deleteRecursively()
      written.forEach { (path, content) -> expectedDir.resolve(path).also { it.parent.createDirectories() }.writeText(content) }
   }

   it("writes the annotations, vocabulary and bindings packages, each depending on the one before") {
      result.packages.map { it.name to it.dependencies } shouldContainExactly listOf(
         "org.taxilang/auto-ontology-annotations" to emptyMap(),
         "com.acme/acme-ontology" to mapOf("org.taxilang/auto-ontology-annotations" to AutoOntologyAnnotations.VERSION),
         "com.acme/acme-bindings" to mapOf("com.acme/acme-ontology" to "0.1.0"),
      )
   }

   it("warns about nothing") {
      result.messages.filter { it.level.name == "WARN" }.map { it.message }.shouldBeEmpty()
   }

   it("writes exactly the expected packages") {
      val expected = filesUnder(expectedDir)
      written.keys.sorted() shouldBe expected.keys.sorted()
      written.forEach { (path, content) -> withClue(path) { content shouldBe expected[path] } }
   }
})
