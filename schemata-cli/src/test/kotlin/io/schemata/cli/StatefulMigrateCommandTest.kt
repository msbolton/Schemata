package io.schemata.cli

import com.github.ajalt.clikt.testing.test
import io.schemata.migrate.SnapshotCodec
import io.schemata.target.sql.SqlTarget
import io.schemata.testkit.Postgres
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

class StatefulMigrateCommandTest {
    @TempDir lateinit var tmp: Path

    private val v1 =
        """
        schema shop

        model Customer {
          #1 id   uuid   { id }
          #2 name string { max 100 }
          #3 note string?
        }
        """
            .trimIndent() + "\n"

    private fun writeSchema(name: String, content: String): Path =
        tmp.resolve("schemas/$name").apply {
            parent.createDirectories()
            writeText(content)
        }

    private fun writeToml(content: String): Path =
        tmp.resolve("schemata.toml").apply { writeText(content) }

    @Test
    fun `greenfield initial, incremental, auto-slug, named, no-op, and non-sql edits`() {
        val toml =
            writeToml(
                """
                [sources]
                paths = ["schemas"]

                [migrate]
                dir = "migrations"
                """
                    .trimIndent() + "\n"
            )
        writeSchema("shop.schemata", v1)
        val migDir = tmp.resolve("migrations")

        // 1. Greenfield initial migration (0001_initial.sql + schemata.snapshot)
        val r1 = MigrateCommand().test("--config $toml")
        assertEquals(0, r1.statusCode, r1.stderr)
        assertTrue(r1.stderr.contains("wrote 2 files to ${migDir}"), r1.stderr)
        assertTrue(
            migDir
                .resolve("0001_initial.sql")
                .readText()
                .contains("CREATE TABLE \"shop\".\"customer\"")
        )
        assertTrue(
            migDir.resolve(SnapshotCodec.FILE_NAME).readText().startsWith("// revision: 0001\n")
        )

        // 2. Immediate rerun is a no-op
        val noop = MigrateCommand().test("--config $toml")
        assertEquals(0, noop.statusCode, noop.stderr)
        assertEquals("no changes\n\nno diagnostics\n", noop.stderr)
        assertEquals(2, migDir.listDirectoryEntries().size)

        // 3. Adding a service and @proto attribute produces no SQL migration and leaves snapshot
        // alone
        val snapshotBefore = migDir.resolve(SnapshotCodec.FILE_NAME).readText()
        writeSchema(
            "shop.schemata",
            v1.replace("schema shop", "schema shop @proto(package: \"shop.v1\")") +
                "\nservice Customers { #1 get(Customer): Customer }\n",
        )
        val nonSqlCheck = MigrateCommand().test("--config $toml --check")
        assertEquals(0, nonSqlCheck.statusCode, nonSqlCheck.stderr)
        val nonSqlRun = MigrateCommand().test("--config $toml")
        assertEquals(0, nonSqlRun.statusCode, nonSqlRun.stderr)
        assertEquals(snapshotBefore, migDir.resolve(SnapshotCodec.FILE_NAME).readText())
        assertEquals(2, migDir.listDirectoryEntries().size)

        // 4. Adding a column derives slug automatically (0002_add_customer_tier.sql)
        val v2 = v1.replace("#3 note string?", "#3 note string?\n  #4 tier int32?")
        writeSchema("shop.schemata", v2)
        val r2 = MigrateCommand().test("--config $toml")
        assertEquals(0, r2.statusCode, r2.stderr)
        assertTrue(
            migDir.resolve("0002_add_customer_tier.sql").readText().contains("ADD COLUMN \"tier\"")
        )
        assertTrue(
            migDir.resolve(SnapshotCodec.FILE_NAME).readText().startsWith("// revision: 0002\n")
        )

        // 5. Explicit --name sets the slug (0003_rename_customer_note.sql)
        val v3 = v2.replace("#3 note string?", "#3 bio string?")
        writeSchema("shop.schemata", v3)
        val r3 = MigrateCommand().test("--config $toml --name rename_customer_note")
        assertEquals(0, r3.statusCode, r3.stderr)
        val sql3 = migDir.resolve("0003_rename_customer_note.sql").readText()
        assertTrue(sql3.contains("RENAME COLUMN \"note\" TO \"bio\""), sql3)
    }

