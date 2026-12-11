package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.messages.Severity
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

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
