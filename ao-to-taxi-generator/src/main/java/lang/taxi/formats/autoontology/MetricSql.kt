package lang.taxi.formats.autoontology

import net.sf.jsqlparser.JSQLParserException
import net.sf.jsqlparser.expression.JdbcNamedParameter
import net.sf.jsqlparser.expression.operators.conditional.AndExpression
import net.sf.jsqlparser.expression.operators.relational.EqualsTo
import net.sf.jsqlparser.expression.operators.relational.ExpressionList
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList
import net.sf.jsqlparser.parser.CCJSqlParserUtil
import net.sf.jsqlparser.schema.Column
import net.sf.jsqlparser.schema.Table
import net.sf.jsqlparser.statement.select.GroupByElement
import net.sf.jsqlparser.statement.select.PlainSelect
import net.sf.jsqlparser.statement.select.SelectItem

/**
 * An Auto Ontology metric: one aggregate over a whole table, eg
 * `SELECT SUM(amount_usd) AS revenue FROM billing.invoices WHERE status_cd = 'P'`.
 *
 * Orbital finds a metric by the type of its grain, so the exporter publishes it one value per grain (see [Parsed.atGrain]).
 */
sealed interface MetricSql {
   /** [table] is the table as the SQL names it (eg `billing.invoices`), [alias] the name of the metric's value. */
   class Parsed internal constructor(private val sql: String, val table: String, val alias: String) : MetricSql {
      /**
       * The metric for one value of [grainColumn], passed as the `:key` parameter:
       * `SELECT cust_no, SUM(amount_usd) AS revenue FROM billing.invoices WHERE cust_no = :key AND (status_cd = 'P') GROUP BY cust_no`.
       */
      fun atGrain(grainColumn: String, dialect: String? = null): String {
         val select = CCJSqlParserUtil.parse(sql) as PlainSelect
         val grain = Column(quoteIdentifier(grainColumn, dialect))
         select.selectItems.add(0, SelectItem.from(grain))
         val keyMatches = EqualsTo(grain, JdbcNamedParameter(KEY_PARAMETER))
         select.where = select.where?.let { AndExpression(keyMatches, ParenthesedExpressionList(it)) } ?: keyMatches
         select.setGroupByElement(GroupByElement().withGroupByExpressions(ExpressionList(grain)))
         return select.toString()
      }
   }

   data class Unsupported(val reason: String) : MetricSql

   /**
    * A column name as the database needs it written: as is when it's lower case (which every database reads as
    * written), else quoted, so `CustNo` isn't read as `custno`.
    */
   fun quoteIdentifier(name: String, dialect: String?): String = when {
      PLAIN_IDENTIFIER.matches(name) -> name
      dialect?.lowercase() in setOf("mysql", "mariadb") -> "`${name.replace("`", "``")}`"
      else -> "\"${name.replace("\"", "\"\"")}\""
   }

   companion object {
      const val KEY_PARAMETER = "key"
      private val PLAIN_IDENTIFIER = Regex("[a-z_][a-z0-9_]*")

      fun parse(sql: String): MetricSql {
         val statement = try {
            CCJSqlParserUtil.parse(sql)
         } catch (e: JSQLParserException) {
            return Unsupported("its SQL doesn't parse: ${e.cause?.message ?: e.message}")
         }
         val select = statement as? PlainSelect ?: return Unsupported("its SQL isn't a single SELECT")
         val table = select.fromItem as? Table ?: return Unsupported("it doesn't read from one table")
         val unsupported = when {
            !select.joins.isNullOrEmpty() -> "it joins tables"
            select.groupBy != null -> "it already has a GROUP BY"
            select.having != null || select.distinct != null || select.limit != null || !select.withItemsList.isNullOrEmpty() ->
               "it uses HAVING, DISTINCT, LIMIT or WITH"
            select.selectItems.size != 1 -> "it returns ${select.selectItems.size} columns, not one"
            select.selectItems.single().alias == null -> "its value has no alias (SELECT ... AS name)"
            else -> null
         }
         return if (unsupported != null) Unsupported(unsupported)
         else Parsed(sql, table.fullyQualifiedName, select.selectItems.single().alias.name)
      }
   }
}