    @Test
    fun `changing sql schema default in schemata toml produces a SET SCHEMA migration`() {
        val toml =
            writeToml(
                """
                [sources]
                paths = ["schemas"]

                [migrate]
                dir = "migrations"

                [sql]
                schema = "v1_shop"
                """
                    .trimIndent() + "\n"
            )
        writeSchema("shop.schemata", v1)
        val migDir = tmp.resolve("migrations")

        assertEquals(0, MigrateCommand().test("--config $toml").statusCode)
        assertTrue(
            migDir
                .resolve("0001_initial.sql")
                .readText()
                .contains("CREATE SCHEMA IF NOT EXISTS \"v1_shop\"")
        )

        // Change [sql] schema in schemata.toml without touching shop.schemata
        writeToml(
            """
            [sources]
            paths = ["schemas"]

            [migrate]
            dir = "migrations"

            [sql]
            schema = "v2_shop"
            """
                .trimIndent() + "\n"
        )
        val r2 = MigrateCommand().test("--config $toml --name move_schema")
        assertEquals(0, r2.statusCode, r2.stderr)
        val sql2 = migDir.resolve("0002_move_schema.sql").readText()
        assertTrue(
            sql2.contains("ALTER TABLE \"v1_shop\".\"customer\" SET SCHEMA \"v2_shop\""),
            sql2,
        )
    }

    @Test
    fun `destructive drop quotes schemata snapshot line and requires allow-destructive`() {
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        writeSchema("shop.schemata", v1)
        assertEquals(0, MigrateCommand().test("--config $toml").statusCode)

        writeSchema("shop.schemata", v1.replace("  #3 note string?\n", ""))
        val blocked = MigrateCommand().test("--config $toml")
        assertEquals(1, blocked.statusCode)
        assertTrue(blocked.stderr.contains("error[SCH2701]"), blocked.stderr)
        assertTrue(blocked.stderr.contains("schemata.snapshot:"), blocked.stderr)
        assertTrue(blocked.stderr.contains("#3 note"), blocked.stderr)
        assertEquals(2, tmp.resolve("migrations").listDirectoryEntries().size)

        val allowed = MigrateCommand().test("--config $toml --allow-destructive")
        assertEquals(2, allowed.statusCode, allowed.stderr)
        assertTrue(allowed.stderr.contains("warning[SCH2701]"), allowed.stderr)
        assertTrue(
            tmp.resolve("migrations/0002_drop_customer_note.sql").readText().contains("-- SCH2701:")
        )
    }

    @Test
    fun `implicit ordinals print trailer note without strict and fail with SCH1014 under strict`() {
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        writeSchema(
            "shop.schemata",
            """
            schema shop
            model Customer {
              id uuid { id }
              name string { max 100 }
            }
            """
                .trimIndent() + "\n",
        )

        val strictRun = MigrateCommand().test("--config $toml --strict")
        assertEquals(1, strictRun.statusCode)
        assertTrue(strictRun.stderr.contains("error[SCH1014]"), strictRun.stderr)
        assertFalse(tmp.resolve("migrations").toFile().exists())

        val laxRun = MigrateCommand().test("--config $toml")
        assertEquals(0, laxRun.statusCode, laxRun.stderr)
        assertTrue(
            laxRun.stderr.contains("note: 1 declaration has implicit ordinals; run check --strict"),
            laxRun.stderr,
        )
        // Snapshot still records explicit #1, #2 ordinals.
        val snap = tmp.resolve("migrations/${SnapshotCodec.FILE_NAME}").readText()
        assertTrue("#1 id" in snap && "#2 name" in snap, snap)
    }

