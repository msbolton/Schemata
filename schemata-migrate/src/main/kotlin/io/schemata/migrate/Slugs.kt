package io.schemata.migrate

/** Deterministic `lower_snake` filenames for unnamed stateful migrations. */
object Slugs {
    private const val MAX_LENGTH = 48
    private val VALID = Regex("[a-z][a-z0-9]*(_[a-z0-9]+)*")

    /** Whether [slug] is a valid `lower_snake` migration name. */
    fun isValid(slug: String): Boolean = VALID.matches(slug)

    /** `"initial"` on the first greenfield migration, else derived from the leading step. */
    fun derive(migration: Migration, initial: Boolean): String {
        if (initial) return "initial"
        val first = migration.steps.firstOrNull() ?: return "migration"
        val raw =
            when (first) {
                is CreateSchema -> "create_schema_${first.schema}"
                is DropSchema -> "drop_schema_${first.schema}"
                is CreateTable -> "create_${first.table.name}"
                is DropTable -> "drop_${first.at.table}"
                is RenameTable -> "rename_${first.at.table}_to_${first.to}"
                is SetSchema -> "move_${first.at.table}_to_${first.to}"
                is AddColumn -> "add_${first.at.table}_${first.column.name}"
                is DropColumn -> "drop_${first.at.table}_${first.column}"
                is RenameColumn -> "rename_${first.at.table}_${first.from}_to_${first.to}"
                is AlterColumnType -> "alter_${first.at.table}_${first.column}"
                is SetNotNull -> "set_not_null_${first.at.table}_${first.column}"
                is DropNotNull -> "drop_not_null_${first.at.table}_${first.column}"
                is SetDefault -> "set_default_${first.at.table}_${first.column}"
                is DropDefault -> "drop_default_${first.at.table}_${first.column}"
                is Backfill -> "backfill_${first.at.table}_${first.column}"
                is RenameValue -> "rename_values_${first.at.table}_${first.column}"
                is DropConstraint -> "drop_constraint_${first.name}"
                is AddConstraint -> "add_constraint_${first.constraint.name}"
                is RenameConstraint -> "rename_constraint_${first.from}_to_${first.to}"
                is DropIndex -> "drop_index_${first.name}"
                is CreateIndex -> "create_index_${first.index.name}"
                is RenameIndex -> "rename_index_${first.from}_to_${first.to}"
                is Comment ->
                    if (first.column == null) "comment_${first.at.table}"
                    else "comment_${first.at.table}_${first.column}"
            }
        return sanitize(raw)
    }

    internal fun sanitize(raw: String): String {
        val cleaned =
            raw.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "migration" }
        val prefixed = if (cleaned.first().isDigit()) "m_$cleaned" else cleaned
        return if (prefixed.length <= MAX_LENGTH) prefixed
        else prefixed.take(MAX_LENGTH).trimEnd('_').ifEmpty { "migration" }
    }
}
