package lang.taxi.formats.autoontology

import lang.taxi.Compiler
import lang.taxi.TaxiDocument
import lang.taxi.messages.Severity
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * The spike repo this module sits in: its evidence/ snapshots and packages/ are the test fixtures. Relative to the
 * module directory, which Maven (and IntelliJ, by default) runs tests from.
 */
val spikeRoot: Path = Path.of("../..")

fun spikeSnapshot(name: String): AutoOntologySnapshot = AutoOntologySnapshot.read(spikeRoot.resolve("evidence").resolve(name))

fun spikeSources(vararg packages: String): List<String> = packages.flatMap { pkg ->
   Files.walk(spikeRoot.resolve("packages").resolve(pkg).resolve("src")).use { paths ->
      paths.filter { it.extension == "taxi" }.sorted().map { it.readText() }.toList()
   }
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