    @Test
    fun `baseline supports empty and brownfield directories and refuses existing snapshot`() {
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        writeSchema("shop.schemata", v1)
        val migDir = tmp.resolve("migrations")

        // Empty directory baseline -> revision 0000, no .sql file
        val base1 = MigrateCommand().test("--config $toml --baseline")
        assertEquals(0, base1.statusCode, base1.stderr)
        assertEquals(listOf(SnapshotCodec.FILE_NAME), migDir.listDirectoryEntries().map { it.name })
        assertTrue(
            migDir.resolve(SnapshotCodec.FILE_NAME).readText().startsWith("// revision: 0000\n")
        )
        assertEquals(0, MigrateCommand().test("--config $toml --check").statusCode)

        // Second baseline fails with SCH2704
        val dupBase = MigrateCommand().test("--config $toml --baseline")
        assertEquals(1, dupBase.statusCode)
        assertTrue(dupBase.stderr.contains("error[SCH2704]"), dupBase.stderr)

        // Next change writes 0001_add_customer_tier.sql
        writeSchema(
            "shop.schemata",
            v1.replace("#3 note string?", "#3 note string?\n  #4 tier int32?"),
        )
        val firstAfterBase = MigrateCommand().test("--config $toml")
        assertEquals(0, firstAfterBase.statusCode, firstAfterBase.stderr)
        assertTrue(migDir.resolve("0001_add_customer_tier.sql").toFile().isFile)

        // Brownfield directory with existing 0001..0002 -> baseline adopts revision 0002, next is
        // 0003
        val brownDir = tmp.resolve("brown").apply { createDirectories() }
        brownDir.resolve("0001_legacy.sql").writeText("BEGIN;\nCOMMIT;\n")
        brownDir.resolve("0002_more.sql").writeText("BEGIN;\nCOMMIT;\n")
        val adopt = MigrateCommand().test("--config $toml --dir $brownDir --baseline")
        assertEquals(0, adopt.statusCode, adopt.stderr)
        assertTrue(
            brownDir.resolve(SnapshotCodec.FILE_NAME).readText().startsWith("// revision: 0002\n")
        )

        writeSchema(
            "shop.schemata",
            v1.replace(
                "#3 note string?",
                "#3 note string?\n  #4 tier int32?\n  #5 active bool = true",
            ),
        )
        val next = MigrateCommand().test("--config $toml --dir $brownDir --name add_active")
        assertEquals(0, next.statusCode, next.stderr)
        assertTrue(brownDir.resolve("0003_add_active.sql").toFile().isFile)
    }

    @Test
    fun `check allows hand-edited backfills and catches drift, collisions, and json output`() {
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        writeSchema("shop.schemata", v1)
        val migDir = tmp.resolve("migrations")
        assertEquals(0, MigrateCommand().test("--config $toml").statusCode)

        // Hand-edit 0001_initial.sql to add a backfill / seed comment: --check still passes!
        val sql1 = migDir.resolve("0001_initial.sql")
        sql1.writeText(sql1.readText().replace("COMMIT;", "-- hand backfill\nCOMMIT;"))
        assertEquals(0, MigrateCommand().test("--config $toml --check").statusCode)

        // Drift caught with SCH2705 in both human and json
        writeSchema(
            "shop.schemata",
            v1.replace("#3 note string?", "#3 note string?\n  #4 tier int32?"),
        )
        val driftJson = MigrateCommand().test("--config $toml --check --format json")
        assertEquals(1, driftJson.statusCode)
        assertEquals("", driftJson.stderr)
        assertTrue(driftJson.stdout.contains("\"code\":\"SCH2705\""), driftJson.stdout)
        assertTrue(driftJson.stdout.contains("\"files\": []"), driftJson.stdout)

        // Duplicate sequence number from parallel branch caught with SCH2704
        migDir.resolve("0001_branch_b.sql").writeText("BEGIN;\nCOMMIT;\n")
        val collision = MigrateCommand().test("--config $toml --check")
        assertEquals(1, collision.statusCode)
        assertTrue(collision.stderr.contains("error[SCH2704]"), collision.stderr)
    }

    @Test
    fun `stateless OLD NEW still works when schemata toml configures migrate dir`() {
        tmp.resolve("schemas").createDirectories()
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        val oldDir = tmp.resolve("old").apply { createDirectories() }
        val newDir = tmp.resolve("new").apply { createDirectories() }
        oldDir.resolve("shop.schemata").writeText(v1)
        newDir
            .resolve("shop.schemata")
            .writeText(v1.replace("#3 note string?", "#3 note string?\n  #4 tier int32?"))
        val outDir = tmp.resolve("stateless_out")

        val run = MigrateCommand().test("--config $toml --out $outDir $oldDir $newDir")
        assertEquals(0, run.statusCode, run.stderr)
        assertTrue(outDir.resolve("migrate/shop.sql").toFile().isFile)
        assertFalse(tmp.resolve("migrations").toFile().exists())
    }

    @Test
    fun `rejects incompatible flag combinations and invalid --name`() {
        val toml = writeToml("[sources]\npaths = [\"schemas\"]\n")
        writeSchema("shop.schemata", v1)
        assertTrue(MigrateCommand().test("--config $toml --out out --dir mig").statusCode != 0)
        assertTrue(MigrateCommand().test("--config $toml --baseline --check").statusCode != 0)
        assertTrue(MigrateCommand().test("--config $toml --baseline --name foo").statusCode != 0)
        assertTrue(MigrateCommand().test("--config $toml --check --name foo").statusCode != 0)
        assertTrue(MigrateCommand().test("--config $toml --name BadName").statusCode != 0)
    }

