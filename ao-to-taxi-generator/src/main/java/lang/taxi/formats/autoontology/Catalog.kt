package lang.taxi.formats.autoontology

/**
 * The tables and columns in Auto Ontology's model export, addressed as `database.schema.table.column`.
 */
internal class Catalog(export: AoModelExport, skipDatabases: Set<String>) {
   data class CatalogTable(val key: String, val database: String, val schema: String, val table: AoTable, val dialect: String?)
   data class CatalogColumn(val key: String, val table: CatalogTable, val column: AoColumn)

   val tables: Map<String, CatalogTable>
   val columns: Map<String, CatalogColumn>
   val tableKeyById: Map<String, String>
   val columnKeyById: Map<String, String>

   /** A column with a declared foreign key, to the column it refers to. */
   val foreignKeyTarget: Map<String, String>

   /** A column attribute's id, to the column Auto Ontology inferred it refers to. */
   val semanticForeignKeyTarget: Map<String, String>

   init {
      val tables = sortedMapOf<String, CatalogTable>()
      val columns = sortedMapOf<String, CatalogColumn>()
      export.dataLayer.databases.forEach { database ->
         database.schemas.forEach { schema ->
            val databaseName = schema.databaseName ?: database.id
            if (databaseName in skipDatabases) return@forEach
            schema.tables.forEach { table ->
               val catalogTable = CatalogTable("$databaseName.${schema.name}.${table.name}", databaseName, schema.name, table, database.dialect)
               tables[catalogTable.key] = catalogTable
               table.columns.forEach { column ->
                  columns["${catalogTable.key}.${column.name}"] = CatalogColumn("${catalogTable.key}.${column.name}", catalogTable, column)
               }
            }
         }
      }
      this.tables = tables
      this.columns = columns
      tableKeyById = tables.values.associate { it.table.id to it.key }
      columnKeyById = columns.values.associate { it.column.id to it.key }
      foreignKeyTarget = export.dataLayer.foreignKeys.mapNotNull { fk ->
         val source = columnKeyById[fk.sourceColumnId] ?: return@mapNotNull null
         val target = columnKeyById[fk.targetColumnId] ?: return@mapNotNull null
         source to target
      }.toMap()
      semanticForeignKeyTarget = export.semanticLayer.semanticFks.mapNotNull { fk ->
         columnKeyById[fk.columnId]?.let { fk.columnAttributeId to it }
      }.toMap()
   }

   val databases: List<String> get() = tables.values.map { it.database }.distinct()

   fun tablesIn(database: String): List<CatalogTable> = tables.values.filter { it.database == database }

   /** The table a SQL attribute's SQL names (`schema.table` or `table`) in [database], if exactly one matches. */
   fun findTable(database: String, sqlName: String): CatalogTable? =
      tablesIn(database).filter { "${it.schema}.${it.table.name}" == sqlName || it.table.name == sqlName }.singleOrNull()

   /**
    * The table's primary key. Auto Ontology 1.3.0's model export leaves it empty even where the database declares
    * one, so this falls back to the first unique, non-null column named like a key (`id`, `..._id`, `..._no`).
    */
   fun primaryKey(table: AoTable): List<String> = table.pk.ifEmpty {
      listOfNotNull(table.columns.firstOrNull { it.isUnique && !it.isNullable && KEY_NAME.containsMatchIn(it.name) }?.name)
   }

   private companion object {
      val KEY_NAME = Regex("(^id$|_id$|_no$|_key$)")
   }
}
