package io.schemata.migrate

import io.schemata.core.AnalysisOptions
import io.schemata.core.Analyzer
import io.schemata.core.annotations.AnnotationRegistry
import io.schemata.core.ir.AnnotationValue
import io.schemata.core.ir.Annotations
import io.schemata.core.ir.BoolValue
import io.schemata.core.ir.Builtin
import io.schemata.core.ir.EnumRef
import io.schemata.core.ir.EnumType
import io.schemata.core.ir.EnumValue
import io.schemata.core.ir.Field
import io.schemata.core.ir.IntValue
import io.schemata.core.ir.ListOf
import io.schemata.core.ir.MapOf
import io.schemata.core.ir.Namespace
import io.schemata.core.ir.OnDelete
import io.schemata.core.ir.QualifiedName
import io.schemata.core.ir.RealValue
import io.schemata.core.ir.RecordType
import io.schemata.core.ir.Ref
import io.schemata.core.ir.Refinements
import io.schemata.core.ir.Reserved
import io.schemata.core.ir.Scalar
import io.schemata.core.ir.Schema
import io.schemata.core.ir.StringValue
import io.schemata.core.ir.Type
import io.schemata.core.ir.TypeDecl
import io.schemata.core.ir.UnionMember
import io.schemata.core.ir.UnionType
import io.schemata.core.ir.Value
import io.schemata.importer.SchemataEmitter
import io.schemata.importer.SchemataUnit
import io.schemata.importer.UnionMember as UnitUnionMember
import io.schemata.importer.UnitAnnotation
import io.schemata.importer.UnitDecl
import io.schemata.importer.UnitEnum
import io.schemata.importer.UnitEnumValue
import io.schemata.importer.UnitField
import io.schemata.importer.UnitRecord
import io.schemata.importer.UnitReserved
import io.schemata.importer.UnitType
import io.schemata.importer.UnitUnion
import io.schemata.lang.Diagnostic
import io.schemata.lang.Parser
import io.schemata.lang.SchemataText
import io.schemata.lang.Severity
import io.schemata.lang.Span
import io.schemata.lang.ast.SourceFile
import io.schemata.lang.format.FormatResult
import io.schemata.lang.format.Formatter
import io.schemata.lang.hasErrors
import io.schemata.target.sql.RelationalModel
import io.schemata.target.sql.SqlTarget
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** The outcome of reading `schemata.snapshot`. */
sealed interface SnapshotResult {
    data class Valid(
        val revision: Int,
        val schema: Schema,
        val model: RelationalModel,
        val text: String,
    ) : SnapshotResult

    data class Invalid(val diagnostics: List<Diagnostic>, val text: String?) : SnapshotResult
}

/**
 * Encodes and decodes `schemata.snapshot`, the single-file canonical Schemata representation of a
 * migration directory's head schema state.
 */
object SnapshotCodec {
    const val FILE_NAME = "schemata.snapshot"

    private const val SNAPSHOT_HELP =
        "restore schemata.snapshot from version control, or regenerate the migration directory"

    private val REVISION_HEADER = Regex("^// revision: (\\d{4,})$")
    private val SECTION_MARKER = Regex("^// --- schema: (\\S+) ---$")

    /** Zero-padded revision number, four digits wide and widening naturally above 9999. */
    fun padRevision(revision: Int): String = revision.toString().padStart(4, '0')

    /**
     * Renders [schema] (projected to SQL-relevant facts with explicit ordinals) at [revision] into
     * the canonical `schemata.snapshot` file text.
     */
    fun render(revision: Int, schema: Schema): String {
        val projected = SnapshotProjection.project(schema)
        val topLevelByNs =
            projected.namespaces.associate { ns ->
                ns.name to ns.declarations.map { it.name }.toSet()
            }
        return buildString {
            appendLine("// revision: ${padRevision(revision)}")
            for (ns in projected.namespaces) {
                val unit = toUnit(ns, topLevelByNs)
                val raw = SchemataEmitter.emit(unit)
                val formatted =
                    when (val result = Formatter.format(raw, ns.name)) {
                        is FormatResult.Formatted -> result.text.trimEnd()
                        is FormatResult.Failed ->
                            error(
                                "snapshot formatting failed for schema '${ns.name}': " +
                                    result.diagnostics.joinToString("; ") { it.message }
                            )
                    }
                appendLine()
                appendLine("// --- schema: ${ns.name} ---")
                appendLine(formatted)
            }
        }
    }

