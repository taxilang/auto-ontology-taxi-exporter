package lang.taxi.formats.autoontology

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ImportProfileSpec : DescribeSpec({
   it("defaults the bindings package and namespace from the vocabulary's") {
      val profile = ImportProfile.parse("""namespace: acme.ontology, packages { vocabulary { name: "acme/ontology", version: "1.2.0" } }""")
      profile.packages.bindingsOrDefault shouldBe PackageCoordinates("acme/ontology-bindings", "1.2.0")
      profile.bindingsNamespaceOrDefault shouldBe "acme.ontology.bindings"
      profile.packaging shouldBe Packaging.SPLIT
   }

   it("reads packaging in lower case, as HOCON is usually written") {
      ImportProfile.parse("""namespace: a, packaging: single, packages { vocabulary { name: "a/b", version: "1.0.0" } }""").packaging shouldBe Packaging.SINGLE
   }

   it("rejects a setting it doesn't know, so a typo isn't silently ignored") {
      shouldThrow<Exception> {
         ImportProfile.parse("""namespace: a, packages { vocabulary { name: "a/b", version: "1.0.0" } }, pined { x: Y }""")
      }.message shouldContain "pined"
   }

   it("needs exactly one source of a code list's values") {
      shouldThrow<Exception> {
         ImportProfile.parse("""namespace: a, packages { vocabulary { name: "a/b", version: "1.0.0" } }, codeLists: [ { enum: Status } ]""")
      }.message shouldContain "exactly one of values or valuesWithCodes"
   }
})
