package lang.taxi.formats.autoontology.cli

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readText

private data class TaxiToAoRun(val exitCode: Int, val out: String, val err: String) {
   /** The error, printed after any warnings and notes. */
   val error: String get() = err.trim().lines().last()
}

/** `ao-to-taxi taxi-to-ao ...`, in-process. */
private fun taxiToAo(vararg args: String, env: Map<String, String> = emptyMap()): TaxiToAoRun {
   val out = ByteArrayOutputStream()
   val err = ByteArrayOutputStream()
   val code = run(arrayOf("taxi-to-ao", *args), env, PrintStream(out), PrintStream(err))
   return TaxiToAoRun(code, out.toString(), err.toString())
}

class TaxiToAoSpec : DescribeSpec({
   val imports = Imports()
   val server = fakeAutoOntology(imports)
   afterSpec { server.stop(0) }
   val url = "http://127.0.0.1:${server.address.port}"
   beforeEach { imports.received.clear(); imports.refusal = null; imports.summary = null }

   describe("writing the reference ontology") {
      it("writes the Acme concepts as the expected YAML, and reports what it left out") {
         val output = Files.createTempDirectory("taxi-to-ao").resolve("out/reference-ontology.yaml")
         val run = taxiToAo("--project", "$acmeConceptsProject", "--output", "$output")
         run.exitCode shouldBe 0
         output.readText() shouldBe acmeConceptsExpected.readText()
         run.out shouldContain "Wrote com.acme/acme-concepts 0.1.0 (5 terms) to $output"
         run.err shouldContain "WARN: acme.party.Customer: relationship acme.sales.managedBy"
         run.err shouldContain "INFO: 3 semantic types aren't members of any concept"
         imports.received.shouldBeEmpty()
      }
   }

   describe("importing into Auto Ontology") {
      it("posts the YAML to the model import, adding to what Auto Ontology holds, and prints its summary") {
         val run = taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY))
         run.exitCode shouldBe 0
         imports.received shouldHaveSize 1
         imports.received.single().let {
            it.query shouldBe "replace=false"
            it.contentType shouldBe "application/yaml"
            it.body shouldBe acmeConceptsExpected.readText()
         }
         run.out.trim() shouldBe "Auto Ontology added com.acme/acme-concepts 0.1.0: created 5 terms and 26 attributes, and left the 0 terms and 0 attributes it already held as they were"
      }

      it("replaces what Auto Ontology holds given --replace, and says what it updated and removed, certified matches included") {
         imports.summary = """{"summary": {"created": {"reference_terms": 1, "reference_attributes": 2}, "updated": {"reference_terms": 3, "reference_attributes": 4},
            "skipped": {"reference_terms": 1, "reference_attributes": 20},
            "reference_ontology": {"removed": {"reference_terms": 1, "reference_attributes": 5}, "removed_certified_matches": [{"id": "m-1"}, {"id": "m-2"}]}}}"""
         val run = taxiToAo("--project", "$acmeConceptsProject", "--url", url, "--replace", env = mapOf("AO_API_KEY" to API_KEY))
         run.exitCode shouldBe 0
         imports.received.single().query shouldBe "replace=true"
         run.out.trim() shouldBe "Auto Ontology replaced its copy of com.acme/acme-concepts with 0.1.0: created 1 term and 2 attributes, " +
            "updated 3 terms and 4 attributes, and removed 1 term and 5 attributes, and the 2 certified matches to them"
      }

      it("says how many it left alone when only adding") {
         imports.summary = """{"summary": {"created": {"reference_terms": 0, "reference_attributes": 1}, "skipped": {"reference_terms": 5, "reference_attributes": 25}}}"""
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).out.trim() shouldBe
            "Auto Ontology added com.acme/acme-concepts 0.1.0: created 0 terms and 1 attribute, and left the 5 terms and 25 attributes it already held as they were"
      }

      it("writes the file and imports it, given both") {
         val output = Files.createTempFile("reference-ontology", ".yaml")
         taxiToAo("--project", "$acmeConceptsProject", "--output", "$output", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).exitCode shouldBe 0
         imports.received.single().body shouldBe output.readText()
      }

      it("reads the API token from the variable --api-key-env names") {
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, "--api-key-env", "ACME_TOKEN", env = mapOf("ACME_TOKEN" to API_KEY)).exitCode shouldBe 0
      }

      it("prints what Auto Ontology says when it refuses the import") {
         imports.refusal = """{"detail": "Cannot import reference ontology 'com.acme/acme-concepts': more than one reference term is named 'Customer'"}"""
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).let {
            it.exitCode shouldBe 1
            it.error shouldBe "Auto Ontology refused the reference ontology (422): Cannot import reference ontology 'com.acme/acme-concepts': more than one reference term is named 'Customer'"
         }
      }

      it("prints a refusal's details as they came when they aren't a sentence") {
         imports.refusal = """{"detail": [{"loc": ["reference_ontology", "name"], "msg": "Field required"}]}"""
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).err shouldContain "\"msg\":\"Field required\""
         imports.refusal = "Bad gateway"
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to API_KEY)).error shouldBe "Auto Ontology refused the reference ontology (422): Bad gateway"
      }

      it("says when the API token is wrong, or missing") {
         taxiToAo("--project", "$acmeConceptsProject", "--url", url, env = mapOf("AO_API_KEY" to "wrong")).let {
            it.exitCode shouldBe 1
            it.err shouldContain "is the API token right?"
         }
         taxiToAo("--project", "$acmeConceptsProject", "--url", url).let {
            it.exitCode shouldBe 1
            it.err.trim() shouldBe "Set AO_API_KEY to an Auto Ontology API token"
         }
      }
   }

   describe("errors") {
      it("says when there's no Taxi project, and writes nothing") {
         val output = Files.createTempDirectory("taxi-to-ao").resolve("reference-ontology.yaml")
         taxiToAo("--project", "no-such-project", "--output", "$output").let {
            it.exitCode shouldBe 1
            it.err shouldStartWith "No taxi.conf in no-such-project"
         }
         output.exists() shouldBe false
      }

      it("says when Auto Ontology can't be reached") {
         taxiToAo("--project", "$acmeConceptsProject", "--url", "http://127.0.0.1:9", env = mapOf("AO_API_KEY" to "k")).error shouldStartWith "Couldn't connect to Auto Ontology"
      }
   }

   describe("usage") {
      it("needs --output or --url") {
         taxiToAo("--project", "$acmeConceptsProject").let { it.exitCode shouldBe 2; it.err shouldContain "Give --output, --url, or both" }
      }

      it("needs --url for --replace") {
         taxiToAo("--project", "$acmeConceptsProject", "--output", "out.yaml", "--replace").let { it.exitCode shouldBe 2; it.err shouldContain "--replace needs --url" }
      }

      it("needs --project") {
         taxiToAo("--output", "out.yaml").let { it.exitCode shouldBe 2; it.err shouldContain "Give --project" }
      }

      it("prints help") {
         taxiToAo("--help").let { it.exitCode shouldBe 0; it.out shouldContain "--project" }
      }

      it("is listed in ao-to-taxi's help") {
         val out = ByteArrayOutputStream()
         run(arrayOf("--help"), emptyMap(), PrintStream(out), PrintStream(ByteArrayOutputStream())) shouldBe 0
         out.toString() shouldContain "ao-to-taxi taxi-to-ao --help"
      }
   }
})
