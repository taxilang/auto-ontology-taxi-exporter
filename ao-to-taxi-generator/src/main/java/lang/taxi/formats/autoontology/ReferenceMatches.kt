package lang.taxi.formats.autoontology

import lang.taxi.ontology.Cardinality

/**
 * The certified matches between what Auto Ontology found and the reference ontologies it holds, such as one
 * `taxi-to-ao` wrote from a Taxi project. Suggested and rejected matches are only counted.
 *
 * - A match from a column attribute names a concept member (`acme.party.Customer::acme.party.CustomerId`). Its column
 *   is typed with the member's type, the part after `::`.
 * - A match from a term names a concept (`acme.party.Customer`). The models of its tables satisfy it.
 *
 * [termIds] are the terms the export covers: matches on the others are left out.
 */
internal class ReferenceMatches(snapshot: AutoOntologySnapshot, catalog: Catalog, termIds: Set<String>) {
   /** What a certified match links to: a term or attribute of a reference ontology, by the id its document gave it. */
   data class Match(val ontology: String, val version: String, val id: String) {
      /** For a match to an attribute: the Taxi type of the concept member, after the `::`. */
      val memberType: String get() = id.substringAfter("::")
   }

   private val exportTerms = snapshot.modelExport.semanticLayer.terms.filter { it.id in termIds }
   private val ontologies = snapshot.referenceOntologies.associateBy { it.name to it.version }

   /** Matches that can't be used, each with the reason. */
   val unusable = mutableListOf<String>()

   /** Each column with a certified attribute match, to its matches. */
   val byColumn: Map<String, List<Match>> = buildMap<String, MutableList<Match>> {
      exportTerms.forEach { term ->
         term.columnsAttributes.forEach { attribute ->
            val column = attribute.columnId?.let { catalog.columnKeyById[it] } ?: return@forEach
            attribute.matches.filter { it.certified }.forEach { match ->
               if (!match.id.contains("::") || !isTaxiName(match.id.substringBefore("::")) || !isTaxiName(match.id.substringAfter("::"))) {
                  unusable += "$column is certified as ${match.id} in ${match.ontology}, which isn't a Taxi concept member (Concept::Type); the match isn't used"
               } else {
                  getOrPut(column) { mutableListOf() }.add(Match(match.ontology, match.version, match.id))
               }
            }
         }
      }
   }.mapValues { (_, matches) -> matches.distinct() }

   /** Each term with a certified term match, to the concepts it's matched to. */
   val byTerm: Map<String, List<Match>> = exportTerms.associate { term ->
      term.id to term.matches.filter { it.certified }.mapNotNull { match ->
         if (isTaxiName(match.id)) Match(match.ontology, match.version, match.id) else {
            unusable += "Term ${term.id} is certified as ${match.id} in ${match.ontology}, which isn't a Taxi name; the match isn't used"
            null
         }
      }.distinct()
   }.filterValues { it.isNotEmpty() }

   /** How many matches are only suggested, and so left out until a person certifies them. */
   val suggested: Int = exportTerms.sumOf { term -> term.matches.count { it.suggested } + term.columnsAttributes.sumOf { a -> a.matches.count { it.suggested } } }

   /** The reference ontology a match is to, if it was read. */
   fun ontology(match: Match): AoReferenceOntology? = ontologies[match.ontology to match.version]

   fun term(match: Match): AoReferenceTerm? = ontology(match)?.terms?.firstOrNull { it.importedId == match.id }

   fun attribute(match: Match): AoReferenceAttribute? =
      ontology(match)?.terms?.asSequence()?.flatMap { it.attributes }?.firstOrNull { it.importedId == match.id }

   companion object {
      private val TAXI_NAME = Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*""")
      fun isTaxiName(name: String) = TAXI_NAME.matches(name)

      /**
       * How many values a concept member holds, as `taxi-to-ao` writes it: `T` and `T[]` are required, and a `T[]`
       * member's datatype ends with `[]`.
       */
      fun cardinalityOf(attribute: AoReferenceAttribute): Cardinality = when {
         !attribute.required -> Cardinality.ZeroOrOne
         attribute.datatype.endsWith("[]") -> Cardinality.Many
         else -> Cardinality.One
      }

      /** `T`, `T?` or `T[]`, as Taxi writes a concept member. */
      fun describe(type: String, cardinality: Cardinality) = type + when (cardinality) {
         Cardinality.One -> ""
         Cardinality.ZeroOrOne -> "?"
         Cardinality.Many -> "[]"
      }
   }
}
