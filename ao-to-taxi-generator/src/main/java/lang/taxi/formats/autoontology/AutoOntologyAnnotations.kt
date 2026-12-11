package lang.taxi.formats.autoontology

import lang.taxi.types.Annotation

/**
 * The annotations the exporter writes on the types it generates, recording where in Auto Ontology each came from.
 *
 * [taxi] holds their declarations. They're written as a package of their own, which the generated packages depend
 * on, so that two vocabularies exported from Auto Ontology don't each declare them.
 */
object AutoOntologyAnnotations {
   const val NAMESPACE = "lang.taxi.formats.autoontology"
   const val PACKAGE = "org.taxilang/auto-ontology-annotations"

   /** The version of the package that holds these declarations. Change it whenever [taxi] changes. */
   const val VERSION = "0.1.0"

   const val CONCEPT = "$NAMESPACE.Concept"
   const val DRAFT = "$NAMESPACE.Draft"
   const val UNCATALOGUED = "$NAMESPACE.Uncatalogued"

   val taxi = """
      namespace $NAMESPACE {
         [[ The Auto Ontology term and attribute a type was generated from, and whether it was certified there. ]]
         annotation Concept {
            term : String
            attribute : String
            termStatus : String
            certified : Boolean
            termId : String
            attributeId : String
         }

         [[ Not certified in Auto Ontology when it was exported: a generated draft nobody has reviewed. ]]
         annotation Draft {}

         [[ A catalogued column with no term attribute in Auto Ontology. ]]
         annotation Uncatalogued {}
      }
   """.trimIndent() + "\n"

   fun concept(term: AoTerm, attributeId: String, attributeName: String, certified: Boolean) = Annotation(
      CONCEPT,
      mapOf(
         "term" to term.name,
         "attribute" to attributeName,
         "termStatus" to (term.certification ?: "unknown"),
         "certified" to certified,
         "termId" to term.id,
         "attributeId" to attributeId
      )
   )

   val draft = Annotation(DRAFT)
   val uncatalogued = Annotation(UNCATALOGUED)
}
