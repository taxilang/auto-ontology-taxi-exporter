package lang.taxi.formats.autoontology

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.datatest.withData
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import lang.taxi.TaxiDocument
import lang.taxi.generators.Level
import lang.taxi.types.ObjectType
import lang.taxi.types.PrimitiveType

/**
 * A small shop: one database with customers and orders, described by two terms.
 */
private fun shopSnapshot(
   orderAttributeName: String = "Customer",
   sqlAttributeSql: String = "SELECT SUM(total) AS revenue FROM sales.orders WHERE status = 'paid'",
   extraDatabase: AoDatabase? = null
): AutoOntologySnapshot {
   val customers = AoTable(
      "t-customers", "customers", "People who buy things.", pk = listOf("id"),
      columns = listOf(
         AoColumn("c-customer-id", "id", "integer", isNullable = false, isUnique = true),
         AoColumn("c-customer-name", "name", "character varying"),
      )
   )
   val orders = AoTable(
      "t-orders", "orders", columns = listOf(
         AoColumn("c-order-id", "order_id", "bigint", isNullable = false, isUnique = true),
         AoColumn("c-order-customer", "customer_id", "integer", isNullable = false),
         AoColumn("c-order-total", "total", "numeric(10,2)"),
         AoColumn("c-order-placed", "placed_at", "timestamp with time zone"),
         AoColumn("c-order-note", "order-note", "text"),
      )
   )
   val customer = AoTerm(
      "term-customer", "Customer", "Someone who buys.", "certified", AoTermDetail(listOf(AoTableRef("t-customers"))),
      columnAttributes = listOf(
         AoColumnAttribute("a-customer-id", "Customer ID", "The customer's number.", certified = true, primaryColumn = AoColumnRef("c-customer-id")),
         AoColumnAttribute("a-customer-name", "Name", "What they're called.", certified = false, primaryColumn = AoColumnRef("c-customer-name")),
      )
   )
   val order = AoTerm(
      "term-order", "Order", "A purchase.", "partial", AoTermDetail(listOf(AoTableRef("t-orders"))),
      columnAttributes = listOf(
         AoColumnAttribute("a-order-id", "Order ID", certified = true, primaryColumn = AoColumnRef("c-order-id")),
         AoColumnAttribute("a-order-customer", orderAttributeName, certified = true, primaryColumn = AoColumnRef("c-order-customer")),
         AoColumnAttribute("a-order-total", "Total", certified = true, primaryColumn = AoColumnRef("c-order-total")),
      ),
      sqlAttributes = listOf(AoSqlAttribute("m-revenue", "Revenue", "Paid order totals.", certified = true, sql = sqlAttributeSql))
   )
   return AutoOntologySnapshot(
      source = "http://ao.test", takenAt = "2026-12-09T00:00:00Z", terms = listOf(customer, order),
      modelExport = AoModelExport(
         AoDataLayer(
            databases = listOfNotNull(AoDatabase("db-shop", "postgres", listOf(AoSchema("sales", "shop", listOf(customers, orders)))), extraDatabase),
            foreignKeys = listOf(AoForeignKey("c-order-customer", "c-customer-id"))
         )
      )
   )
}

private fun profile(extra: String = "") = ImportProfile.parse(
   """
   namespace: shop.ontology
   packages { vocabulary { name: "shop/ontology", version: "1.0.0" } }
   sqlAttributeKeys { Revenue: CustomerID }
   $extra
   """.trimIndent()
)

private fun ExportResult.compile(): TaxiDocument = compileOrFail(packages.flatMap { it.sources.values } + orbitalJdbcStub())

