package io.schemata.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import io.schemata.cli.report.MigrateRenderer
import io.schemata.cli.report.Report
import io.schemata.cli.report.Skipped
import io.schemata.cli.report.Written
import io.schemata.config.AnnotationDefaults
import io.schemata.config.ProjectConfig
import io.schemata.core.Suggest
import io.schemata.core.ir.QualifiedName
import io.schemata.core.ir.Schema
import io.schemata.evolution.Comparison
import io.schemata.evolution.Evolution
import io.schemata.evolution.SqlRules
import io.schemata.lang.Diagnostic
import io.schemata.lang.Severity
import io.schemata.migrate.DirectoryMode
import io.schemata.migrate.DirectoryState
import io.schemata.migrate.MigrateCodes
import io.schemata.migrate.Migration
import io.schemata.migrate.MigrationDirectory
import io.schemata.migrate.MigrationRenderer
import io.schemata.migrate.Planner
import io.schemata.migrate.Side
import io.schemata.migrate.Slugs
import io.schemata.migrate.SnapshotCodec
import io.schemata.migrate.SnapshotProjection
import io.schemata.target.ProtoLayout
import io.schemata.target.sql.SqlTarget
import java.nio.file.Path
import kotlin.io.path.Path

class MigrateCommand : CliktCommand(name = "migrate") {
    override fun help(context: Context) =
        "Write the Postgres DDL that carries a database from one schema version to the next."

    private val outFlag by
        option("--out", help = "Output directory for OLD NEW (default: out)")
            .path(canBeFile = false)

    private val dirFlag by
        option("--dir", help = "Stateful migration directory (default: migrations)")
            .path(canBeFile = false)

    private val nameFlag by
        option("--name", help = "Migration name slug in lower_snake (stateful mode)")

    private val baselineFlag by
        option(
                "--baseline",
                help = "Write schemata.snapshot at the current schema without a .sql file",
            )
            .flag()

    private val checkFlag by
        option(
                "--check",
                help =
                    "Write nothing; exit 1 if the migration directory has drift or sequence errors",
            )
            .flag()

    private val allowDestructiveFlag by
        option(
                "--allow-destructive",
                help = "Write steps that lose data, reporting each as a warning",
            )
            .flag()

    private val reporting by ReportingOptions()

    private val configuration by ConfigOptions()

    private val paths by argument("PATHS").path(mustExist = true).multiple()

    override fun run() {
        val statefulFlags = dirFlag != null || nameFlag != null || baselineFlag || checkFlag
        if (outFlag != null && statefulFlags) {
            throw usageError(
                "--out applies only to 'schemata migrate OLD NEW'; use --dir for a migration directory"
            )
        }
        if (outFlag != null && paths.size != 2) {
            throw usageError("--out requires two schema paths: OLD and NEW")
        }
        if (baselineFlag && checkFlag) {
            throw usageError("--baseline and --check are mutually exclusive")
        }
        if (baselineFlag && nameFlag != null) {
            throw usageError("--baseline writes no .sql file and does not take --name")
        }
        if (checkFlag && nameFlag != null) {
            throw usageError("--check writes no .sql file and does not take --name")
        }
        nameFlag?.let { slug ->
            if (!Slugs.isValid(slug)) {
                val suggestion = Suggest.example(slug, Suggest.lowerSnake(slug))
                val suffix = suggestion?.let { ", for example '$it'" } ?: ""
                throw usageError("--name '$slug' must be lower_snake$suffix")
            }
        }

        val config = configuration.resolve(this, reporting)
        val style = reporting.resolve(config)
        val strict = compileStrict(reporting.strict, config)
        // Like --strict, the file can turn this on but never off.
        val allowDestructive =
            allowDestructiveFlag || config?.migrate?.allowDestructive?.value == true
        val layout = configuredProtoLayout(null, config)

        if (!statefulFlags && paths.size == 2) {
            runStateless(
                paths[0],
                paths[1],
                outFlag ?: Path("out"),
                config,
                style,
                strict,
                allowDestructive,
                layout,
            )
        } else {
            runStateful(config, style, strict, allowDestructive, layout)
        }
    }

