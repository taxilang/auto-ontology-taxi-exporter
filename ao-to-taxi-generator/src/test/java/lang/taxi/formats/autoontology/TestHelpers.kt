package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.messages.Severity
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The Acme example in test-fixtures/acme at the repo root. Relative to the module directory, which Maven (and
 * IntelliJ, by default) runs tests from.
 */
val acmeFixtures: Path = Path.of("../test-fixtures/acme")

/** What Auto Ontology held for Acme: its terms, attributes and certification, and the model export. */
fun acmeSnapshot(): AutoOntologySnapshot = AutoOntologySnapshot.read(acmeFixtures.resolve("ao-snapshot.json"))

/** Every file of [packages], by its path as ao-to-taxi writes it: `<package>/taxi.conf` and `<package>/src/<file>`. */
fun packageFiles(packages: List<GeneratedPackage>): Map<String, String> = packages.flatMap { pkg ->
   val dir = pkg.name.substringAfter('/')
   listOf("$dir/taxi.conf" to pkg.taxiConf) + pkg.sources.map { (file, content) -> "$dir/src/$file" to content }
}.toMap()

/** Every file under [dir], by its path relative to it. */
fun filesUnder(dir: Path): Map<String, String> = Files.walk(dir).use { paths ->
   paths.filter { Files.isRegularFile(it) }.toList().associate { dir.relativize(it).joinToString("/") to it.readText() }
}

/** The Acme concepts example in test-fixtures/acme-concepts: a Taxi project, and the reference ontology written from it. */
val acmeConceptsFixtures: Path = Path.of("../test-fixtures/acme-concepts")

/** A Taxi project in a new directory: a taxi.conf, and each of [sources] as a file in `src/`. */
fun taxiProject(
   vararg sources: String,
   name: String = "com.example/test",
   version: String = "1.0.0",
   dependencies: Map<String, String> = emptyMap()
): Path {
   val dir = Files.createTempDirectory("taxi-project")
   val dependencyLines = dependencies.entries.joinToString("\n") { (dependency, dependencyVersion) -> "   \"$dependency\": \"$dependencyVersion\"" }
   dir.resolve("taxi.conf").writeText("name: $name\nversion: \"$version\"\nsourceRoot: src/\ndependencies: {\n$dependencyLines\n}\n")
   val src = dir.resolve("src").createDirectories()
   sources.forEachIndexed { index, source -> src.resolve("source$index.taxi").writeText(source) }
   return dir
}

/**
 * The Acme example with certified matches in test-fixtures/acme-matched: the Acme snapshot, with the acme-concepts
 * reference ontology and matches to it, and the packages written from it.
 */
val acmeMatchedFixtures: Path = Path.of("../test-fixtures/acme-matched")

fun acmeMatchedSnapshot(): AutoOntologySnapshot = AutoOntologySnapshot.read(acmeMatchedFixtures.resolve("ao-snapshot.json"))

fun acmeMatchedProfile(): ImportProfile = ImportProfile.parse(resource("acme-matched-profile.conf"))

/** The Taxi sources of the acme-concepts project. */
fun acmeConceptsSources(): List<String> = filesUnder(acmeConceptsFixtures.resolve("src")).values.toList()

fun resource(name: String): String = object {}.javaClass.getResource("/$name")!!.readText()

fun acmeProfile(): ImportProfile = ImportProfile.parse(resource("acme-profile.conf"))

/** Orbital's JDBC annotations, so generated bindings compile without Orbital. */
fun orbitalJdbcStub(): String = resource("lang/taxi/formats/autoontology/orbital-jdbc.taxi")

fun compileOrFail(sources: List<String>): TaxiDocument {
   val (errors, doc) = Compiler.forStrings(sources).compileWithMessages()
   val fatal = errors.filter { it.severity == Severity.ERROR }
   check(fatal.isEmpty()) { "Doesn't compile:\n${fatal.joinToString("\n") { "- ${it.detailMessage}" }}" }
   return doc
}

/**
 * A small shop: one database with customers and orders, described by two terms.
 */
fun shopSnapshot(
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

fun shopProfile(extra: String = "") = ImportProfile.parse(
   """
   namespace: shop.ontology
   packages { vocabulary { name: "shop/ontology", version: "1.0.0" } }
   sqlAttributeKeys { Revenue: CustomerID }
   $extra
   """.trimIndent()
)