class AutoOntologyTaxiGeneratorSpec : DescribeSpec({
   describe("reading Auto Ontology's JSON") {
      it("takes the id for a missing name, and an empty list for a null one, as Auto Ontology's API allows") {
         val snapshot = AutoOntologySnapshot.read(
            """{"source": "s", "taken_at": "t", "model_export": {"data_layer": {"databases": []}},
               "terms": [{"id": "term-1", "name": null, "column_attributes": [{"id": "a-1", "referenced_columns": null}]}]}"""
         )
         snapshot.terms.single().name shouldBe "term-1"
         snapshot.terms.single().columnAttributes.single().let { it.name shouldBe "a-1"; it.referencedColumns shouldBe emptyList() }
      }
   }

   describe("the vocabulary") {
      val result = AutoOntologyTaxiGenerator(profile()).generate(shopSnapshot())
      val doc = result.compile()

      it("gives a column with a foreign key the type of the column it refers to") {
         doc.objectType("shop.ontology.bindings.shop.Order").field("customer_id").type.qualifiedName shouldBe "shop.ontology.CustomerID"
      }

      it("records the Auto Ontology term on each type, and marks uncertified ones as drafts") {
         val name = doc.objectType("shop.ontology.CustomerName")
         name.annotations.map { it.qualifiedName } shouldContainExactly listOf(AutoOntologyAnnotations.CONCEPT, AutoOntologyAnnotations.DRAFT)
         name.annotations.first().parameters["attributeId"] shouldBe "a-customer-name"
         doc.objectType("shop.ontology.OrderTotal").annotations.map { it.qualifiedName } shouldContainExactly listOf(AutoOntologyAnnotations.CONCEPT)
      }

      it("marks a column no term describes as uncatalogued, and names it after its table") {
         doc.objectType("shop.ontology.OrdersPlacedAt").annotations.map { it.qualifiedName } shouldContainExactly listOf(AutoOntologyAnnotations.UNCATALOGUED)
      }

      it("maps SQL column types to Taxi primitives") {
         doc.objectType("shop.ontology.OrderID").basePrimitive shouldBe PrimitiveType.LONG
         doc.objectType("shop.ontology.OrderTotal").basePrimitive shouldBe PrimitiveType.DECIMAL
         doc.objectType("shop.ontology.OrdersPlacedAt").basePrimitive shouldBe PrimitiveType.INSTANT
      }

      it("writes a SQL attribute as a Decimal type") {
         doc.objectType("shop.ontology.Revenue").basePrimitive shouldBe PrimitiveType.DECIMAL
      }
   }

   describe("the bindings") {
      val doc = AutoOntologyTaxiGenerator(profile("connections { shop: shop-postgres }")).generate(shopSnapshot()).compile()

      it("binds each table to its Orbital connection, keyed and nullable as the database says") {
         val order = doc.objectType("shop.ontology.bindings.shop.Order")
         order.annotations.single().parameters shouldBe mapOf("connection" to "shop-postgres", "schema" to "sales", "table" to "orders")
         order.field("order_id").annotations.map { it.qualifiedName } shouldContainExactly listOf("Id")
         order.field("order_id").nullable shouldBe false
         order.field("total").nullable shouldBe true
      }

      it("keeps a column whose name isn't a Taxi identifier") {
         doc.objectType("shop.ontology.bindings.shop.Order").field("order-note").type.qualifiedName shouldBe "shop.ontology.OrdersOrderNote"
      }

      it("warns when a SQL attribute's key type isn't a column of its table, and falls back to the table's primary key") {
         val result = AutoOntologyTaxiGenerator(profile().copy(sqlAttributeKeys = mapOf("Revenue" to "NoSuchType"))).generate(shopSnapshot())
         result.messages.single { it.level == Level.WARN }.message shouldContain "key type NoSuchType"
         result.compile().service("shop.ontology.bindings.shop.ShopDatabase").operation("revenueFor").parameters.single().type.qualifiedName shouldBe "shop.ontology.OrderID"
      }

      it("quotes a key column that isn't lower case, so the database doesn't fold it") {
         val mixedCase = shopSnapshot().let { snapshot ->
            val export = snapshot.modelExport
            snapshot.copy(modelExport = export.copy(dataLayer = export.dataLayer.copy(databases = export.dataLayer.databases.map { db ->
               db.copy(schemas = db.schemas.map { schema ->
                  schema.copy(tables = schema.tables.map { table ->
                     table.copy(columns = table.columns.map { if (it.name == "customer_id") it.copy(name = "CustomerId") else it })
                  })
               })
            })))
         }
         AutoOntologyTaxiGenerator(profile()).generate(mixedCase).compile().service("shop.ontology.bindings.shop.ShopDatabase")
            .operation("revenueFor").annotations.single().parameters["sql"] shouldBe
            "SELECT \"CustomerId\", SUM(total) AS revenue FROM sales.orders WHERE \"CustomerId\" = :key AND (status = 'paid') GROUP BY \"CustomerId\" "
      }

      it("publishes a SQL attribute only against its own database, though another has a table of the same name") {
         val warehouse = AoDatabase("db-warehouse", "postgres", listOf(AoSchema("sales", "warehouse", listOf(
            AoTable("t-w-orders", "orders", columns = listOf(AoColumn("c-w-id", "order_id", "bigint", isNullable = false, isUnique = true), AoColumn("c-w-total", "total", "numeric")))
         ))))
         val doc = AutoOntologyTaxiGenerator(profile()).generate(shopSnapshot(extraDatabase = warehouse)).compile()
         doc.service("shop.ontology.bindings.shop.ShopDatabase").operations.map { it.name } shouldContainExactly listOf("revenueFor")
         doc.service("shop.ontology.bindings.warehouse.WarehouseDatabase").operations shouldHaveSize 0
      }

      it("names each model a term covers apart, however many tables it covers") {
         val base = shopSnapshot()
         fun copyOfCustomers(schema: String) = AoSchema(schema, "shop", listOf(AoTable("t-$schema-customers", "customers", columns = listOf(
            AoColumn("c-$schema-id", "id", "integer", isNullable = false, isUnique = true)
         ))))
         val db = base.modelExport.dataLayer.databases.single()
         val snapshot = base.copy(
            terms = base.terms.map { term ->
               if (term.name != "Customer") term
               else term.copy(detail = AoTermDetail(term.detail!!.tables + AoTableRef("t-archive-customers") + AoTableRef("t-legacy-customers")))
            },
            modelExport = base.modelExport.copy(dataLayer = base.modelExport.dataLayer.copy(
               databases = listOf(db.copy(schemas = db.schemas + copyOfCustomers("archive") + copyOfCustomers("legacy")))
            ))
         )
         val customerKeys = profile("""identities: [{ type: CustomerKey, inherits: Int, columns: [shop.sales.customers.id, shop.archive.customers.id, shop.legacy.customers.id] }]""")
         val models = AutoOntologyTaxiGenerator(customerKeys).generate(snapshot).compile().types
            .map { it.qualifiedName }.filter { it.startsWith("shop.ontology.bindings.shop.Customer") }
         models shouldContainExactlyInAnyOrder listOf(
            "shop.ontology.bindings.shop.Customer", "shop.ontology.bindings.shop.CustomerCustomers", "shop.ontology.bindings.shop.CustomerSalesCustomers"
         )
      }

      it("publishes a SQL attribute for its key") {
         val operation = doc.service("shop.ontology.bindings.shop.ShopDatabase").operation("revenueFor")
         operation.parameters.single().type.qualifiedName shouldBe "shop.ontology.CustomerID"
         operation.annotations.single().parameters["sql"] shouldBe
            "SELECT customer_id, SUM(total) AS revenue FROM sales.orders WHERE customer_id = :key AND (status = 'paid') GROUP BY customer_id"
      }
   }

   describe("packaging") {
      it("splits vocabulary and bindings by default, naming the bindings after the vocabulary") {
         val result = AutoOntologyTaxiGenerator(profile()).generate(shopSnapshot())
         result.packages.map { it.name } shouldContainExactly listOf(AutoOntologyAnnotations.PACKAGE, "shop/ontology", "shop/ontology-bindings")
         result.packages.last().taxiConf shouldContain "\"shop/ontology\""
      }

      it("puts them in one package when asked, and says it can't go on TaxiHub") {
         val result = AutoOntologyTaxiGenerator(profile("packaging: single")).generate(shopSnapshot())
         result.packages.map { it.name } shouldContainExactly listOf(AutoOntologyAnnotations.PACKAGE, "shop/ontology")
         result.packages.last().dependencies shouldBe mapOf(AutoOntologyAnnotations.PACKAGE to AutoOntologyAnnotations.VERSION)
         result.packages.last().taxiConf shouldContain "name: shop/ontology"
         result.packages.last().sources.keys.toList() shouldContainExactly listOf("shop.ontology.taxi", "shop.ontology.bindings.shop.taxi")
         result.messages.single { it.level == Level.INFO && it.message.contains("TaxiHub") }
         result.compile()
      }
   }

   describe("what it won't guess") {
      it("refuses to give two columns the same type name, and says how to fix it") {
         // Without the foreign key to follow, orders.customer_id gets its own name; if its term and attribute are
         // named like the customer table's, that name is CustomerID too.
         val clashing = shopSnapshot().let { snapshot ->
            snapshot.copy(
               modelExport = snapshot.modelExport.copy(dataLayer = snapshot.modelExport.dataLayer.copy(foreignKeys = emptyList())),
               terms = snapshot.terms.map { term ->
                  if (term.name != "Order") term else term.copy(
                     name = "Customer",
                     columnAttributes = term.columnAttributes.map { if (it.id == "a-order-customer") it.copy(name = "Customer ID") else it })
               }
            )
         }
         val error = shouldThrow<AutoOntologyExportException> { AutoOntologyTaxiGenerator(profile()).generate(clashing) }
         error.message shouldContain "CustomerID: shop.sales.customers.id, shop.sales.orders.customer_id"
         error.message shouldContain "pinned"
      }

      withData(
         nameFn = { "warns, and doesn't publish, a SQL attribute that ${it.first}" },
         listOf(
            "doesn't parse" to "SELEKT SUM(total) AS revenue FROM sales.orders",
            "joins tables" to "SELECT SUM(total) AS revenue FROM sales.orders JOIN sales.customers ON true",
            "reads a table that isn't catalogued" to "SELECT SUM(x) AS revenue FROM elsewhere.things",
         )
      ) { (_, sql) ->
         val result = AutoOntologyTaxiGenerator(profile()).generate(shopSnapshot(sqlAttributeSql = sql))
         result.messages.filter { it.level == Level.WARN }.map { it.message }.single() shouldContain "SQL attribute 'Revenue' on Order isn't published"
         result.compile().service("shop.ontology.bindings.shop.ShopDatabase").operations shouldHaveSize 0
      }

      it("leaves out skipped databases") {
         val questions = AoDatabase("db-q", "duckdb", listOf(AoSchema("questions", "orbital", listOf(AoTable("t-q", "q", columns = listOf(AoColumn("c-q", "x", "text")))))))
         val result = AutoOntologyTaxiGenerator(profile("skipDatabases: [orbital]")).generate(shopSnapshot(extraDatabase = questions))
         val doc = result.compile()
         doc.types.map { it.qualifiedName }.filter { it.startsWith("shop.") } shouldContainExactlyInAnyOrder
            AutoOntologyTaxiGenerator(profile()).generate(shopSnapshot()).compile().types.map { it.qualifiedName }.filter { it.startsWith("shop.") }
      }
   }
})
