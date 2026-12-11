package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.datatest.withData
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf

class SqlAttributeQuerySpec : DescribeSpec({
   describe("a SQL attribute for one key") {
      it("selects, filters and groups by the key column") {
         val query = SqlAttributeQuery.parse("SELECT SUM(amount_usd) AS revenue FROM billing.invoices").shouldBeInstanceOf<SqlAttributeQuery.Parsed>()
         query.table shouldBe "billing.invoices"
         query.alias shouldBe "revenue"
         query.forKey("cust_no") shouldBe
            "SELECT cust_no, SUM(amount_usd) AS revenue FROM billing.invoices WHERE cust_no = :key GROUP BY cust_no"
      }

      it("keeps the SQL attribute's own filter, in brackets so an OR in it can't escape the key") {
         SqlAttributeQuery.parse("SELECT COUNT(*) AS n FROM t WHERE a = 1 OR b = 2").shouldBeInstanceOf<SqlAttributeQuery.Parsed>()
            .forKey("k") shouldBe "SELECT k, COUNT(*) AS n FROM t WHERE k = :key AND (a = 1 OR b = 2) GROUP BY k"
      }

      it("keeps quoted identifiers") {
         SqlAttributeQuery.parse("SELECT SUM(\"Amount\") AS total FROM \"Billing\".invoices").shouldBeInstanceOf<SqlAttributeQuery.Parsed>()
            .forKey("cust_no") shouldBe "SELECT cust_no, SUM(\"Amount\") AS total FROM \"Billing\".invoices WHERE cust_no = :key GROUP BY cust_no"
      }
   }

   describe("a SQL attribute that can't be published for a key") {
      withData(
         mapOf(
            "unparseable" to ("SELEKT nonsense" to "its SQL doesn't parse"),
            "a join" to ("SELECT SUM(a) AS s FROM t JOIN u ON t.id = u.id" to "it joins tables"),
            "already grouped" to ("SELECT SUM(a) AS s FROM t GROUP BY b" to "it already has a GROUP BY"),
            "no alias" to ("SELECT SUM(a) FROM t" to "its value has no alias"),
            "two values" to ("SELECT SUM(a) AS s, MAX(a) AS m FROM t" to "it returns 2 columns"),
            "a subquery" to ("SELECT SUM(a) AS s FROM (SELECT a FROM t) x" to "it doesn't read from one table"),
            "not a SELECT" to ("DELETE FROM t" to "its SQL isn't a single SELECT"),
         )
      ) { (sql, reason) ->
         SqlAttributeQuery.parse(sql).shouldBeInstanceOf<SqlAttributeQuery.Unsupported>().reason shouldStartWith reason
      }
   }
})
