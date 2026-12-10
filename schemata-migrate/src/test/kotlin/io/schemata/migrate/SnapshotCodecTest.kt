package io.schemata.migrate

import io.schemata.core.annotations.AnnotationRegistry
import io.schemata.core.annotations.CoreAnnotations
import io.schemata.target.sql.RelationalModel
import io.schemata.target.sql.SqlAnnotations
import io.schemata.target.sql.SqlTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SnapshotCodecTest {
    private val annotations = AnnotationRegistry(CoreAnnotations.specs + SqlAnnotations.specs)

    @Test
    fun `round-trips complex multi-schema features losslessly for SQL lowering`() {
        val original =
            side(
                mapOf(
                    "catalog.schemata" to
                        """
                        /// Catalog schema.
                        schema shop.catalog @sql(schema: "cat")

                        /// Money amount.
                        model Money {
                          #1 amount   decimal(19, 4) { min 0, max 100000 } = 0.0000
                          #2 currency string         { min 3, max 3, match "^[A-Z]{3}$" } = "USD"
                        }

                        enum Kind {
                          #1 standard
                          #2 premium
                          reserved #9, "legacy"
                        }

                        model Item {
                          #1 id    uuid   { id }
                          #2 sku   string { unique, max 64, match "^[A-Z0-9\"\\-]+$" }
                          #3 kind  Kind   = standard
                          #4 price Money
                          #5 tags  string[] { minItems 1, maxItems 10, max 32 }
                          #6 meta  map<string { max 32 }, string?> { maxItems 20 }
                          #7 prices map<string, Money> @sql(strategy: table)
                          @@index(kind, sku)
                          @@timestamps(#10, #11)
                        }
                        """,
                    "orders.schemata" to
                        """
                        schema shop.orders

                        import shop.catalog

                        union Payment = #1 string { max 34 } | #2 Money

                        model Order {
                          #1 id      uuid       { id }
                          #2 item    Item       @relation(onDelete: cascade)
                          #3 backup  Item?      @relation(onDelete: set_null)
                          #4 embed   Item       { embed }
                          #5 payment Payment
                          #6 shape   { #1 code string { max 16 } }
                          #7 lines   Line[]
                          #8 notes   Note[]     @relation(order)
                          model Line {
                            #1 qty int32 { min 1 }
                          }
                          reserved #99, "retired"
                          @@sql(table: "customer_orders")
                        }

                        model Note {
                          #1 tenant uuid
                          #2 seq    int64
                          #3 order  Order @relation(onDelete: cascade)
                          #4 body   string @sql(column: "note_text", type: "text")
                          @@id(tenant, seq)
                          @@unique(order, seq)
                        }
                        """,
                )
            )

        val rendered = SnapshotCodec.render(3, original.schema)
        assertTrue(rendered.startsWith("// revision: 0003\n"), rendered)
        assertTrue("// --- schema: shop.catalog ---\n" in rendered, rendered)
        assertTrue("// --- schema: shop.orders ---\n" in rendered, rendered)

        val parsed =
            assertIs<SnapshotResult.Valid>(
                SnapshotCodec.parse(
                    rendered.toByteArray(Charsets.UTF_8),
                    "migrations/schemata.snapshot",
                    annotations,
                )
            )
        assertEquals(3, parsed.revision)
        assertEquals(0, Planner.plan(Side(parsed.schema, parsed.model), original).steps.size)
        assertEquals(0, Planner.plan(original, Side(parsed.schema, parsed.model)).steps.size)
        assertEquals(stripSpans(original.model), stripSpans(parsed.model))
        // Canonical formatting is idempotent.
        assertEquals(rendered, SnapshotCodec.render(3, parsed.schema))
    }

    @Test
    fun `strips services and non-sql annotations from snapshot`() {
        val original =
            side(
                """
                schema s

                model Contact {
                  #1 id uuid { id }
                  #2 name string { max 100 }
                }

                service Contacts {
                  #1 get(Contact): Contact
                }
                """
            )
        val rendered = SnapshotCodec.render(1, original.schema)
        assertFalse("service Contacts" in rendered, rendered)
        val parsed =
            assertIs<SnapshotResult.Valid>(
                SnapshotCodec.parse(
                    rendered.toByteArray(),
                    "migrations/schemata.snapshot",
                    annotations,
                )
            )
        assertEquals(emptyList(), parsed.schema.namespaces.single().services)
    }

    @Test
    fun `parse error in second section reports exact line number in snapshot`() {
        val bad =
            """
            // revision: 0001

            // --- schema: a ---
            schema a

            model A { #1 id uuid { id } }

            // --- schema: b ---
            schema b

            model B { #1 broken }
            """
                .trimIndent() + "\n"
        val invalid =
            assertIs<SnapshotResult.Invalid>(
                SnapshotCodec.parse(bad.toByteArray(), "migrations/schemata.snapshot", annotations)
            )
        val d = invalid.diagnostics.single()
        assertEquals(MigrateCodes.INVALID_SNAPSHOT, d.code)
        assertEquals("migrations/schemata.snapshot", d.span.file)
        assertEquals(11, d.span.startLine)
    }

    @Test
    fun `rejects invalid UTF-8 and missing revision header`() {
        val badUtf8 =
            assertIs<SnapshotResult.Invalid>(
                SnapshotCodec.parse(
                    byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
                    "m/schemata.snapshot",
                    annotations,
                )
            )
        assertEquals(MigrateCodes.INVALID_SNAPSHOT, badUtf8.diagnostics.single().code)

        val badHeader =
            assertIs<SnapshotResult.Invalid>(
                SnapshotCodec.parse("schema s\n".toByteArray(), "m/schemata.snapshot", annotations)
            )
        assertEquals(MigrateCodes.INVALID_SNAPSHOT, badHeader.diagnostics.single().code)
        assertEquals(1, badHeader.diagnostics.single().span.startLine)
    }

    @Test
    fun `derives deterministic slugs from steps`() {
        val initial =
            Planner.plan(
                Side(io.schemata.core.ir.Schema(emptyList()), RelationalModel(emptyList())),
                side("schema s\nmodel Customer { #1 id uuid { id } }"),
            )
        assertEquals("initial", Slugs.derive(initial, initial = true))

        val added =
            Planner.plan(
                side("schema s\nmodel Customer { #1 id uuid { id } }"),
                side("schema s\nmodel Customer { #1 id uuid { id } #2 tier int32? }"),
            )
        assertEquals("add_customer_tier", Slugs.derive(added, initial = false))
    }

    private fun stripSpans(model: RelationalModel): String =
        SqlTarget.render(model).joinToString("\n") { "${it.path}:\n${it.content}" }
}
