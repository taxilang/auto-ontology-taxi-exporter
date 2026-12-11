package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.datatest.withData
import io.kotest.matchers.shouldBe
import lang.taxi.types.PrimitiveType

class NamingSpec : DescribeSpec({
   describe("SQL column types as Taxi primitives") {
      withData(
         listOf(
            "integer" to PrimitiveType.INTEGER,
            "int4" to PrimitiveType.INTEGER,
            "smallint" to PrimitiveType.INTEGER,
            "bigint" to PrimitiveType.LONG,
            "int8" to PrimitiveType.LONG,
            "numeric(10,2)" to PrimitiveType.DECIMAL,
            "money" to PrimitiveType.DECIMAL,
            "double precision" to PrimitiveType.DOUBLE,
            "real" to PrimitiveType.DOUBLE,
            "timestamp without time zone" to PrimitiveType.INSTANT,
            "timestamp with time zone" to PrimitiveType.INSTANT,
            "timestamptz" to PrimitiveType.INSTANT,
            "datetimeoffset" to PrimitiveType.INSTANT,
            "date" to PrimitiveType.LOCAL_DATE,
            "time with time zone" to PrimitiveType.TIME,
            "boolean" to PrimitiveType.BOOLEAN,
            "character varying(255)" to PrimitiveType.STRING,
            "interval" to PrimitiveType.STRING,
            "int4range" to PrimitiveType.STRING,
            "uuid" to PrimitiveType.STRING,
            "jsonb" to PrimitiveType.STRING,
            "" to PrimitiveType.STRING,
         )
      ) { (sqlType, expected) -> primitiveFor(sqlType) shouldBe expected }
   }

   describe("names from Auto Ontology's prose") {
      withData(
         listOf(
            "Customer ID" to "CustomerID",
            "legalName" to "LegalName",
            "Côte d'Ivoire" to "CoteDIvoire",
            "United Kingdom" to "UnitedKingdom",
            "1st Contact" to "OnestContact",
            "order-note" to "OrderNote",
         )
      ) { (prose, expected) -> pascal(prose) shouldBe expected }
   }
})
