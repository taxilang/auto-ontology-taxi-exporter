package lang.taxi.formats.autoontology

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.datatest.withData
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf

class MetricSqlSpec : DescribeSpec({
   describe("a metric at its grain") {
      it("selects, filters and groups by the grain column") {
         val metric = MetricSql.parse("SELECT SUM(amount_usd) AS revenue FROM billing.invoices").shouldBeInstanceOf<MetricSql.Parsed>()
         metric.table shouldBe "billing.invoices"
         metric.alias shouldBe "revenue"
         metric.atGrain("cust_no") shouldBe
            "SELECT cust_no, SUM(amount_usd) AS revenue FROM billing.invoices WHERE cust_no = :key GROUP BY cust_no"
      }

      it("keeps the metric's own filter, in brackets so an OR in it can't escape the grain") {
         MetricSql.parse("SELECT COUNT(*) AS n FROM t WHERE a = 1 OR b = 2").shouldBeInstanceOf<MetricSql.Parsed>()
            .atGrain("k") shouldBe "SELECT k, COUNT(*) AS n FROM t WHERE k = :key AND (a = 1 OR b = 2) GROUP BY k"
      }

      it("keeps quoted identifiers") {
         MetricSql.parse("SELECT SUM(\"Amount\") AS total FROM \"Billing\".invoices").shouldBeInstanceOf<MetricSql.Parsed>()
            .atGrain("cust_no") shouldBe "SELECT cust_no, SUM(\"Amount\") AS total FROM \"Billing\".invoices WHERE cust_no = :key GROUP BY cust_no"
      }
   }

   describe("a metric that can't be published at a grain") {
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
         MetricSql.parse(sql).shouldBeInstanceOf<MetricSql.Unsupported>().reason shouldStartWith reason
      }
   }
})