    /**
     * Reads [bytes] as a `schemata.snapshot` at display [path], preserving exact 1-based line
     * numbers in every IR [Span] and diagnostic.
     */
    fun parse(bytes: ByteArray, path: String, annotations: AnnotationRegistry): SnapshotResult {
        val text =
            strictUtf8(bytes)
                ?: return SnapshotResult.Invalid(
                    listOf(invalid("schemata.snapshot is not valid UTF-8", Span(path, 1, 1, 1, 1))),
                    null,
                )
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.lines()
        val firstLine = lines.firstOrNull().orEmpty()
        val revisionMatch = REVISION_HEADER.matchEntire(firstLine)
        val revision = revisionMatch?.groupValues?.get(1)?.toIntOrNull()
        if (revision == null) {
            return SnapshotResult.Invalid(
                listOf(
                    invalid(
                        "schemata.snapshot is missing a valid '// revision: NNNN' header",
                        Span(path, 1, 1, 1, maxOf(1, firstLine.length)),
                    )
                ),
                text,
            )
        }
        val sections = splitSections(lines, path)
        if (sections is SectionSplit.Error) {
            return SnapshotResult.Invalid(listOf(sections.diagnostic), text)
        }
        val items = (sections as SectionSplit.Ok).sections
        if (items.isEmpty()) {
            return SnapshotResult.Invalid(
                listOf(
                    invalid(
                        "schemata.snapshot declares no schemas",
                        Span(path, 1, 1, 1, maxOf(1, firstLine.length)),
                    )
                ),
                text,
            )
        }
        val files = mutableListOf<SourceFile>()
        for ((index, section) in items.withIndex()) {
            // Virtual distinct paths avoid Resolver overwriting imports across sections while the
            // leading newlines keep every parsed token's line number equal to its line in [path].
            val virtualPath = "$path#$index"
            val padded = "\n".repeat(section.bodyStartLine - 1) + section.body
            val parsed = Parser.parse(padded, virtualPath)
            if (parsed.diagnostics.hasErrors || parsed.file == null) {
                val err = parsed.diagnostics.first { it.severity == Severity.ERROR }
                return SnapshotResult.Invalid(
                    listOf(
                        invalid(
                            "schemata.snapshot: ${cleanVirtualPath(err.message, path)}",
                            err.span.copy(file = path),
                        )
                    ),
                    text,
                )
            }
            files += parsed.file!!
        }
        val analyzed =
            Analyzer.analyze(
                files,
                AnalysisOptions(strictOrdinals = true, annotations = annotations),
            )
        if (analyzed.schema == null) {
            val err = analyzed.diagnostics.first { it.severity == Severity.ERROR }
            return SnapshotResult.Invalid(
                listOf(
                    invalid(
                        "schemata.snapshot: ${cleanVirtualPath(err.message, path)}",
                        err.span.copy(file = path),
                    )
                ),
                text,
            )
        }
        val relocated = relocateSchema(analyzed.schema!!, path)
        val lowered = SqlTarget.lower(relocated)
        val sqlErrors = lowered.diagnostics.filter { it.severity == Severity.ERROR }
        if (sqlErrors.isNotEmpty()) {
            val err = sqlErrors.first()
            return SnapshotResult.Invalid(
                listOf(invalid("schemata.snapshot: ${err.message}", err.span.copy(file = path))),
                text,
            )
        }
        return SnapshotResult.Valid(revision, relocated, lowered.model, text)
    }

    // ---- encoding -----------------------------------------------------------------------------

