package lang.taxi.formats.autoontology

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.types.Concept

private const val CONCEPTS = "com.shop/concepts"

/** The Taxi project the shop's reference ontology was written from. */
private val shopConceptsTaxi = """
   namespace shop
   type CustomerId inherits Int
   type CustomerName inherits String
   type OrderId inherits Long
   type Total inherits Decimal
   concept Customer { CustomerId, CustomerName? }
   concept Order { OrderId, CustomerId, Total? }
   concept Sale { Total[] }
""".trimIndent()

private fun attribute(id: String, datatype: String, required: Boolean) = AoReferenceAttribute("row-$id", id, id.substringAfterLast('.'), datatype, required)

/** The reference ontology `taxi-to-ao` writes from [shopConceptsTaxi]. */
private val shopConcepts = AoReferenceOntology(
   "ro-1", CONCEPTS, "1.0.0", listOf(
      AoReferenceTerm("rt-customer", "shop.Customer", "Customer", listOf(attribute("shop.Customer::shop.CustomerId", "integer", true), attribute("shop.Customer::shop.CustomerName", "text", false))),
      AoReferenceTerm("rt-order", "shop.Order", "Order", listOf(
         attribute("shop.Order::shop.OrderId", "bigint", true), attribute("shop.Order::shop.CustomerId", "integer", true), attribute("shop.Order::shop.Total", "numeric", false)
      )),
      AoReferenceTerm("rt-sale", "shop.Sale", "Sale", listOf(attribute("shop.Sale::shop.Total", "numeric[]", true))),
   )
)

private fun match(id: String, status: String = "certified", ontology: String = CONCEPTS) = AoReferenceMatch(ontology, "1.0.0", id, status)

/**
 * The shop, with matches on its terms (by term id) and columns (by column id) in the model export, and the reference
 * ontologies Auto Ontology holds.
 */
private fun matched(
   terms: Map<String, List<AoReferenceMatch>> = emptyMap(),
   columns: Map<String, List<AoReferenceMatch>> = emptyMap(),
   ontologies: List<AoReferenceOntology> = listOf(shopConcepts),
   base: AutoOntologySnapshot = shopSnapshot()
): AutoOntologySnapshot {
   val exportTerms = base.terms.map { term ->
      AoModelTerm(term.id, terms[term.id].orEmpty(), term.columnAttributes.map { AoModelColumnAttribute(it.id, it.primaryColumn?.id, columns[it.primaryColumn?.id].orEmpty()) })
   }
   return base.copy(modelExport = base.modelExport.copy(semanticLayer = AoSemanticLayer(terms = exportTerms)), referenceOntologies = ontologies)
}

/** The Customer term and both its columns certified as shop.Customer. */
private val customerMatches = mapOf("term-customer" to listOf(match("shop.Customer")))
private val customerColumnMatches = mapOf(
   "c-customer-id" to listOf(match("shop.Customer::shop.CustomerId")),
   "c-customer-name" to listOf(match("shop.Customer::shop.CustomerName")),
)

/** The shop with a column attribute on orders.order-note too, so two of its columns can be certified alike. */
private fun shopWithOrderNote(): AutoOntologySnapshot = shopSnapshot().let { snapshot ->
   snapshot.copy(terms = snapshot.terms.map { term ->
      if (term.id != "term-order") term else term.copy(columnAttributes = term.columnAttributes + AoColumnAttribute("a-order-note", "Note", primaryColumn = AoColumnRef("c-order-note")))
   })
}

/** The shop's profile, with the SQL attribute keyed by the certified customer id's type, named in full. */
private val keyedProfile = shopProfile("sqlAttributeKeys { Revenue: shop.CustomerId }")

private fun generate(snapshot: AutoOntologySnapshot, profile: ImportProfile = shopProfile()) = AutoOntologyTaxiGenerator(profile).generate(snapshot)

