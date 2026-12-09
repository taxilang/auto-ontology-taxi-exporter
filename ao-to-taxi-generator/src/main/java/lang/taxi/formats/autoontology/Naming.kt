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