    private fun toUnit(ns: Namespace, topLevelByNs: Map<String, Set<String>>): SchemataUnit {
        val externalNamespaces = mutableSetOf<String>()
        ns.declarations.forEach { collectExternalNamespaces(it, ns.name, externalNamespaces) }
        val imports = externalNamespaces.sorted()
        val importedTopLevel = imports.flatMap { topLevelByNs[it].orEmpty() }.toSet()
        val emitter = UnitConverter(ns.name, importedTopLevel)
        return SchemataUnit(
            namespace = ns.name,
            annotations = sqlAnnotations(ns.annotations),
            doc = ns.doc,
            imports = imports,
            declarations = ns.declarations.map { emitter.decl(it, emptySet()) },
            services = emptyList(),
            sourcePath = FILE_NAME,
        )
    }

    private fun collectExternalNamespaces(
        decl: TypeDecl,
        currentNamespace: String,
        out: MutableSet<String>,
    ) {
        when (decl) {
            is RecordType -> {
                decl.fields.forEach { collectTypeNamespaces(it.type, currentNamespace, out) }
                decl.nested.forEach { collectExternalNamespaces(it, currentNamespace, out) }
            }
            is UnionType -> {
                decl.members.forEach { collectTypeNamespaces(it.type, currentNamespace, out) }
                decl.nested.forEach { collectExternalNamespaces(it, currentNamespace, out) }
            }
            is EnumType -> {
                decl.nested.forEach { collectExternalNamespaces(it, currentNamespace, out) }
            }
        }
    }

    private fun collectTypeNamespaces(
        type: Type,
        currentNamespace: String,
        out: MutableSet<String>,
    ) {
        when (type) {
            is Scalar -> Unit
            is Ref -> if (type.target.namespace != currentNamespace) out += type.target.namespace
            is ListOf -> collectTypeNamespaces(type.element, currentNamespace, out)
            is MapOf -> {
                collectTypeNamespaces(type.key, currentNamespace, out)
                collectTypeNamespaces(type.value, currentNamespace, out)
            }
        }
    }

    private class UnitConverter(
        private val namespace: String,
        private val importedTopLevel: Set<String>,
    ) {
        fun decl(d: TypeDecl, enclosingNames: Set<String>): UnitDecl =
            when (d) {
                is RecordType -> {
                    val inner = enclosingNames + d.nested.map { it.name }
                    UnitRecord(
                        name = d.name,
                        fields = d.fields.map { field(it, inner) },
                        nested = d.nested.map { decl(it, inner) },
                        doc = d.doc,
                        annotations = sqlAnnotations(d.annotations),
                        reserved = reserved(d.reserved),
                        key = d.compositeKey,
                        uniques = d.uniques,
                        indexes = d.indexes,
                    )
                }
                is EnumType ->
                    UnitEnum(
                        name = d.name,
                        values =
                            d.values.map { v ->
                                UnitEnumValue(
                                    name = v.name,
                                    doc = v.doc,
                                    annotations = sqlAnnotations(v.annotations),
                                    ordinal = v.ordinal,
                                )
                            },
                        doc = d.doc,
                        annotations = sqlAnnotations(d.annotations),
                        reserved = reserved(d.reserved),
                    )
                is UnionType ->
                    UnitUnion(
                        name = d.name,
                        members =
                            d.members.map { m ->
                                UnitUnionMember(
                                    type = type(m.type, enclosingNames),
                                    doc = m.doc,
                                    ordinal = m.ordinal,
                                    embed = (m.type as? Ref)?.relation?.embed == true,
                                )
                            },
                        doc = d.doc,
                        annotations = sqlAnnotations(d.annotations),
                    )
            }

        private fun field(f: Field, enclosingNames: Set<String>): UnitField {
            val relation =
                when (val t = f.type) {
                    is Ref -> t.relation
                    is ListOf -> (t.element as? Ref)?.relation
                    else -> null
                }
            val options = buildList {
                if (f.key) add("id" to null)
                if (f.unique) add("unique" to null)
                if (f.index) add("index" to null)
                if (relation?.embed == true) add("embed" to null)
            }
            val onDelete =
                when (relation?.onDelete) {
                    OnDelete.CASCADE -> "cascade"
                    OnDelete.SET_NULL -> "set_null"
                    OnDelete.RESTRICT,
                    null -> null
                }
            val annotations = buildList {
                if (f.virtual) {
                    val forward =
                        requireNotNull(f.backReferenceOf) {
                            "virtual field '${f.name}' has no backReferenceOf"
                        }
                    add(UnitAnnotation("relation", forward, null))
                }
                addAll(sqlAnnotations(f.annotations))
            }
            return UnitField(
                name = f.name,
                type = type(f.type, enclosingNames),
                nullable = f.nullable,
                default = f.default?.let(::literal),
                doc = f.doc,
                annotations = annotations,
                ordinal = f.ordinal,
                options = options,
                onDelete = onDelete,
            )
        }

        private fun type(t: Type, enclosingNames: Set<String>): UnitType =
            when (t) {
                is Scalar ->
                    UnitType.Scalar(t.builtin.typeName, scalarRefinements(t.builtin, t.refinements))
                is Ref -> UnitType.Ref(spellRef(t.target, enclosingNames))
                is ListOf ->
                    UnitType.ListOf(
                        element = type(t.element, enclosingNames),
                        nullableElement = t.nullableElement,
                        refinements = sizeRefinements(t.refinements),
                    )
                is MapOf ->
                    UnitType.MapOf(
                        key = type(t.key, enclosingNames),
                        value = type(t.value, enclosingNames),
                        nullableValue = t.nullableValue,
                        refinements = sizeRefinements(t.refinements),
                    )
            }

        private fun spellRef(target: QualifiedName, enclosingNames: Set<String>): String {
            val head = target.path.first()
            return if (
                target.namespace != namespace || head in enclosingNames || head in importedTopLevel
            ) {
                target.toString()
            } else {
                target.path.joinToString(".")
            }
        }
    }

