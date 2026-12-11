package lang.taxi.formats.autoontology

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import lang.taxi.generators.Level
import lang.taxi.generators.Message
import lang.taxi.packages.TaxiPackageLoader
import lang.taxi.packages.TaxiPackageProject
import org.taxilang.packagemanager.DependencyFetcher
import java.nio.file.Path

private fun generate(vararg sources: String): ReferenceOntologyResult = ReferenceOntologyGenerator().generate(taxiProject(*sources))

private fun ReferenceOntologyResult.term(id: String): ReferenceTerm = ontology.terms.single { it.id == id }
private fun ReferenceTerm.attribute(typeName: String): ReferenceAttribute = attributes.single { it.id == "$id::$typeName" }

class ReferenceOntologyGeneratorSpec : DescribeSpec({
   describe("the ontology") {
      it("is named and versioned after the Taxi package, with no description") {
         val result = ReferenceOntologyGenerator().generate(taxiProject("namespace demo\ntype Name inherits String\nconcept Thing { Name }", name = "com.acme/vocabulary", version = "2.1.0"))
         result.ontology.name shouldBe "com.acme/vocabulary"
         result.ontology.version shouldBe "2.1.0"
         result.ontology.description shouldBe ""
      }

      it("is written as Auto Ontology's YAML") {
         val project = taxiProject("namespace demo\n[[ A name. ]]\ntype Name inherits String\nconcept Thing { Name }", version = "1.0")
         ReferenceOntologyGenerator().generate(project).ontology.toYaml() shouldBe """
            reference_ontology:
              name: com.example/test
              version: "1.0"
              description: ""
              terms:
                - id: demo.Thing
                  name: Thing
                  description: ""
                  synonyms: []
                  attributes:
                    - id: demo.Thing::demo.Name
                      name: Name
                      description: A name.
                      datatype: text
                      required: true

         """.trimIndent()
      }

      it("is the same each time, terms ordered by id") {
         val project = taxiProject("namespace demo\ntype Name inherits String\nconcept Zebra { Name }\nconcept Aardvark { Name }\nconcept Mole { Name }")
         val first = ReferenceOntologyGenerator().generate(project).ontology
         first.terms.map { it.id } shouldContainExactly listOf("demo.Aardvark", "demo.Mole", "demo.Zebra")
         ReferenceOntologyGenerator().generate(project).ontology.toYaml() shouldBe first.toYaml()
      }
   }

   describe("terms") {
      it("writes a term for each concept, named from its simple name, described by its docs") {
         val result = generate("namespace acme.party\ntype PartyName inherits String\n[[ A person or organisation that can enter into a contract. ]]\nconcept LegalEntity { PartyName }")
         result.term("acme.party.LegalEntity").let {
            it.name shouldBe "Legal Entity"
            it.description shouldBe "A person or organisation that can enter into a contract."
            it.synonyms.shouldBeEmpty()
         }
      }

      it("describes a concept with no docs with an empty string") {
         generate("namespace demo\ntype Name inherits String\nconcept Thing { Name }").term("demo.Thing").description shouldBe ""
      }

      it("writes out the members a concept inherits, as Auto Ontology has no hierarchy, and says what it's a kind of") {
         val result = generate(
            """
            namespace demo
            type PartyName inherits String
            type Email inherits String
            type CustomerId inherits Int
            concept Party { PartyName }
            concept Contactable { Email }
            [[ A party that buys from us. ]]
            concept Customer inherits Party, Contactable { CustomerId }
            concept Vip inherits Customer {}
            """.trimIndent()
         )
         result.term("demo.Customer").let { customer ->
            customer.attributes.map { it.id } shouldContainExactly listOf("demo.Customer::demo.PartyName", "demo.Customer::demo.Email", "demo.Customer::demo.CustomerId")
            customer.description shouldBe "A party that buys from us. A kind of Party and Contactable."
         }
         result.term("demo.Vip").description shouldBe "A kind of Customer."
         result.term("demo.Vip").attributes.size shouldBe 3
      }

      it("uses a member as the concept restates it, when it narrows an inherited one") {
         val result = generate("namespace demo\ntype Phone inherits String\nconcept Person { Phone? }\nconcept Employee inherits Person { Phone }")
         result.term("demo.Person").attribute("demo.Phone").required shouldBe false
         result.term("demo.Employee").attribute("demo.Phone").required shouldBe true
         result.term("demo.Employee").attributes.size shouldBe 1
      }

      it("refuses two concepts that would get the same term name, naming both") {
         val project = taxiProject(
            "namespace acme.crm\ntype Name inherits String\nconcept Customer { Name }",
            "namespace acme.billing\nconcept Customer { acme.crm.Name }"
         )
         shouldThrow<AutoOntologyExportException> { ReferenceOntologyGenerator().generate(project) }.message.let {
            it shouldContain "same term name"
            it shouldContain "Customer: acme.billing.Customer, acme.crm.Customer"
         }
      }
   }

   describe("attributes") {
      it("writes an attribute for each member, its id the concept and member type as Taxi writes a concept member") {
         val attribute = generate("namespace acme.party\n[[ The registered name of the legal entity. ]]\ntype LegalName inherits String\nconcept LegalEntity { LegalName }")
            .term("acme.party.LegalEntity").attributes.single()
         attribute shouldBe ReferenceAttribute(
            id = "acme.party.LegalEntity::acme.party.LegalName",
            name = "Legal Name",
            description = "The registered name of the legal entity.",
            datatype = "text",
            required = true
         )
      }

      it("gives each concept its own attribute ids, as Auto Ontology needs every id in an ontology to be unique") {
         val ontology = generate("namespace demo\ntype Name inherits String\nconcept Person { Name }\nconcept Company { Name }").ontology
         val ids = ontology.terms.map { it.id } + ontology.terms.flatMap { term -> term.attributes.map { it.id } }
         ids.distinct().size shouldBe ids.size
      }

      it("is required for a member T or T[], and not for T?, as Taxi needs at least one field for T[]") {
         val term = generate("namespace demo\ntype A inherits String\ntype B inherits String\ntype C inherits String\nconcept Thing { A, B?, C[] }").term("demo.Thing")
         term.attributes.map { it.required } shouldContainExactly listOf(true, false, true)
      }

      it("marks a T[] member's datatype as a SQL array, so the export can tell it from T") {
         val term = generate("namespace demo\ntype A inherits String\ntype C inherits Int\nconcept Thing { A, C[] }").term("demo.Thing")
         term.attributes.map { it.datatype } shouldContainExactly listOf("text", "integer[]")
      }

      it("takes its datatype from the member type's primitive") {
         val term = generate(
            """
            namespace demo
            type Label inherits String
            type Count inherits Int
            type Amount inherits Decimal
            type Due inherits Date
            type At inherits Instant
            type Flag inherits Boolean
            type Big inherits Long
            type Price inherits Amount
            concept Thing { Label, Count, Amount, Due, At, Flag, Big, Price }
            """.trimIndent()
         ).term("demo.Thing")
         term.attributes.map { it.datatype } shouldContainExactly listOf("text", "integer", "numeric", "date", "timestamp with time zone", "boolean", "bigint", "numeric")
      }

      it("leaves the datatype empty, and says so, for a member type with no primitive") {
         val result = generate("namespace demo\ntype Opaque\nconcept Thing { Opaque }")
         result.term("demo.Thing").attributes.single().datatype shouldBe ""
         result.messages shouldContainExactly listOf(Message(Level.INFO, "demo.Thing: member demo.Opaque has no primitive type, so its datatype is left empty"))
      }

      it("is described by the member's own docs, else its type's") {
         val term = generate("namespace demo\n[[ A name. ]]\ntype Name inherits String\ntype Code inherits String\nconcept Thing {\n[[ What the thing is called. ]]\nName,\nCode\n}").term("demo.Thing")
         term.attribute("demo.Name").description shouldBe "What the thing is called."
         term.attribute("demo.Code").description shouldBe ""
      }

      it("keeps a parent's docs for a member it inherits") {
         val term = generate("namespace demo\ntype Name inherits String\nconcept Party {\n[[ The registered name. ]]\nName\n}\nconcept Customer inherits Party {}").term("demo.Customer")
         term.attribute("demo.Name").description shouldBe "The registered name."
      }

      it("lists an enum's values in its description, with the codes they're written as") {
         val term = generate(
            """
            namespace demo
            [[ Where an invoice is in being paid. ]]
            enum InvoiceStatus { Paid("P"), Open("O"), Void("V") }
            enum Segment { Business, Consumer }
            concept Invoice { InvoiceStatus, Segment }
            """.trimIndent()
         ).term("demo.Invoice")
         term.attribute("demo.InvoiceStatus").let {
            it.description shouldBe "Where an invoice is in being paid. One of: Paid (P), Open (O), Void (V)."
            it.datatype shouldBe "text"
         }
         term.attribute("demo.Segment").description shouldBe "One of: Business, Consumer."
      }

      it("refuses two members of a concept that would get the same attribute name, naming both") {
         val project = taxiProject(
            "namespace acme.crm\ntype CustomerId inherits Int",
            "namespace acme.billing\ntype CustomerId inherits Int\nconcept Invoice { acme.crm.CustomerId, CustomerId }"
         )
         shouldThrow<AutoOntologyExportException> { ReferenceOntologyGenerator().generate(project) }.message.let {
            it shouldContain "same attribute name"
            it shouldContain "acme.billing.Invoice, Customer Id: acme.crm.CustomerId, acme.billing.CustomerId"
         }
      }
   }

   describe("what Auto Ontology can't hold") {
      it("leaves out a concept's relationships, and says so") {
         val result = generate(
            """
            namespace demo
            type Name inherits String
            concept Person { Name }
            concept Company { Name }
            relationship owner -> Person
            relationship isRegulatedBy
            concept Account {
               Name
               owner -> Person
               isRegulatedBy
            }
            concept SavingsAccount inherits Account {}
            """.trimIndent()
         )
         result.term("demo.Account").attributes.map { it.name } shouldContainExactly listOf("Name")
         result.messages shouldContainExactly listOf(
            Message(Level.WARN, "demo.Account: relationship demo.owner -> demo.Person isn't written, as a reference term can't link to another term"),
            Message(Level.WARN, "demo.Account: relationship demo.isRegulatedBy isn't written, as a reference term can't link to another term"),
         )
      }

      it("leaves out a member that is a concept, and says so") {
         val result = generate("namespace demo\ntype Name inherits String\ntype LineId inherits Int\nconcept Line { LineId }\nconcept Invoice { Name, Line[] }")
         result.term("demo.Invoice").attributes.map { it.name } shouldContainExactly listOf("Name")
         result.messages shouldContainExactly listOf(Message(Level.WARN, "demo.Invoice: member demo.Line[] is a concept, and isn't written, as a reference term can't hold another term"))
      }

      it("sums up the semantic types that are members of no concept, in one line") {
         val unused = (1..7).joinToString("\n") { "type Unused$it inherits String" }
         val result = generate("namespace demo\ntype Name inherits String\n$unused\nenum Colour { Red }\nconcept Thing { Name }")
         result.messages shouldContainExactly listOf(
            Message(Level.INFO, "8 semantic types aren't members of any concept, so aren't written: demo.Colour, demo.Unused1, demo.Unused2, demo.Unused3, demo.Unused4 and 3 more")
         )
      }

      it("ignores models, services and intents") {
         val result = generate(
            """
            namespace demo
            type Name inherits String
            concept Thing { Name }
            model ThingRecord satisfies Thing { name: Name }
            service Things { operation find(): ThingRecord }
            """.trimIndent()
         )
         result.ontology.terms.map { it.id } shouldContainExactly listOf("demo.Thing")
         result.messages.shouldBeEmpty()
      }
   }

   describe("loading the project") {
      it("writes the project's own concepts, with member types from its dependencies") {
         val dependency = taxiProject("namespace shared\n[[ A country code. ]]\ntype CountryCode inherits String\nconcept Place { CountryCode }\ntype Unused inherits String", name = "com.example/shared")
         val project = taxiProject("namespace demo\nconcept Customer { shared.CountryCode }", dependencies = mapOf("com.example/shared" to "1.0.0"))
         val fromDirectory = object : DependencyFetcher {
            override fun fetchDependencies(projectConfig: TaxiPackageProject) = listOf(TaxiPackageLoader.forDirectoryOrFilePath(dependency.resolve("taxi.conf")).load())
         }
         val result = ReferenceOntologyGenerator { fromDirectory }.generate(project)
         result.ontology.terms.map { it.id } shouldContainExactly listOf("demo.Customer")
         result.term("demo.Customer").attributes.single().description shouldBe "A country code."
         result.messages.shouldBeEmpty()
      }

      it("refuses a project that doesn't compile, with the compiler's errors") {
         shouldThrow<AutoOntologyExportException> { generate("namespace demo\nconcept Thing { Missing }") }.message shouldContain "doesn't compile"
      }

      it("refuses a directory with no taxi.conf") {
         shouldThrow<AutoOntologyExportException> { ReferenceOntologyGenerator().generate(Path.of("no-such-project")) }.message shouldContain "No taxi.conf"
      }
   }
})
