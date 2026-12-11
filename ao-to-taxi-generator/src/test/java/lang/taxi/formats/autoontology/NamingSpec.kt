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

   describe("display names from Taxi type names") {
      withData(
         listOf(
            "LegalEntity" to "Legal Entity",
            "CustomerID" to "Customer ID",
            "TotalAmountUSD" to "Total Amount USD",
            "TotalAmountUsd" to "Total Amount Usd",
            "AddressLine2" to "Address Line 2",
            "Invoice" to "Invoice",
            "SALES_REGION" to "SALES REGION",
         )
      ) { (name, expected) -> displayName(name) shouldBe expected }
   }

   describe("a name survives a round trip") {
      withData(listOf("Legal Entity", "Customer ID", "Total Amount USD", "Payment Terms Days", "Address Line 2")) { prose ->
         displayName(pascal(prose)) shouldBe prose
      }
      withData(listOf("LegalEntity", "CustomerID", "TotalAmountUsd", "AddressLine2")) { name ->
         pascal(displayName(name)) shouldBe name
      }
   }

   describe("Auto Ontology datatypes from Taxi primitives") {
      withData(
         listOf(
            PrimitiveType.STRING to "text",
            PrimitiveType.INTEGER to "integer",
            PrimitiveType.LONG to "bigint",
            PrimitiveType.DECIMAL to "numeric",
            PrimitiveType.DOUBLE to "double precision",
            PrimitiveType.BOOLEAN to "boolean",
            PrimitiveType.LOCAL_DATE to "date",
            PrimitiveType.TIME to "time",
            PrimitiveType.DATE_TIME to "timestamp",
            PrimitiveType.INSTANT to "timestamp with time zone",
         )
      ) { (primitive, datatype) -> datatypeFor(primitive) shouldBe datatype }

      it("reads back as the same primitive, except a timestamp, which is always an Instant") {
         PrimitiveType.entries.filter { datatypeFor(it) != null && it != PrimitiveType.DATE_TIME }
            .forEach { primitiveFor(datatypeFor(it)) shouldBe it }
      }

      it("has none for a primitive that holds no data") {
         datatypeFor(PrimitiveType.ANY) shouldBe null
         datatypeFor(PrimitiveType.VOID) shouldBe null
      }
   }
})