    private fun runStateless(
        old: Path,
        new: Path,
        out: Path,
        config: ProjectConfig?,
        style: ReportStyle,
        strict: Boolean,
        allowDestructive: Boolean,
        layout: ProtoLayout,
    ) {
        val oldSources = loadSources(listOf(old))
        val newSources = loadSources(listOf(new))
        // The `[proto]` keys join both sides as `compile` would expand them under the file's
        // layout. The SQL rules read no package, so `migrate` takes no --proto-layout.
        val oldAnalyzed = analyzeSide(oldSources, config, layout)
        val newAnalyzed = analyzeSide(newSources, config, layout)
        val sources = reportSources(newSources + oldSources, config)
        val failures = cannotDiff(oldAnalyzed, newAnalyzed)
        if (failures.isNotEmpty()) {
            val report = Report.of(failures, emptyList(), emptyList(), strict = strict)
            if (style.format == Format.JSON) {
                echo(
                    MigrateRenderer.json(Migrated.EMPTY, report, emptyList(), failures),
                    trailingNewline = false,
                )
                throw ProgramResult(report.exitCode)
            }
            emit(this, report, sources, style, out.toString())
            return
        }
        val migrated = migrate(oldAnalyzed.schema!!, newAnalyzed.schema!!, allowDestructive)
        val files =
            if (migrated.lowered) MigrationRenderer.files(migrated.migration, allowDestructive)
            else emptyList()
        val report = migrateReport(migrated, files, strict)
        val writes = report.written.isNotEmpty()
        if (writes) files.forEach { (path, content) -> writeOutput(out.resolve(path), content) }
        when (style.format) {
            Format.JSON -> {
                echo(
                    MigrateRenderer.json(migrated, report, if (writes) files else emptyList()),
                    trailingNewline = false,
                )
                if (report.exitCode != 0) throw ProgramResult(report.exitCode)
            }
            Format.HUMAN -> {
                if (migrated.lowered) echo(MigrateRenderer.steps(migrated.migration), err = true)
                emit(this, report, sources, style, out.toString())
            }
        }
    }

    private fun runStateful(
        config: ProjectConfig?,
        style: ReportStyle,
        strict: Boolean,
        allowDestructive: Boolean,
        layout: ProtoLayout,
    ) {
        val migDir = migrateDirectory(dirFlag, config)
        val shownDir = migDir.toString()
        val newSources = loadSources(inputPaths(paths, config), config)
        val mode =
            when {
                baselineFlag -> DirectoryMode.BASELINE
                checkFlag -> DirectoryMode.CHECK
                else -> DirectoryMode.WRITE
            }
        val outcome =
            evaluateStateful(
                dir = migDir,
                shownDir = shownDir,
                newSources = newSources,
                mode = mode,
                name = nameFlag,
                strict = strict,
                allowDestructive = allowDestructive,
                config = config,
                layout = layout,
            )
        var sources = reportSources(newSources, config)
        outcome.snapshotText?.let { text ->
            sources =
                sources.plus(
                    displayUnder(migDir, shownDir, migDir.resolve(SnapshotCodec.FILE_NAME)),
                    text,
                )
        }
        if (outcome.writeFiles.isNotEmpty()) {
            outcome.writeFiles.forEach { (path, content) -> writeOutput(path, content) }
        }
        when (style.format) {
            Format.JSON -> {
                echo(
                    MigrateRenderer.json(
                        outcome.migrated,
                        outcome.report,
                        outcome.jsonFiles,
                        outcome.errors,
                        stepFile = outcome.stepFile,
                    ),
                    trailingNewline = false,
                )
                if (outcome.report.exitCode != 0) throw ProgramResult(outcome.report.exitCode)
            }
            Format.HUMAN -> {
                if (outcome.printSteps) {
                    echo(
                        MigrateRenderer.steps(
                            outcome.migrated.migration,
                            singleFile = outcome.stepFile,
                            implicitOrdinals = outcome.implicitOrdinals,
                        ),
                        err = true,
                    )
                }
                emit(this, outcome.report, sources, style, out = "")
            }
        }
    }
}

/** Everything a stateful `schemata migrate` run computes before writing or printing. */
internal data class StatefulOutcome(
    val migrated: Migrated,
    val report: Report,
    val diagnostics: List<Diagnostic>,
    val errors: List<Diagnostic>,
    val writeFiles: List<Pair<Path, String>>,
    val jsonFiles: List<Pair<String, String>>,
    val stepFile: String?,
    val printSteps: Boolean,
    val implicitOrdinals: Set<QualifiedName>,
    val snapshotText: String?,
)

internal fun displayUnder(dir: Path, shownDir: String, entry: Path): String =
    if (entry == dir) shownDir else "$shownDir/${entry.fileName}"

/**
 * Evaluates a stateful migration directory run without performing disk writes, so both the CLI
 * command and the diagnostic fixture harness run the exact same logic.
 */
