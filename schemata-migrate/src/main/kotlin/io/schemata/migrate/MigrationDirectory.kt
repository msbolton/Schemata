package io.schemata.migrate

import io.schemata.core.annotations.AnnotationRegistry
import io.schemata.core.ir.Schema
import io.schemata.lang.Diagnostic
import io.schemata.lang.Span
import io.schemata.target.sql.RelationalModel
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes

/** How a stateful run intends to use the migration directory. */
enum class DirectoryMode {
    WRITE,
    CHECK,
    BASELINE,
}

/** One numbered `.sql` file found in a migration directory. */
data class RevisionFile(val revision: Int, val name: String, val path: Path)

/** The validated state of a stateful migration directory. */
sealed interface DirectoryState {
    /**
     * Raw text of `schemata.snapshot` when it was read as UTF-8, for diagnostic source excerpts.
     */
    val snapshotText: String?

    /**
     * Directory and snapshot are consistent for the requested [DirectoryMode]. When [hasSnapshot]
     * is false, [revision] is 0 on greenfield `WRITE` or the highest adopted `.sql` revision on
     * `BASELINE`, and [schema]/[model] are empty.
     */
    data class Ready(
        val revision: Int,
        val hasSnapshot: Boolean,
        val schema: Schema,
        val model: RelationalModel,
        val files: List<RevisionFile>,
        override val snapshotText: String?,
    ) : DirectoryState

    data class Failed(val diagnostics: List<Diagnostic>, override val snapshotText: String?) :
        DirectoryState
}

/**
 * Inspects a stateful migration directory's `.sql` sequence and `schemata.snapshot` and reports any
 * integrity problem as `SCH2703` / `SCH2704` (or `SCH2705` for an uninitialized directory under
 * `--check`).
 */
object MigrationDirectory {
    private val SQL_FILE = Regex("^(\\d{4,})_([a-z0-9]+(?:_[a-z0-9]+)*)\\.sql$")

