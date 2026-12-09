package lang.taxi.formats.autoontology.cli

import com.beust.jcommander.JCommander
import com.beust.jcommander.Parameter
import com.beust.jcommander.ParameterException
import lang.taxi.formats.autoontology.AutoOntologyExportException
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import lang.taxi.formats.autoontology.AutoOntologyTaxiGenerator
import lang.taxi.formats.autoontology.GeneratedPackage
import lang.taxi.formats.autoontology.ImportProfile
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

class Options {
   @Parameter(names = ["--profile"], required = true, description = "The import profile (HOCON): what Auto Ontology has no field for")
   var profile: String = ""

   @Parameter(names = ["--output"], required = true, description = "The directory to write the packages to, one directory each")
   var output: String = ""

   @Parameter(names = ["--url"], description = "The Auto Ontology server to read from, eg https://ao.example.com. Needs --snapshot or --url")
   var url: String? = null

   @Parameter(names = ["--api-key-env"], description = "The environment variable holding the Auto Ontology API token")
   var apiKeyEnv: String = "AO_API_KEY"

   @Parameter(names = ["--snapshot"], description = "Read a snapshot saved with --save-snapshot instead of a server")
   var snapshot: String? = null

   @Parameter(names = ["--save-snapshot"], description = "Also save what was read from the server to this file, to rerun without it")
   var saveSnapshot: String? = null

   @Parameter(names = ["--help", "-h"], help = true, description = "Show this help")
   var help: Boolean = false
}

/**
 * `ao-to-taxi --profile ao-import.conf --output generated/ --url https://ao.example.com`
 *
 * Returns the exit code: 0 when the packages were written, 1 when the export failed, 2 for a usage error.
 */
fun run(args: Array<String>, env: Map<String, String> = System.getenv(), out: PrintStream = System.out, err: PrintStream = System.err): Int {
   val options = Options()
   val commander = JCommander.newBuilder().addObject(options).programName("ao-to-taxi").build()
   try {
      commander.parse(*args)
      if (options.help) {
         val usage = StringBuilder()
         commander.usageFormatter.usage(usage)
         out.print(usage)
         return 0
      }
      if ((options.url == null) == (options.snapshot == null)) throw ParameterException("Give one of --url or --snapshot")
   } catch (e: ParameterException) {
      err.println("${e.message}\nRun ao-to-taxi --help for the options.")
      return 2
   }
   return try {
      val snapshot = options.snapshot?.let { AutoOntologySnapshot.read(Path.of(it)) } ?: run {
         val apiKey = env[options.apiKeyEnv] ?: throw AutoOntologyException("Set ${options.apiKeyEnv} to an Auto Ontology API token")
         AutoOntologyClient(options.url!!, apiKey).snapshot()
      }
      options.saveSnapshot?.let { Path.of(it).writeText(AutoOntologySnapshot.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot)) }
      val result = AutoOntologyTaxiGenerator(ImportProfile.load(Path.of(options.profile))).generate(snapshot)
      result.messages.forEach { err.println("${it.level}: ${it.message}") }
      result.packages.forEach { pkg ->
         val dir = writePackage(pkg, Path.of(options.output))
         out.println("Wrote ${pkg.name} ${pkg.version} to $dir")
      }
      0
   } catch (e: AutoOntologyExportException) {
      err.println(e.message); 1
   } catch (e: AutoOntologyException) {
      err.println(e.message); 1
   }
}

/**
 * Writes the package to `<output>/<name after the slash>/`: its `taxi.conf` and `src/`. A previous export of the same
 * package is replaced, so nothing dropped from Auto Ontology is left behind; a directory holding anything else is
 * refused.
 */
fun writePackage(pkg: GeneratedPackage, output: Path): Path {
   val dir = output.resolve(pkg.name.substringAfter('/'))
   val taxiConf = dir.resolve("taxi.conf")
   if (dir.exists()) {
      val existingName = if (taxiConf.exists()) NAME.find(taxiConf.readText())?.groupValues?.get(1)?.trim('"') else null
      if (existingName != pkg.name) {
         throw AutoOntologyExportException("$dir exists and isn't a previous export of ${pkg.name}; not overwriting it")
      }
      dir.resolve("src").toFile().deleteRecursively()
   }
   val src = dir.resolve("src").createDirectories()
   taxiConf.writeText(pkg.taxiConf)
   pkg.sources.forEach { (file, content) -> src.resolve(file).writeText(content) }
   return dir
}

private val NAME = Regex("""(?m)^\s*name\s*[:=]\s*(\S+)""")

fun main(args: Array<String>) {
   exitProcess(run(args))
}