/** The generated packages compiled with the Taxi project the reference ontology came from, by the real compiler. */
private fun ExportResult.compileWithConcepts(): TaxiDocument = compileOrFail(packages.flatMap { it.sources.values } + orbitalJdbcStub() + shopConceptsTaxi)

private fun TaxiDocument.satisfies(model: String, concept: String) = satisfaction.satisfies(objectType(model), type(concept) as Concept)
private fun TaxiDocument.declaredConcepts(model: String) = objectType(model).declaredSatisfies.map { it.qualifiedName }
private fun ExportResult.warnings() = messages.filter { it.level == Level.WARN }.map { it.message }
/** The notes, without those the shop gets with no matches. */
private fun ExportResult.notes() = messages.filter { it.level == Level.INFO }.map { it.message } - "shop.sales.orders: no primary key in the export; took order_id as the key"

class CertifiedMatchesSpec : DescribeSpec({
   describe("reading matches") {
      it("reads the matches on terms and column attributes in the model export, and the reference ontologies") {
         val snapshot = AutoOntologySnapshot.read(
            """{"source": "s", "taken_at": "t", "terms": [],
               "model_export": {"data_layer": {"databases": []}, "semantic_layer": {"terms": [
                  {"id": "term-1", "matches": [{"ontology": "com.acme/acme-concepts", "version": "0.1.0", "id": "acme.party.Customer", "status": "certified"}],
                   "columns_attributes": [{"id": "a-1", "column_id": "c-1", "matches": [{"ontology": "com.acme/acme-concepts", "version": 1.0, "id": "acme.party.Customer::acme.party.PartyName", "status": "suggested"}]}]}
               ]}},
               "reference_ontologies": [{"id": "ro-1", "name": "com.acme/acme-concepts", "version": "0.1.0", "revision": 3, "term_count": 1, "terms": [
                  {"id": "rt-1", "imported_id": "acme.party.Customer", "name": "Customer", "synonyms": [], "attributes": [
                     {"id": "ra-1", "imported_id": "acme.party.Customer::acme.party.PartyName", "reference_term_id": "rt-1", "name": "Party Name", "datatype": "text", "required": true}
                  ]}
               ]}]}"""
         )
         val term = snapshot.modelExport.semanticLayer.terms.single()
         term.matches.single().let { it.certified shouldBe true; it.id shouldBe "acme.party.Customer" }
         term.columnsAttributes.single().matches.single().let { it.suggested shouldBe true; it.version shouldBe "1.0" }
         snapshot.referenceOntologies.single().terms.single().attributes.single().let { it.importedId shouldBe "acme.party.Customer::acme.party.PartyName"; it.required shouldBe true }
      }

      it("reads a snapshot with no matches or reference ontologies, as older ones are") {
         AutoOntologySnapshot.read("""{"source": "s", "taken_at": "t", "terms": [], "model_export": {"data_layer": {"databases": []}}}""").referenceOntologies.shouldBeEmpty()
      }
   }

   describe("a term and its columns certified as a concept and its members") {
      val result = generate(matched(customerMatches, customerColumnMatches), keyedProfile)
      val doc = result.compileWithConcepts()

      it("types each certified column with the member's type, and generates no vocabulary type for it") {
         val customer = doc.objectType("shop.ontology.bindings.shop.Customer")
         customer.field("id").type.qualifiedName shouldBe "shop.CustomerId"
         customer.field("name").type.qualifiedName shouldBe "shop.CustomerName"
         doc.containsType("shop.ontology.CustomerID") shouldBe false
         doc.containsType("shop.ontology.CustomerName") shouldBe false
      }

      it("keeps each field's nullability and key") {
         val customer = doc.objectType("shop.ontology.bindings.shop.Customer")
         customer.field("id").nullable shouldBe false
         customer.field("id").annotations.map { it.qualifiedName } shouldContainExactly listOf("Id")
         customer.field("name").nullable shouldBe true
      }

      it("gives a column with a foreign key to a certified column the member's type too") {
         doc.objectType("shop.ontology.bindings.shop.Order").field("customer_id").type.qualifiedName shouldBe "shop.CustomerId"
      }

      it("writes the model as satisfying the concept, and Taxi agrees it does") {
         doc.declaredConcepts("shop.ontology.bindings.shop.Customer") shouldContainExactly listOf("shop.Customer")
         doc.satisfies("shop.ontology.bindings.shop.Customer", "shop.Customer") shouldBe true
      }

      it("refers to the concept project's types by name, and doesn't declare them") {
         val sources = result.packages.flatMap { it.sources.values }.joinToString("\n")
         sources shouldContain "model Customer satisfies shop.Customer {"
         sources shouldContain "@Id id : shop.CustomerId"
         sources shouldNotContain "namespace shop {"
      }

      it("makes the bindings depend on the reference ontology's package, at the version matched") {
         result.packages.map { it.name to it.dependencies } shouldContainExactly listOf(
            AutoOntologyAnnotations.PACKAGE to emptyMap(),
            "shop/ontology" to mapOf(AutoOntologyAnnotations.PACKAGE to AutoOntologyAnnotations.VERSION),
            "shop/ontology-bindings" to mapOf("shop/ontology" to "1.0.0", CONCEPTS to "1.0.0"),
         )
         result.packages.last().taxiConf shouldContain "\"$CONCEPTS\" : \"1.0.0\""
      }

      it("warns about nothing") {
         result.warnings().shouldBeEmpty()
      }

      it("puts the dependency on the single package, under packaging: single") {
         generate(matched(customerMatches, customerColumnMatches), shopProfile("packaging: single")).packages.last().dependencies shouldBe
            mapOf(AutoOntologyAnnotations.PACKAGE to AutoOntologyAnnotations.VERSION, CONCEPTS to "1.0.0")
      }

      it("publishes a SQL attribute for a certified key type, named in full in the profile") {
         doc.service("shop.ontology.bindings.shop.ShopDatabase").operation("revenueFor").parameters.single().type.qualifiedName shouldBe "shop.CustomerId"
      }
   }

   describe("when Taxi would refuse satisfies") {
      it("leaves it out, and names the members no column is certified as, but still types the certified columns") {
         val result = generate(matched(mapOf("term-order" to listOf(match("shop.Order"))), mapOf("c-order-total" to listOf(match("shop.Order::shop.Total")))))
         val doc = result.compileWithConcepts()
         doc.declaredConcepts("shop.ontology.bindings.shop.Order").shouldBeEmpty()
         doc.objectType("shop.ontology.bindings.shop.Order").field("total").type.qualifiedName shouldBe "shop.Total"
         result.warnings() shouldContainExactly listOf(
            "shop.sales.orders (term Order) is certified as shop.Order, but isn't written as satisfying it, as Taxi would refuse it: " +
               "no column is certified as its members shop.OrderId, shop.CustomerId. Certify the columns it needs in Auto Ontology, or reject the match."
         )
      }

      it("counts a column typed through a foreign key, as Taxi does") {
         val result = generate(matched(
            customerMatches + ("term-order" to listOf(match("shop.Order"))),
            customerColumnMatches + ("c-order-id" to listOf(match("shop.Order::shop.OrderId")))
         ), keyedProfile)
         result.compileWithConcepts().satisfies("shop.ontology.bindings.shop.Order", "shop.Order") shouldBe true
      }

      it("leaves it out when a required member's column can be empty") {
         val required = shopConcepts.copy(terms = shopConcepts.terms.map { term ->
            if (term.importedId != "shop.Customer") term else term.copy(attributes = term.attributes.map { it.copy(required = true) })
         })
         val result = generate(matched(customerMatches, customerColumnMatches, listOf(required)), keyedProfile)
         result.warnings().single() shouldContain "as Taxi would refuse it: it needs a value of shop.CustomerName, and name can be empty."
         compileOrFail(result.packages.flatMap { it.sources.values } + orbitalJdbcStub() + shopConceptsTaxi.replace("CustomerName?", "CustomerName"))
            .declaredConcepts("shop.ontology.bindings.shop.Customer").shouldBeEmpty()
      }

      it("leaves out only the concept whose member is ambiguous: several columns gather into a T[] member, but not into T?") {
         val result = generate(matched(
            mapOf("term-order" to listOf(match("shop.Order"), match("shop.Sale"))),
            mapOf(
               "c-order-id" to listOf(match("shop.Order::shop.OrderId")),
               "c-order-customer" to listOf(match("shop.Order::shop.CustomerId")),
               "c-order-total" to listOf(match("shop.Order::shop.Total")),
               "c-order-note" to listOf(match("shop.Sale::shop.Total")),
            ),
            base = shopWithOrderNote()
         ), keyedProfile)
         val doc = result.compileWithConcepts()
         doc.declaredConcepts("shop.ontology.bindings.shop.Order") shouldContainExactly listOf("shop.Sale")
         doc.satisfies("shop.ontology.bindings.shop.Order", "shop.Sale") shouldBe true
         result.warnings() shouldContainExactly listOf(
            "shop.sales.orders.order-note is text, but shop.Sale::shop.Total is numeric in com.shop/concepts 1.0.0: they are different Taxi types (String and Decimal). It's typed shop.Total, as certified; check the match.",
            "shop.sales.orders (term Order) is certified as shop.Order, but isn't written as satisfying it, as Taxi would refuse it: " +
               "columns total and order-note are all shop.Total, and Taxi can't tell which one is the concept's shop.Total?. Certify the columns it needs in Auto Ontology, or reject the match.",
         )
      }

      it("writes several concepts as one satisfies list when Taxi accepts each") {
         val result = generate(matched(
            mapOf("term-order" to listOf(match("shop.Order"), match("shop.Sale"))),
            mapOf("c-order-id" to listOf(match("shop.Order::shop.OrderId")), "c-order-customer" to listOf(match("shop.Order::shop.CustomerId")), "c-order-total" to listOf(match("shop.Order::shop.Total")))
         ))
         result.packages.flatMap { it.sources.values }.joinToString() shouldContain "model Order satisfies shop.Order, shop.Sale {"
         val doc = result.compileWithConcepts()
         doc.satisfies("shop.ontology.bindings.shop.Order", "shop.Order") shouldBe true
         doc.satisfies("shop.ontology.bindings.shop.Order", "shop.Sale") shouldBe true
      }

      it("leaves out a concept that isn't a term of its reference ontology") {
         val result = generate(matched(mapOf("term-customer" to listOf(match("shop.Shopper")))))
         result.warnings().single() shouldBe "shop.sales.customers (term Customer) is certified as shop.Shopper, which isn't a term of com.shop/concepts 1.0.0, so it isn't written as satisfying it"
         result.packages.last().dependencies shouldNotContainKey CONCEPTS
      }
   }

   describe("a reference ontology that wasn't read") {
      val result = generate(matched(customerMatches, customerColumnMatches, ontologies = emptyList()), keyedProfile)

      it("still types the certified columns, and writes satisfies unchecked, with a note") {
         val doc = result.compileWithConcepts()
         doc.objectType("shop.ontology.bindings.shop.Customer").field("id").type.qualifiedName shouldBe "shop.CustomerId"
         doc.satisfies("shop.ontology.bindings.shop.Customer", "shop.Customer") shouldBe true
         result.notes() shouldContainExactly listOf(
            "shop.sales.customers (term Customer) is written as satisfying shop.Customer without checking it has the concept's members, as the reference ontology com.shop/concepts 1.0.0 wasn't read from Auto Ontology"
         )
         result.warnings().shouldBeEmpty()
         result.packages.last().dependencies[CONCEPTS] shouldBe "1.0.0"
      }
   }

   describe("matches that aren't certified") {
      it("ignores suggested and rejected matches, and notes how many are suggested") {
         val snapshot = matched(
            mapOf("term-order" to listOf(match("shop.Order", "suggested")), "term-customer" to listOf(match("shop.Customer", "rejected"))),
            mapOf("c-order-id" to listOf(match("shop.Order::shop.OrderId", "rejected")), "c-order-total" to listOf(match("shop.Order::shop.Total", "suggested")))
         )
         val result = generate(snapshot)
         result.packages shouldBe generate(shopSnapshot()).packages
         result.notes() shouldContainExactly listOf("2 suggested matches to reference ontologies aren't used, as only certified ones are: review them in Auto Ontology")
      }

      it("says so in the singular for one") {
         generate(matched(mapOf("term-order" to listOf(match("shop.Order", "suggested"))))).notes() shouldContainExactly
            listOf("1 suggested match to a reference ontology isn't used, as only certified ones are: review it in Auto Ontology")
      }

      it("warns about, and ignores, a certified match that doesn't name a Taxi concept or member") {
         val result = generate(matched(mapOf("term-order" to listOf(match("Order (sales)"))), mapOf("c-order-total" to listOf(match("shop.Total")))))
         result.packages shouldBe generate(shopSnapshot()).packages
         result.warnings() shouldContainExactly listOf(
            "shop.sales.orders.total is certified as shop.Total in com.shop/concepts, which isn't a Taxi concept member (Concept::Type); the match isn't used",
            "Term term-order is certified as Order (sales) in com.shop/concepts, which isn't a Taxi name; the match isn't used",
         )
      }
   }

   describe("what it won't guess") {
      it("refuses a column the profile also gives a type, naming both") {
         val snapshot = matched(columns = mapOf("c-customer-id" to listOf(match("shop.Customer::shop.CustomerId")), "c-customer-name" to listOf(match("shop.Customer::shop.CustomerName"))))
         val profile = shopProfile(
            """
            pinned { "shop.sales.customers.name": FullName }
            identities: [{ type: CustomerKey, inherits: Int, columns: [shop.sales.customers.id] }]
            """.trimIndent()
         )
         shouldThrow<AutoOntologyExportException> { generate(snapshot, profile) }.message shouldBe
            "A certified match and the profile both say what type these columns are. Take each out of the profile, or reject its match in Auto Ontology:\n" +
            "- shop.sales.customers.id: certified as shop.Customer::shop.CustomerId, and the profile's identity CustomerKey lists it\n" +
            "- shop.sales.customers.name: certified as shop.Customer::shop.CustomerName, and the profile pins it as FullName"
      }

      it("refuses a column a code list holds the values of") {
         val snapshot = matched(columns = mapOf("c-customer-name" to listOf(match("shop.Customer::shop.CustomerName"))))
         val profile = shopProfile(
            """codeLists: [{ enum: Name, values: [A], vocabularies: [{ enum: CrmName, columns: [shop.sales.customers.name], map: { a: A } }] }]"""
         )
         shouldThrow<AutoOntologyExportException> { generate(snapshot, profile) }.message shouldContain
            "- shop.sales.customers.name: certified as shop.Customer::shop.CustomerName, and the profile's code list CrmName holds its values"
      }

      it("refuses a column certified as members of different types") {
         val snapshot = matched(columns = mapOf("c-order-total" to listOf(match("shop.Order::shop.Total"), match("other.Thing::other.Amount", ontology = "com.other/concepts"))))
         shouldThrow<AutoOntologyExportException> { generate(snapshot) }.message shouldBe
            "These columns are certified as concept members of different types. Reject all but one match of each in Auto Ontology:\n" +
            "- shop.sales.orders.total: shop.Order::shop.Total, other.Thing::other.Amount"
      }

      it("takes a column certified as the same type in two ontologies") {
         val snapshot = matched(columns = mapOf("c-order-total" to listOf(match("shop.Order::shop.Total"), match("shop.Sale::shop.Total"))))
         generate(snapshot).compileWithConcepts().objectType("shop.ontology.bindings.shop.Order").field("total").type.qualifiedName shouldBe "shop.Total"
      }
   }
})
