package lang.taxi.formats.autoontology.cli

import com.beust.jcommander.JCommander
import com.beust.jcommander.Parameter
import com.beust.jcommander.ParameterException
import lang.taxi.formats.autoontology.ReferenceOntologyGenerator
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** The command name that picks taxi-to-ao: `ao-to-taxi taxi-to-ao ...` */
internal const val TAXI_TO_AO = "taxi-to-ao"

class TaxiToAoOptions {
   @Parameter(names = ["--project"], required = true, description = "The Taxi project: the directory holding its taxi.conf")
   var project: String = ""

   @Parameter(names = ["--output"], description = "Write the reference ontology (YAML) to this file. Needs --output, --url, or both")
   var output: String? = null

   @Parameter(names = ["--url"], description = "Import the reference ontology into this Auto Ontology server, eg https://ao.example.com")
   var url: String? = null

   @Parameter(names = ["--replace"], description = "With --url: replace the reference ontology Auto Ontology holds, updating what changed and removing what's gone. Without it, only adds")
   var replace: Boolean = false

   @Parameter(names = ["--api-key-env"], description = "The environment variable holding the Auto Ontology API token")
   var apiKeyEnv: String = "AO_API_KEY"

   @Parameter(names = ["--help", "-h"], help = true, description = "Show this help")
   var help: Boolean = false
}

/**
 * `ao-to-taxi taxi-to-ao --project acme-concepts/ --output reference-ontology.yaml --url https://ao.example.com`
 *
 * Writes a Taxi project's concepts as an Auto Ontology reference ontology, to a file, or into Auto Ontology, or both.
 * [args] are those after `taxi-to-ao`. Returns the exit code: 0 when it worked, 1 when it failed, 2 for a usage error.
 */
fun runTaxiToAo(args: Array<String>, env: Map<String, String>, out: PrintStream, err: PrintStream): Int {
   val options = TaxiToAoOptions()
   val commander = JCommander.newBuilder().addObject(options).programName("ao-to-taxi $TAXI_TO_AO").build()
   try {
      commander.parse(*args)
      if (options.help) {
         val usage = StringBuilder()
         commander.usageFormatter.usage(usage)
         out.print(usage)
         return 0
      }
      // JCommander 2.0 doesn't enforce required = true
      if (options.project.isEmpty()) throw ParameterException("Give --project: the directory holding the Taxi project's taxi.conf")
      if (options.output == null && options.url == null) throw ParameterException("Give --output, --url, or both")
      if (options.replace && options.url == null) throw ParameterException("--replace needs --url")
   } catch (e: ParameterException) {
      err.println("${e.message}\nRun ao-to-taxi $TAXI_TO_AO --help for the options.")
      return 2
   }
   return try {
      // Checked first, so a missing token doesn't wait for the project to compile
      val apiKey = options.url?.let { env[options.apiKeyEnv] ?: throw AutoOntologyException("Set ${options.apiKeyEnv} to an Auto Ontology API token") }
      val result = ReferenceOntologyGenerator().generate(Path.of(options.project))
      result.messages.forEach { err.println("${it.level}: ${it.message}") }
      val ontology = result.ontology
      val yaml = ontology.toYaml()
      options.output?.let { output ->
         val file = Path.of(output)
         file.toAbsolutePath().parent.createDirectories()
         file.writeText(yaml)
         out.println("Wrote ${ontology.name} ${ontology.version} (${ontology.terms.size} terms) to $file")
      }
      options.url?.let { url ->
         val summary = AutoOntologyClient(url, apiKey!!).importReferenceOntology(yaml, options.replace)
         val how = if (options.replace) "replaced its copy of ${ontology.name} with ${ontology.version}" else "added ${ontology.name} ${ontology.version}"
         out.println("Auto Ontology $how: ${summary.describe(options.replace)}")
      }
      0
   } catch (e: Exception) {
      err.println(describe(e)); 1
   }
}
