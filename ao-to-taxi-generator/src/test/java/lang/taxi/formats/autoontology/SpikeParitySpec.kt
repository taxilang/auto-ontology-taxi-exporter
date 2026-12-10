package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import lang.taxi.TaxiDocument
import lang.taxi.services.Table
import lang.taxi.types.EnumType
import lang.taxi.types.ObjectType

/**
 * The generator against the Python exporter it replaces: generated from the spike's last snapshot with the spike's
 * crosswalk (as src/test/resources/acme-profile.conf), the packages say what the spike's committed ones say, and
 * the spike's hand-written packages that depend on them still compile.
 */
class SpikeParitySpec : DescribeSpec({
   val result = AutoOntologyTaxiGenerator(acmeProfile()).generate(spikeSnapshot("ao-snapshot-3-after-drift-and-route-c.json"))
   val generated = compileOrFail(result.packages.flatMap { it.sources.values } + orbitalJdbcStub())
   val spike = compileOrFail(spikeSources("acme-ontology", "acme-warehouse") + orbitalJdbcStub())

   fun acme(doc: TaxiDocument) = doc.types.filter { it.qualifiedName.startsWith("acme.") }

   describe("generated from the spike's snapshot and crosswalk") {
      it("writes the annotations, vocabulary and bindings packages, each depending on the one before") {
         result.packages.map { it.name to it.dependencies } shouldContainExactly listOf(
            "org.taxilang/auto-ontology-annotations" to emptyMap(),
            "com.acme/acme-ontology" to mapOf("org.taxilang/auto-ontology-annotations" to AutoOntologyAnnotations.VERSION),
            "com.acme/acme-warehouse" to mapOf("com.acme/acme-ontology" to "0.1.0"),
         )
      }

      it("warns about nothing") {
         result.messages.filter { it.level.name == "WARN" }.map { it.message }.shouldBeEmpty()
      }

      it("declares the same types as the Python exporter") {
         acme(generated).map { it.qualifiedName }.sorted() shouldBe acme(spike).map { it.qualifiedName }.sorted()
      }

      it("gives each semantic type the same base type") {
         val inherits = { doc: TaxiDocument ->
            acme(doc).filterIsInstance<ObjectType>().filter { it.qualifiedName.startsWith("acme.ontology.") }
               .associate { it.qualifiedName to it.inheritsFrom.map { t -> t.qualifiedName } }
         }
         inherits(generated) shouldBe inherits(spike)
      }

      it("marks the same types as drafts, and records every Auto Ontology attribute the spike recorded") {
         val drafts = { doc: TaxiDocument, draft: String ->
            acme(doc).filter { t -> t.annotations.any { it.qualifiedName == draft } }.map { it.qualifiedName }.sorted()
         }
         drafts(generated, AutoOntologyAnnotations.DRAFT) shouldBe drafts(spike, "ao.Draft")

         val attributeIds = { doc: TaxiDocument, concept: String ->
            acme(doc).flatMap { t -> t.annotations.filter { it.qualifiedName == concept }.map { "${t.qualifiedName} ${it.parameters["attributeId"]}" } }
         }
         // The spike kept only the first attribute behind a shared type (eg CustomerId); this keeps them all, so the
         // spike's are a subset
         attributeIds(generated, AutoOntologyAnnotations.CONCEPT) shouldContainAll attributeIds(spike, "ao.Concept")
      }

      it("writes the same enums: lenient, with the same values and synonyms") {
         // In any order: HOCON objects, which hold a code list's mappings, don't keep the order they're written in
         val enums = { doc: TaxiDocument ->
            acme(doc).filterIsInstance<EnumType>().associate { enum ->
               enum.qualifiedName to (enum.isLenient to enum.values.map { "${it.name}=${it.value} ${it.synonyms.sorted()}" }.sorted())
            }
         }
         enums(generated) shouldBe enums(spike)
      }

      it("binds the same tables, with the same fields, keys and nullability") {
         val models = { doc: TaxiDocument ->
            acme(doc).filterIsInstance<ObjectType>().filter { it.qualifiedName.startsWith("acme.warehouse.") }.associate { model ->
               model.qualifiedName to (model.annotations.map { "@${it.qualifiedName}${it.parameters.toSortedMap()}" } to
                  model.fields.map { "${it.name}: ${it.type.qualifiedName}${if (it.nullable) "?" else ""} ${it.annotations.map { a -> a.qualifiedName }}" })
            }
         }
         models(generated) shouldBe models(spike)
      }

      it("exposes the same table operations and the same SQL attribute queries") {
         val services = { doc: TaxiDocument ->
            doc.services.filter { it.qualifiedName.startsWith("acme.") }.associate { service ->
               service.qualifiedName to service.members.map { member ->
                  val kind = if (member is Table) "table" else "operation"
                  "$kind ${member.name}(${member.parameters.joinToString { "${it.name}: ${it.type.qualifiedName}" }}) : ${member.returnType.qualifiedName} " +
                     member.annotations.map { it.parameters["sql"] }
               }.sorted()
            }
         }
         services(generated) shouldBe services(spike)
      }

      it("still compiles the spike's hand-written packages that depend on it") {
         compileOrFail(result.packages.flatMap { it.sources.values } + orbitalJdbcStub() + resource("stubs/orbital-s3-csv.taxi") + spikeSources("acme-sources", "acme-questions"))
      }
   }
})
