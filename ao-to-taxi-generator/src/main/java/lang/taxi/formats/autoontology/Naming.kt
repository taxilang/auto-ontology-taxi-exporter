package lang.taxi.formats.autoontology

import lang.taxi.generators.NamingUtils.replaceFirstCharacterIfDigit
import lang.taxi.types.PrimitiveType
import java.text.Normalizer

/** A Taxi type name from Auto Ontology's prose name: "Côte d'Ivoire" becomes CoteDIvoire, "1st Name" OnestName. */
internal fun pascal(text: String): String = identifier(text).replaceFirstCharacterIfDigit()

/** The words of [text], accents removed, each capitalised and joined. */
internal fun identifier(text: String): String =
   Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
      .split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
      .joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }

/**
 * A name to show people, from a Taxi type name: LegalEntity becomes "Legal Entity", CustomerID "Customer ID".
 * The reverse of [pascal], so "Legal Entity" survives the trip to Taxi and back.
 */
internal fun displayName(name: String): String =
   name.split('_').flatMap { it.split(WORD_BOUNDARY) }.filter { it.isNotEmpty() }.joinToString(" ")

// Between a lower case letter and a capital, before the last capital of a run followed by a lower case letter
// (IDNumber is ID Number), and between letters and digits
private val WORD_BOUNDARY = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z])(?=[0-9])|(?<=[0-9])(?=[A-Za-z])")

/**
 * The Taxi primitive for a SQL column type name, as Auto Ontology reports it (eg `integer`, `numeric(10,2)`,
 * `timestamp with time zone`). Follows Orbital's JDBC connector, which maps every timestamp to Instant.
 */
internal fun primitiveFor(sqlType: String?): PrimitiveType {
   val type = sqlType.orEmpty().lowercase().trim()
   fun startsWithWord(vararg words: String) = words.any { Regex("^${Regex.escape(it)}\\b").containsMatchIn(type) }
   return when {
      startsWithWord("bigint", "int8", "bigserial", "serial8") -> PrimitiveType.LONG
      startsWithWord("smallint", "int", "integer", "int2", "int4", "serial", "smallserial", "tinyint", "mediumint") -> PrimitiveType.INTEGER
      startsWithWord("numeric", "decimal", "money", "number") -> PrimitiveType.DECIMAL
      startsWithWord("double", "float", "float4", "float8", "real") -> PrimitiveType.DOUBLE
      startsWithWord("timestamp", "timestamptz", "datetime", "datetime2", "datetimeoffset", "smalldatetime") -> PrimitiveType.INSTANT
      startsWithWord("date") -> PrimitiveType.LOCAL_DATE
      startsWithWord("time", "timetz") -> PrimitiveType.TIME
      startsWithWord("bool", "boolean", "bit") -> PrimitiveType.BOOLEAN
      else -> PrimitiveType.STRING
   }
}

/**
 * The Auto Ontology datatype for a Taxi primitive, or null for one that holds no data (Any, Void, Nothing).
 * Auto Ontology's datatypes are the SQL type names of the columns it read, so these are SQL type names too, and
 * [primitiveFor] reads each back as the same primitive (except DateTime, as every timestamp is read as an Instant).
 */
internal fun datatypeFor(primitive: PrimitiveType): String? = when (primitive) {
   PrimitiveType.STRING -> "text"
   PrimitiveType.INTEGER -> "integer"
   PrimitiveType.LONG -> "bigint"
   PrimitiveType.DECIMAL -> "numeric"
   PrimitiveType.DOUBLE -> "double precision"
   PrimitiveType.BOOLEAN -> "boolean"
   PrimitiveType.LOCAL_DATE -> "date"
   PrimitiveType.TIME -> "time"
   PrimitiveType.DATE_TIME -> "timestamp"
   PrimitiveType.INSTANT -> "timestamp with time zone"
   else -> null
}
