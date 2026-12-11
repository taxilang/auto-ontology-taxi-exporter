package lang.taxi.formats.autoontology.cli

import com.beust.jcommander.JCommander
import com.beust.jcommander.Parameter
import com.beust.jcommander.ParameterException
import lang.taxi.formats.autoontology.AutoOntologyExportException
import lang.taxi.formats.autoontology.AutoOntologySnapshot
import lang.taxi.formats.autoontology.AutoOntologyTaxiGenerator
import lang.taxi.formats.autoontology.GeneratedPackage
import lang.taxi.formats.autoontology.ImportProfile
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonMappingException
import com.typesafe.config.ConfigException
import java.io.IOException
import java.io.PrintStream
import java.net.ConnectException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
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
 *
 * `ao-to-taxi taxi-to-ao ...` runs the other direction instead: see [runTaxiToAo]. It's a command of the same binary,
 * so there's one download per platform, and `ao-to-taxi --profile ...` works as it always has.
 */
fun run(args: Array<String>, env: Map<String, String> = System.getenv(), out: PrintStream = System.out, err: PrintStream = System.err): Int {
   if (args.firstOrNull() == TAXI_TO_AO) return runTaxiToAo(args.copyOfRange(1, args.size), env, out, err)
   val options = Options()
   val commander = JCommander.newBuilder().addObject(options).programName("ao-to-taxi").build()
   try {
      commander.parse(*args)
      if (options.help) {
         val usage = StringBuilder()
         commander.usageFormatter.usage(usage)
         out.print(usage)
         out.println("\nTo write a Taxi project's concepts as an Auto Ontology reference ontology: ao-to-taxi $TAXI_TO_AO --help")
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
      checkWritable(result.packages, Path.of(options.output))
      result.packages.forEach { pkg ->
         val dir = writePackage(pkg, Path.of(options.output))
         out.println("Wrote ${pkg.name} ${pkg.version} to $dir")
      }
      0
   } catch (e: Exception) {
      err.println(describe(e)); 1
   }
}

/**
 * Writes the package to `<output>/<name after the slash>/`: its `taxi.conf` and `src/`. A previous export of the same
 * package is replaced, so nothing dropped from Auto Ontology is left behind; a directory holding anything else is
 * refused.
 */
fun writePackage(pkg: GeneratedPackage, output: Path): Path {
   val dir = packageDir(pkg, output)
   val taxiConf = dir.resolve("taxi.conf")
   if (dir.exists()) {
      val existingName = if (taxiConf.exists()) NAME.find(taxiConf.readText())?.groupValues?.get(1)?.trim('"') else null
      if (existingName != pkg.name) {
         throw AutoOntologyExportException("$dir exists and isn't a previous export of ${pkg.name}; not overwriting it")
      }
      deleteWithoutFollowingLinks(dir.resolve("src"))
   }
   val src = dir.resolve("src").createDirectories()
   taxiConf.writeText(pkg.taxiConf)
   pkg.sources.forEach { (file, content) -> src.resolve(file).writeText(content) }
   return dir
}

/** Checks every package can be written before any is, so a refusal doesn't leave half an export behind. */
fun checkWritable(packages: List<GeneratedPackage>, output: Path) {
   packages.groupBy { packageDir(it, output) }.values.firstOrNull { it.size > 1 }?.let { clash ->
      throw AutoOntologyExportException("${clash.joinToString(" and ") { it.name }} would be written to the same directory; rename one in the profile")
   }
   packages.forEach { pkg ->
      val dir = packageDir(pkg, output)
      val taxiConf = dir.resolve("taxi.conf")
      if (dir.exists() && (!taxiConf.exists() || NAME.find(taxiConf.readText())?.groupValues?.get(1)?.trim('"') != pkg.name)) {
         throw AutoOntologyExportException("$dir exists and isn't a previous export of ${pkg.name}; not overwriting it")
      }
   }
}

private fun packageDir(pkg: GeneratedPackage, output: Path): Path {
   val name = pkg.name.substringAfter('/')
   if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]*").matches(name) || name.contains("..")) {
      throw AutoOntologyExportException("Package name ${pkg.name} can't be a directory name")
   }
   return output.resolve(name)
}

/** Deletes [path] and what's under it; a symbolic link is removed, never followed. */
private fun deleteWithoutFollowingLinks(path: Path) {
   if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
   Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
      override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult = FileVisitResult.CONTINUE.also { Files.delete(file) }
      override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = FileVisitResult.CONTINUE.also { Files.delete(dir) }
   })
}

/** An error in plain words: what went wrong, without a stack trace. */
internal fun describe(e: Exception): String = when (e) {
   is AutoOntologyExportException, is AutoOntologyException -> e.message.orEmpty()
   is NoSuchFileException -> "No such file: ${e.file}"
   is ConnectException, is HttpConnectTimeoutException -> "Couldn't connect to Auto Ontology: ${e.message ?: e.javaClass.simpleName}"
   is HttpTimeoutException -> "Auto Ontology took too long to answer"
   is ConfigException -> "The profile isn't valid HOCON: ${e.message}"
   is JsonProcessingException -> "Couldn't read ${if (e is JsonMappingException) "the profile or snapshot" else "the input"}: ${e.originalMessage}"
   else -> "${e.javaClass.simpleName}: ${e.message}"
}

private val NAME = Regex("""(?m)^\s*name\s*[:=]\s*(\S+)""")

fun main(args: Array<String>) {
   quietLibraryLogging()
   exitProcess(run(args))
}