internal fun evaluateStateful(
    dir: Path,
    shownDir: String,
    newSources: List<SourceInput>,
    mode: DirectoryMode,
    name: String?,
    strict: Boolean,
    allowDestructive: Boolean,
    config: ProjectConfig?,
    layout: ProtoLayout,
): StatefulOutcome {
    val newAnalyzed = Pipeline.analyze(newSources, strict = strict)
    if (newAnalyzed.schema == null) {
        val report = Report.of(newAnalyzed.diagnostics, emptyList(), emptyList(), strict = strict)
        return StatefulOutcome(
            migrated = Migrated.EMPTY,
            report = report,
            diagnostics = newAnalyzed.diagnostics,
            errors = newAnalyzed.diagnostics,
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = null,
            printSteps = false,
            implicitOrdinals = emptySet(),
            snapshotText = null,
        )
    }
    val configuredNew =
        config?.let {
            AnnotationDefaults.apply(newAnalyzed.schema, it, Pipeline.annotations, layout)
        } ?: newAnalyzed.schema
    val newProjected = SnapshotProjection.project(configuredNew)
    val newLowered = SqlTarget.lower(newProjected)
    val sqlErrors = newLowered.diagnostics.filter { it.severity == Severity.ERROR }
    if (sqlErrors.isNotEmpty()) {
        val report = Report.of(sqlErrors, emptyList(), emptyList(), strict = strict)
        return StatefulOutcome(
            migrated =
                Migrated(
                    Migration(emptyList()),
                    Comparison(emptyList(), emptyList()),
                    sqlErrors,
                    lowered = false,
                ),
            report = report,
            diagnostics = sqlErrors,
            errors = sqlErrors,
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = null,
            printSteps = false,
            implicitOrdinals = emptySet(),
            snapshotText = null,
        )
    }

    val newSpan = newProjected.namespaces.first().span
    val state =
        MigrationDirectory.inspect(dir, mode, Pipeline.annotations, newSpan) { entry ->
            displayUnder(dir, shownDir, entry)
        }
    if (state is DirectoryState.Failed) {
        val report = Report.of(state.diagnostics, emptyList(), emptyList(), strict = strict)
        return StatefulOutcome(
            migrated = Migrated.EMPTY,
            report = report,
            diagnostics = state.diagnostics,
            errors = state.diagnostics,
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = null,
            printSteps = false,
            implicitOrdinals = emptySet(),
            snapshotText = state.snapshotText,
        )
    }
    val ready = state as DirectoryState.Ready

    if (mode == DirectoryMode.BASELINE) {
        val snapshotContent = SnapshotCodec.render(ready.revision, newProjected)
        val snapshotPath = dir.resolve(SnapshotCodec.FILE_NAME)
        val shownSnapshot = "$shownDir/${SnapshotCodec.FILE_NAME}"
        val report =
            Report.of(
                emptyList(),
                listOf(Written(shownDir, SnapshotCodec.FILE_NAME)),
                emptyList(),
                strict = strict,
            )
        return StatefulOutcome(
            migrated = Migrated.EMPTY,
            report = report,
            diagnostics = emptyList(),
            errors = emptyList(),
            writeFiles = listOf(snapshotPath to snapshotContent),
            jsonFiles = listOf(shownSnapshot to snapshotContent),
            stepFile = null,
            printSteps = false,
            implicitOrdinals = emptySet(),
            snapshotText = null,
        )
    }

    if (ready.hasSnapshot) {
        val disjointError = disjoint(ready.schema, newProjected)
        if (disjointError != null) {
            val failures = listOf(disjointError)
            val report = Report.of(failures, emptyList(), emptyList(), strict = strict)
            return StatefulOutcome(
                migrated = Migrated.EMPTY,
                report = report,
                diagnostics = failures,
                errors = failures,
                writeFiles = emptyList(),
                jsonFiles = emptyList(),
                stepFile = null,
                printSteps = false,
                implicitOrdinals = emptySet(),
                snapshotText = ready.snapshotText,
            )
        }
    }

    val comparison = Evolution.compare(ready.schema, newProjected, listOf(SqlRules))
    val migration =
        Planner.plan(Side(ready.schema, ready.model), Side(newProjected, newLowered.model))
    val diagnostics = MigrateCodes.diagnostics(migration, allowDestructive)
    val migrated = Migrated(migration, comparison, diagnostics, lowered = true)
    val sqlImplicitOrdinals =
        newAnalyzed.implicitOrdinals.filter { newProjected.lookupOrNull(it) != null }.toSet()

    if (migration.isEmpty) {
        val report =
            if (mode == DirectoryMode.CHECK)
                Report(emptyList(), emptyList(), emptyList(), checkOnly = true)
            else Report.of(emptyList(), emptyList(), emptyList(), strict = strict)
        return StatefulOutcome(
            migrated = migrated,
            report = report,
            diagnostics = emptyList(),
            errors = emptyList(),
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = null,
            printSteps = true,
            implicitOrdinals = emptySet(),
            snapshotText = ready.snapshotText,
        )
    }

    val nextRev = ready.revision + 1
    val slug = name ?: Slugs.derive(migration, initial = !ready.hasSnapshot)
    val sqlFileName = "${SnapshotCodec.padRevision(nextRev)}_$slug.sql"
    val shownSqlPath = "$shownDir/$sqlFileName"
    val shownSnapshotPath = "$shownDir/${SnapshotCodec.FILE_NAME}"

    if (mode == DirectoryMode.CHECK) {
        val count = migration.steps.size
        val stepNoun = if (count == 1) "unmigrated step" else "unmigrated steps"
        val pending =
            Diagnostic(
                MigrateCodes.PENDING_MIGRATION,
                "schema has $count $stepNoun",
                migration.steps.first().subject.span,
                help = "run schemata migrate to write $shownSqlPath",
            )
        val checkDiagnostics = listOf(pending)
        val report = Report.of(checkDiagnostics, emptyList(), emptyList(), strict = strict)
        return StatefulOutcome(
            migrated = migrated,
            report = report,
            diagnostics = checkDiagnostics,
            errors = checkDiagnostics,
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = shownSqlPath,
            printSteps = true,
            implicitOrdinals = sqlImplicitOrdinals,
            snapshotText = ready.snapshotText,
        )
    }

    val errorCount =
        diagnostics.count {
            it.severity == Severity.ERROR || (strict && it.severity == Severity.WARNING)
        }
    return if (errorCount == 0) {
        val sqlContent = MigrationRenderer.renderAll(migration, allowDestructive)
        val snapshotContent = SnapshotCodec.render(nextRev, newProjected)
        val report =
            Report.of(
                diagnostics,
                listOf(Written(shownDir, sqlFileName), Written(shownDir, SnapshotCodec.FILE_NAME)),
                emptyList(),
                strict = strict,
            )
        StatefulOutcome(
            migrated = migrated,
            report = report,
            diagnostics = diagnostics,
            errors = emptyList(),
            writeFiles =
                listOf(
                    dir.resolve(sqlFileName) to sqlContent,
                    dir.resolve(SnapshotCodec.FILE_NAME) to snapshotContent,
                ),
            jsonFiles = listOf(shownSqlPath to sqlContent, shownSnapshotPath to snapshotContent),
            stepFile = shownSqlPath,
            printSteps = true,
            implicitOrdinals = sqlImplicitOrdinals,
            snapshotText = ready.snapshotText,
        )
    } else {
        val report =
            Report.of(
                diagnostics,
                emptyList(),
                listOf(Skipped(shownDir, errorCount)),
                strict = strict,
            )
        StatefulOutcome(
            migrated = migrated,
            report = report,
            diagnostics = diagnostics,
            errors = emptyList(),
            writeFiles = emptyList(),
            jsonFiles = emptyList(),
            stepFile = shownSqlPath,
            printSteps = true,
            implicitOrdinals = sqlImplicitOrdinals,
            snapshotText = ready.snapshotText,
        )
    }
}