    @Test
    fun `snapshot codec round-trips every sql-clean corpus case`() {
        val corpusRoot = File("src/test/resources/corpus")
        val cases = corpusRoot.listFiles { f -> f.isDirectory }!!.sortedBy { it.name }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val sources =
                case
                    .listFiles { f -> f.extension == "schemata" }!!
                    .sortedBy { it.name }
                    .map { SourceInput("${case.name}/${it.name}", it.readText()) }
            val analyzed = Pipeline.analyze(sources, strict = false)
            val schema = analyzed.schema ?: continue
            val lowered = SqlTarget.lower(schema)
            if (lowered.diagnostics.any { it.severity == io.schemata.lang.Severity.ERROR }) continue

            val rendered = SnapshotCodec.render(1, schema)
            val parsed =
                SnapshotCodec.parse(
                    rendered.toByteArray(),
                    "schemata.snapshot",
                    Pipeline.annotations,
                )
            assertTrue(
                parsed is io.schemata.migrate.SnapshotResult.Valid,
                "${case.name}: snapshot failed to parse back: $parsed",
            )
            val valid = parsed as io.schemata.migrate.SnapshotResult.Valid
            val diff =
                io.schemata.migrate.Planner.plan(
                    io.schemata.migrate.Side(valid.schema, valid.model),
                    io.schemata.migrate.Side(
                        io.schemata.migrate.SnapshotProjection.project(schema),
                        lowered.model,
                    ),
                )
            assertEquals(
                emptyList(),
                diff.steps,
                "${case.name}: snapshot round-trip produced non-empty diff: ${diff.steps}",
            )
        }
    }

    @Test
    fun `multi-step stateful migrations execute cleanly on Postgres and match fresh DDL`() {
        assumeTrue(Postgres.available, "Docker is not available")
        val toml =
            writeToml("[sources]\npaths = [\"schemas\"]\n\n[migrate]\ndir = \"migrations\"\n")
        val migDir = tmp.resolve("migrations")

        val catalogV1 =
            """
            schema shop.catalog
            model Product {
              #1 id   uuid   { id }
              #2 name string { max 100 }
            }
            """
                .trimIndent() + "\n"
        val ordersV1 =
            """
            schema shop.orders
            import shop.catalog
            model Order {
              #1 id      uuid    { id }
              #2 product Product
            }
            """
                .trimIndent() + "\n"

        writeSchema("catalog.schemata", catalogV1)
        writeSchema("orders.schemata", ordersV1)
        assertEquals(0, MigrateCommand().test("--config $toml").statusCode)

        // Step 2: rename column + add nullable column across both schemas
        val catalogV2 =
            catalogV1.replace("#2 name string { max 100 }", "#2 title string { max 200 }")
        val ordersV2 =
            ordersV1.replace("#2 product Product", "#2 product Product\n  #3 note string?")
        writeSchema("catalog.schemata", catalogV2)
        writeSchema("orders.schemata", ordersV2)
        assertEquals(0, MigrateCommand().test("--config $toml --name expand_shop").statusCode)

        // Step 3: add default + NOT NULL on note
        val ordersV3 = ordersV2.replace("#3 note string?", "#3 note string = \"none\"")
        writeSchema("orders.schemata", ordersV3)
        assertEquals(0, MigrateCommand().test("--config $toml --name backfill_note").statusCode)

        val sqlFiles =
            migDir
                .listDirectoryEntries("*.sql")
                .sortedBy { it.name }
                .associate { it.name to it.readText() }
        assertEquals(
            listOf("0001_initial.sql", "0002_expand_shop.sql", "0003_backfill_note.sql"),
            sqlFiles.keys.toList(),
        )

        val migratedCatalog =
            Postgres.withDatabase(sqlFiles) { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        "INSERT INTO \"shop_catalog\".\"product\" (\"id\", \"title\") VALUES " +
                            "('00000000-0000-0000-0000-000000000001', 'Widget')"
                    )
                    st.execute(
                        "INSERT INTO \"shop_orders\".\"order\" (\"id\", \"product_id\") VALUES " +
                            "('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001')"
                    )
                }
                Postgres.catalog(conn)
            }

        val freshResult =
            Pipeline.compile(
                listOf(
                    SourceInput("catalog.schemata", catalogV2),
                    SourceInput("orders.schemata", ordersV3),
                ),
                listOf(SqlTarget),
            )
        val freshCatalog =
            Postgres.withDatabase(freshResult.files.associate { it.file.path to it.file.content }) {
                Postgres.catalog(it)
            }
        assertEquals(freshCatalog, migratedCatalog)
    }
}