    private fun scalarRefinements(builtin: Builtin, r: Refinements): List<Pair<String, String>> =
        buildList {
            if (builtin == Builtin.DECIMAL) {
                r.precision?.let { add("p" to it.toString()) }
                r.scale?.let { add("s" to it.toString()) }
            }
            r.min?.let { add("min" to it.toPlainString()) }
            r.max?.let { add("max" to it.toPlainString()) }
            r.pattern?.let { add("pattern" to SchemataText.pattern(it)) }
        }

    private fun sizeRefinements(r: Refinements): List<Pair<String, String>> = buildList {
        r.min?.let { add("min" to it.toPlainString()) }
        r.max?.let { add("max" to it.toPlainString()) }
    }

    private fun reserved(r: Reserved): List<UnitReserved> =
        r.ordinals.map { UnitReserved.Ordinals(it.first, it.last) } +
            r.names.sorted().map { UnitReserved.Name(it) }

    private fun sqlAnnotations(annotations: Annotations): List<UnitAnnotation> =
        annotations["sql"]
            .entries
            .sortedBy { it.key }
            .map { (key, value) -> UnitAnnotation("sql", key, annotationLiteral(value)) }

    private fun annotationLiteral(value: AnnotationValue): String? =
        when (value) {
            AnnotationValue.Flag -> null
            is AnnotationValue.Str -> SchemataText.string(value.value)
            is AnnotationValue.Num -> value.value.toString()
            is AnnotationValue.Bool -> value.value.toString()
            is AnnotationValue.Name -> value.value
            is AnnotationValue.Names -> value.values.joinToString(", ", "(", ")")
        }

    private fun literal(value: Value): String =
        when (value) {
            is IntValue -> value.value.toString()
            is RealValue -> value.value.toPlainString()
            is StringValue -> SchemataText.string(value.value)
            is BoolValue -> value.value.toString()
            is EnumRef -> value.value
        }

    // ---- decoding helpers ---------------------------------------------------------------------

    private data class Section(val name: String, val bodyStartLine: Int, val body: String)

    private sealed interface SectionSplit {
        data class Ok(val sections: List<Section>) : SectionSplit