    fun inspect(
        dir: Path,
        mode: DirectoryMode,
        annotations: AnnotationRegistry,
        newSchemaSpan: Span,
        display: (Path) -> String = { it.toString() },
    ): DirectoryState {
        val snapshotPath = dir.resolve(SnapshotCodec.FILE_NAME)
        val shownDir = display(dir)
        val shownSnapshot = display(snapshotPath)

        val entries =
            if (!Files.exists(dir)) emptyList()
            else if (!dir.isDirectory()) {
                return DirectoryState.Failed(
                    listOf(
                        Diagnostic(
                            MigrateCodes.INVALID_SEQUENCE,
                            "migration path '$shownDir' is not a directory",
                            Span(shownDir, 1, 1, 1, 1),
                            help = "point --dir or [migrate].dir at a directory",
                        )
                    ),
                    null,
                )
            } else {
                try {
                    dir.listDirectoryEntries().sortedBy { it.name }
                } catch (e: IOException) {
                    return DirectoryState.Failed(
                        listOf(
                            Diagnostic(
                                MigrateCodes.INVALID_SEQUENCE,
                                "migration directory '$shownDir' cannot be read: ${e.message ?: e.javaClass.simpleName}",
                                Span(shownDir, 1, 1, 1, 1),
                                help = "check directory permissions on $shownDir",
                            )
                        ),
                        null,
                    )
                }
            }

        val diagnostics = mutableListOf<Diagnostic>()
        val sqlFiles = mutableListOf<RevisionFile>()
        for (entry in entries) {
            val fileName = entry.name
            if (!fileName.endsWith(".sql")) continue
            val shownFile = display(entry)
            if (!entry.isRegularFile()) {
                diagnostics +=
                    Diagnostic(
                        MigrateCodes.INVALID_SEQUENCE,
                        "migration entry '$fileName' is not a regular file",
                        Span(shownFile, 1, 1, 1, 1),
                        help = "remove the directory or move it out of $shownDir",
                    )
                continue
            }
            val match = SQL_FILE.matchEntire(fileName)
            val rev = match?.groupValues?.get(1)?.toIntOrNull()
            if (match == null || rev == null || rev <= 0) {
                diagnostics +=
                    Diagnostic(
                        MigrateCodes.INVALID_SEQUENCE,
                        "migration file '$fileName' is not named <NNNN>_<name>.sql",
                        Span(shownFile, 1, 1, 1, 1),
                        help =
                            "rename it to a four-digit number and lower_snake slug, for example '0001_initial.sql', or move non-migration SQL out of the directory",
                    )
                continue
            }
            sqlFiles += RevisionFile(rev, fileName, entry)
        }

        if (diagnostics.isEmpty()) {
            val byNumber = sqlFiles.groupBy { it.revision }.toSortedMap()
            for ((rev, group) in byNumber) {
                if (group.size > 1) {
                    val sorted = group.sortedBy { it.name }
                    val first = sorted[0]
                    val second = sorted[1]
                    diagnostics +=
                        Diagnostic(
                            MigrateCodes.INVALID_SEQUENCE,
                            "migration number ${SnapshotCodec.padRevision(rev)} is used by both '${first.name}' and '${second.name}'",
                            Span(display(second.path), 1, 1, 1, 1),
                            help =
                                "remove or renumber the later branch's migration and rerun schemata migrate",
                        )
                }
            }
            if (diagnostics.isEmpty() && byNumber.isNotEmpty()) {
                val max = byNumber.lastKey()
                for (expected in 1..max) {
                    if (expected !in byNumber) {
                        val next = byNumber.tailMap(expected).values.first().first()
                        diagnostics +=
                            Diagnostic(
                                MigrateCodes.INVALID_SEQUENCE,
                                "migration number ${SnapshotCodec.padRevision(expected)} is missing before '${next.name}'",
                                Span(display(next.path), 1, 1, 1, 1),
                                help =
                                    "restore the missing migration file or renumber the files sequentially from 0001",
                            )
                        break
                    }
                }
            }
        }

        val snapshotExists = Files.exists(snapshotPath)
        var snapshotText: String? = null
        var snapshotValid: SnapshotResult.Valid? = null
        if (snapshotExists) {
            if (!snapshotPath.isRegularFile()) {
                diagnostics +=
                    Diagnostic(
                        MigrateCodes.INVALID_SNAPSHOT,
                        "schemata.snapshot is not a regular file",
                        Span(shownSnapshot, 1, 1, 1, 1),
                        help =
                            "restore schemata.snapshot from version control, or regenerate the migration directory",
                    )
            } else {
                val bytes =
                    try {
                        snapshotPath.readBytes()
                    } catch (e: IOException) {
                        diagnostics +=
                            Diagnostic(
                                MigrateCodes.INVALID_SNAPSHOT,
                                "schemata.snapshot cannot be read: ${e.message ?: e.javaClass.simpleName}",
                                Span(shownSnapshot, 1, 1, 1, 1),
                                help =
                                    "restore schemata.snapshot from version control, or regenerate the migration directory",
                            )
                        null
                    }
                if (bytes != null) {
                    when (val parsed = SnapshotCodec.parse(bytes, shownSnapshot, annotations)) {
                        is SnapshotResult.Valid -> {
                            snapshotValid = parsed
                            snapshotText = parsed.text
                        }
                        is SnapshotResult.Invalid -> {
                            snapshotText = parsed.text
                            diagnostics += parsed.diagnostics
                        }
                    }
                }
            }
        }

        if (diagnostics.isNotEmpty()) {
            return DirectoryState.Failed(diagnostics, snapshotText)
        }

        val ordered = sqlFiles.sortedBy { it.revision }
        val highestSql = ordered.lastOrNull()?.revision ?: 0

        return when (mode) {
            DirectoryMode.BASELINE -> {
                if (snapshotValid != null) {
                    DirectoryState.Failed(
                        listOf(
                            Diagnostic(
                                MigrateCodes.INVALID_SEQUENCE,
                                "schemata.snapshot already exists at revision ${SnapshotCodec.padRevision(snapshotValid.revision)}",
                                Span(shownSnapshot, 1, 1, 1, 1),
                                help =
                                    "run schemata migrate without --baseline to write the next migration",
                            )
                        ),
                        snapshotText,
                    )
                } else {
                    DirectoryState.Ready(
                        revision = highestSql,
                        hasSnapshot = false,
                        schema = Schema(emptyList()),
                        model = RelationalModel(emptyList()),
                        files = ordered,
                        snapshotText = null,
                    )
                }
            }
            DirectoryMode.WRITE,
            DirectoryMode.CHECK -> {
                if (snapshotValid != null) {
                    if (highestSql != snapshotValid.revision) {
                        val found =
                            if (highestSql == 0) "no .sql files"
                            else "migrations through ${SnapshotCodec.padRevision(highestSql)}"
                        DirectoryState.Failed(
                            listOf(
                                Diagnostic(
                                    MigrateCodes.INVALID_SEQUENCE,
                                    "schemata.snapshot is at revision ${SnapshotCodec.padRevision(snapshotValid.revision)}, while the directory holds $found",
                                    Span(shownSnapshot, 1, 1, 1, 1),
                                    help =
                                        "restore the matching files and schemata.snapshot from version control, or regenerate the latest migration",
                                )
                            ),
                            snapshotText,
                        )
                    } else {
                        DirectoryState.Ready(
                            revision = snapshotValid.revision,
                            hasSnapshot = true,
                            schema = snapshotValid.schema,
                            model = snapshotValid.model,
                            files = ordered,
                            snapshotText = snapshotText,
                        )
                    }
                } else if (highestSql > 0) {
                    val noun = if (ordered.size == 1) ".sql file" else ".sql files"
                    DirectoryState.Failed(
                        listOf(
                            Diagnostic(
                                MigrateCodes.INVALID_SEQUENCE,
                                "migration directory holds ${ordered.size} $noun without schemata.snapshot",
                                Span(display(ordered.first().path), 1, 1, 1, 1),
                                help =
                                    "run schemata migrate --baseline to adopt the existing sequence at the current schema, or restore schemata.snapshot",
                            )
                        ),
                        null,
                    )
                } else if (mode == DirectoryMode.CHECK) {
                    DirectoryState.Failed(
                        listOf(
                            Diagnostic(
                                MigrateCodes.PENDING_MIGRATION,
                                "migration directory '$shownDir' has no schemata.snapshot",
                                newSchemaSpan,
                                help =
                                    "run schemata migrate to write the initial migration, or schemata migrate --baseline for an existing database",
                            )
                        ),
                        null,
                    )
                } else {
                    DirectoryState.Ready(
                        revision = 0,
                        hasSnapshot = false,
                        schema = Schema(emptyList()),
                        model = RelationalModel(emptyList()),
                        files = emptyList(),
                        snapshotText = null,
                    )
                }
            }
        }
    }
}
