package io.schemata.migrate

import io.schemata.core.annotations.AnnotationRegistry
import io.schemata.core.annotations.CoreAnnotations
import io.schemata.lang.Span
import io.schemata.target.sql.SqlAnnotations
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class MigrationDirectoryTest {
    @TempDir lateinit var tmp: Path

    private val annotations = AnnotationRegistry(CoreAnnotations.specs + SqlAnnotations.specs)
    private val dummySpan = Span("s.schemata", 1, 1, 1, 1)
    private val sampleSide = side("schema s\nmodel Customer { #1 id uuid { id } }")

    private fun inspect(dir: Path, mode: DirectoryMode): DirectoryState =
        MigrationDirectory.inspect(dir, mode, annotations, dummySpan) {
            if (it == dir) "migrations" else "migrations/${it.fileName}"
        }

    @Test
    fun `missing directory is ready at revision 0 for write and baseline, pending for check`() {
        val dir = tmp.resolve("migrations")
        val write = assertIs<DirectoryState.Ready>(inspect(dir, DirectoryMode.WRITE))
        assertEquals(0, write.revision)
        assertFalse(write.hasSnapshot)

        val baseline = assertIs<DirectoryState.Ready>(inspect(dir, DirectoryMode.BASELINE))
        assertEquals(0, baseline.revision)
        assertFalse(baseline.hasSnapshot)

        val check = assertIs<DirectoryState.Failed>(inspect(dir, DirectoryMode.CHECK))
        assertEquals(MigrateCodes.PENDING_MIGRATION, check.diagnostics.single().code)
    }

    @Test
    fun `contiguous sequence matching snapshot is ready and ignores non-sql files`() {
        val dir = tmp.resolve("migrations").apply { createDirectories() }
        dir.resolve(".gitkeep").writeText("")
        dir.resolve("README.md").writeText("docs")
        dir.resolve("0001_initial.sql").writeText("BEGIN;\nCOMMIT;\n")
        dir.resolve("0002_add_tier.sql").writeText("BEGIN;\nCOMMIT;\n")
        dir.resolve(SnapshotCodec.FILE_NAME).writeText(SnapshotCodec.render(2, sampleSide.schema))

        val ready = assertIs<DirectoryState.Ready>(inspect(dir, DirectoryMode.CHECK))
        assertEquals(2, ready.revision)
        assertTrue(ready.hasSnapshot)
        assertEquals(listOf("0001_initial.sql", "0002_add_tier.sql"), ready.files.map { it.name })
    }

    @Test
    fun `rejects bad sql filename, duplicate numbers, gaps, and snapshot revision mismatch`() {
        val badName = tmp.resolve("bad").apply { createDirectories() }
        badName.resolve("seed.sql").writeText("SELECT 1;")
        assertEquals(
            MigrateCodes.INVALID_SEQUENCE,
            assertIs<DirectoryState.Failed>(inspect(badName, DirectoryMode.WRITE))
                .diagnostics
                .single()
                .code,
        )

        val dup = tmp.resolve("dup").apply { createDirectories() }
        dup.resolve("0001_a.sql").writeText("")
        dup.resolve("0002_a.sql").writeText("")
        dup.resolve("0002_b.sql").writeText("")
        assertEquals(
            MigrateCodes.INVALID_SEQUENCE,
            assertIs<DirectoryState.Failed>(inspect(dup, DirectoryMode.CHECK))
                .diagnostics
                .single()
                .code,
        )

        val gap = tmp.resolve("gap").apply { createDirectories() }
        gap.resolve("0001_a.sql").writeText("")
        gap.resolve("0003_c.sql").writeText("")
        val gapFail = assertIs<DirectoryState.Failed>(inspect(gap, DirectoryMode.CHECK))
        assertEquals(MigrateCodes.INVALID_SEQUENCE, gapFail.diagnostics.single().code)
        assertTrue("0002 is missing" in gapFail.diagnostics.single().message)

        val mismatch = tmp.resolve("mismatch").apply { createDirectories() }
        mismatch.resolve("0001_initial.sql").writeText("")
        mismatch.resolve("0002_second.sql").writeText("")
        mismatch
            .resolve(SnapshotCodec.FILE_NAME)
            .writeText(SnapshotCodec.render(1, sampleSide.schema))
        val mismatchFail = assertIs<DirectoryState.Failed>(inspect(mismatch, DirectoryMode.CHECK))
        assertEquals(MigrateCodes.INVALID_SEQUENCE, mismatchFail.diagnostics.single().code)
        assertTrue("revision 0001" in mismatchFail.diagnostics.single().message)
    }

    @Test
    fun `baseline adopts existing contiguous sql sequence and refuses existing snapshot`() {
        val dir = tmp.resolve("brownfield").apply { createDirectories() }
        dir.resolve("0001_legacy.sql").writeText("BEGIN;\nCOMMIT;\n")
        dir.resolve("0002_billing.sql").writeText("BEGIN;\nCOMMIT;\n")

        // Write without snapshot rejects orphan .sql files.
        val orphan = assertIs<DirectoryState.Failed>(inspect(dir, DirectoryMode.WRITE))
        assertEquals(MigrateCodes.INVALID_SEQUENCE, orphan.diagnostics.single().code)

        // Baseline adopts revision 2.
        val adopted = assertIs<DirectoryState.Ready>(inspect(dir, DirectoryMode.BASELINE))
        assertEquals(2, adopted.revision)
        assertFalse(adopted.hasSnapshot)

        // Once snapshot exists, baseline refuses.
        dir.resolve(SnapshotCodec.FILE_NAME).writeText(SnapshotCodec.render(2, sampleSide.schema))
        val exists = assertIs<DirectoryState.Failed>(inspect(dir, DirectoryMode.BASELINE))
        assertEquals(MigrateCodes.INVALID_SEQUENCE, exists.diagnostics.single().code)
    }
}