/**
 * The report for a `migrate` run: the files are written only when nothing promotes to an error
 * (strict promotes every warning), else the run is reported as skipped with that error count.
 */
internal fun migrateReport(
    migrated: Migrated,
    files: List<Pair<String, String>>,
    strict: Boolean,
): Report {
    val errors =
        migrated.diagnostics.count {
            it.severity == Severity.ERROR || (strict && it.severity == Severity.WARNING)
        }
    val written = if (errors == 0) files.map { Written("migrate", it.first) } else emptyList()
    val skipped =
        if (errors > 0 && files.isNotEmpty()) listOf(Skipped("migrate", errors)) else emptyList()
    return Report.of(migrated.diagnostics, written, skipped, strict)
}

/**
 * Everything `schemata migrate` computes before rendering, so tests and fixtures see the same
 * thing.
 */
internal data class Migrated(
    val migration: Migration,
    /** The SQL rulebook's judgement of the same two schemas, for the JSON `changes`. */
    val comparison: Comparison,
    /**
     * The SQL lowering's errors on either side when there are any, else the migration's own
     * diagnostics; the lowering's warnings belong to `compile`.
     */
    val diagnostics: List<Diagnostic>,
    /** False when a side had an SQL error: nothing is planned. */
    val lowered: Boolean,
) {
    companion object {
        val EMPTY =
            Migrated(
                Migration(emptyList()),
                Comparison(emptyList(), emptyList()),
                emptyList(),
                false,
            )
    }
}

internal fun migrate(old: Schema, new: Schema, allowDestructive: Boolean): Migrated {
    val comparison = Evolution.compare(old, new, listOf(SqlRules))
    val oldLowered = SqlTarget.lower(old)
    val newLowered = SqlTarget.lower(new)
    val errors =
        (oldLowered.diagnostics + newLowered.diagnostics).filter { it.severity == Severity.ERROR }
    if (errors.isNotEmpty())
        return Migrated(Migration(emptyList()), comparison, errors, lowered = false)
    val migration = Planner.plan(Side(old, oldLowered.model), Side(new, newLowered.model))
    return Migrated(
        migration,
        comparison,
        MigrateCodes.diagnostics(migration, allowDestructive),
        lowered = true,
    )
}