        data class Error(val diagnostic: Diagnostic) : SectionSplit
    }

    private fun splitSections(lines: List<String>, path: String): SectionSplit {
        val sections = mutableListOf<Section>()
        val seen = mutableSetOf<String>()
        var currentName: String? = null
        var currentStartLine = 0
        var currentMarkerLine = 0
        val currentLines = mutableListOf<String>()

        fun flush(): Diagnostic? {
            val name = currentName ?: return null
            val body = currentLines.joinToString("\n")
            if (body.isBlank()) {
                return invalid(
                    "schemata.snapshot section '$name' is empty",
                    Span(path, currentMarkerLine, 1, currentMarkerLine, 1),
                )
            }
            sections += Section(name, currentStartLine, body)
            currentLines.clear()
            return null
        }

        for (index in 1 until lines.size) {
            val lineNo = index + 1
            val line = lines[index]
            val match = SECTION_MARKER.matchEntire(line)
            if (match != null) {
                flush()?.let {
                    return SectionSplit.Error(it)
                }
                val name = match.groupValues[1]
                if (!seen.add(name)) {
                    return SectionSplit.Error(
                        invalid(
                            "schemata.snapshot repeats schema section '$name'",
                            Span(path, lineNo, 1, lineNo, maxOf(1, line.length)),
                        )
                    )
                }
                currentName = name
                currentMarkerLine = lineNo
                currentStartLine = lineNo + 1
            } else if (currentName == null) {
                if (line.isNotBlank()) {
                    return SectionSplit.Error(
                        invalid(
                            "schemata.snapshot has unexpected content before its first schema section",
                            Span(path, lineNo, 1, lineNo, maxOf(1, line.length)),
                        )
                    )
                }
            } else {
                currentLines += line
            }
        }
        flush()?.let {
            return SectionSplit.Error(it)
        }
        return SectionSplit.Ok(sections)
    }

    private fun relocateSchema(schema: Schema, path: String): Schema =
        Schema(schema.namespaces.map { relocateNamespace(it, path) })

    private fun relocateNamespace(ns: Namespace, path: String): Namespace =
        ns.copy(
            declarations = ns.declarations.map { relocateDecl(it, path) },
            span = ns.span.copy(file = path),
        )

    private fun relocateDecl(d: TypeDecl, path: String): TypeDecl =
        when (d) {
            is RecordType ->
                d.copy(
                    fields = d.fields.map { relocateField(it, path) },
                    nested = d.nested.map { relocateDecl(it, path) },
                    span = d.span.copy(file = path),
                    nameSpan = d.nameSpan.copy(file = path),
                )
            is EnumType ->
                d.copy(
                    values = d.values.map { relocateEnumValue(it, path) },
                    nested = d.nested.map { relocateDecl(it, path) },
                    span = d.span.copy(file = path),
                    nameSpan = d.nameSpan.copy(file = path),
                )
            is UnionType ->
                d.copy(
                    members = d.members.map { relocateUnionMember(it, path) },
                    nested = d.nested.map { relocateDecl(it, path) },
                    span = d.span.copy(file = path),
                    nameSpan = d.nameSpan.copy(file = path),
                )
        }

    private fun relocateField(f: Field, path: String): Field =
        f.copy(span = f.span.copy(file = path), nameSpan = f.nameSpan.copy(file = path))

    private fun relocateEnumValue(v: EnumValue, path: String): EnumValue =
        v.copy(span = v.span.copy(file = path), nameSpan = v.nameSpan.copy(file = path))

    private fun relocateUnionMember(m: UnionMember, path: String): UnionMember =
        m.copy(span = m.span.copy(file = path))

    private fun cleanVirtualPath(message: String, path: String): String =
        message.replace(Regex(Regex.escape(path) + "#\\d+"), path)

    private fun strictUtf8(bytes: ByteArray): String? =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun invalid(message: String, span: Span): Diagnostic =
        Diagnostic(MigrateCodes.INVALID_SNAPSHOT, message, span, help = SNAPSHOT_HELP)
}
