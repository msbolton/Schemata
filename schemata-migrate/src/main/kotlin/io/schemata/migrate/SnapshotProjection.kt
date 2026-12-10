package io.schemata.migrate

import io.schemata.core.ir.Annotations
import io.schemata.core.ir.EnumType
import io.schemata.core.ir.EnumValue
import io.schemata.core.ir.Field
import io.schemata.core.ir.Namespace
import io.schemata.core.ir.RecordType
import io.schemata.core.ir.Schema
import io.schemata.core.ir.TypeDecl
import io.schemata.core.ir.UnionType

/**
 * Projects a [Schema] down to the declarations, docs, relations, and `@sql` annotations that affect
 * Postgres DDL: `service` blocks and non-SQL target annotations are dropped so edits outside SQL
 * never dirty a stateful migration directory.
 */
object SnapshotProjection {
    fun project(schema: Schema): Schema = Schema(schema.namespaces.map(::namespace))

    private fun namespace(ns: Namespace): Namespace =
        ns.copy(
            declarations = ns.declarations.map(::decl),
            annotations = sqlOnly(ns.annotations),
            services = emptyList(),
        )

    private fun decl(d: TypeDecl): TypeDecl =
        when (d) {
            is RecordType ->
                d.copy(
                    fields = d.fields.map(::field),
                    nested = d.nested.map(::decl),
                    annotations = sqlOnly(d.annotations),
                )
            is EnumType ->
                d.copy(
                    values = d.values.map(::enumValue),
                    nested = d.nested.map(::decl),
                    annotations = sqlOnly(d.annotations),
                )
            is UnionType ->
                d.copy(nested = d.nested.map(::decl), annotations = sqlOnly(d.annotations))
        }

    private fun field(f: Field): Field =
        f.copy(aliasName = null, annotations = sqlOnly(f.annotations))

    private fun enumValue(v: EnumValue): EnumValue = v.copy(annotations = sqlOnly(v.annotations))

    private fun sqlOnly(annotations: Annotations): Annotations {
        val sql = annotations["sql"]
        return if (sql.isEmpty()) Annotations.NONE else Annotations(mapOf("sql" to sql))
    }
}
