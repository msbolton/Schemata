package io.schemata.cli

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The native binary behaves exactly like the fat jar: same exit code, same stdout and stderr, same
 * files written, for every command the guide shows. Skipped unless the build was given
 * `-Pschemata.nativeBinary=<path>`.
 */
class NativeImageTest {
    private val jar = System.getProperty("schemata.fatJar")?.let(::File)
    private val binary = System.getProperty("schemata.nativeBinary")?.let(::File)
    private val version = System.getProperty("schemata.version")
    private val examples = File("../examples").canonicalFile

    private data class Run(
        val code: Int,
        val out: String,
        val err: String,
        val files: Map<String, String>,
    )

    private fun run(command: List<String>, args: List<String>): Run {
        val dir = Files.createTempDirectory("schemata-parity").toFile()
        try {
            val process =
                ProcessBuilder(command + args).directory(dir).redirectErrorStream(false).start()
            var err = ""
            var out = ""
            val drainErr = Thread { err = process.errorStream.bufferedReader().readText() }
            val drainOut = Thread { out = process.inputStream.bufferedReader().readText() }
            drainErr.start()
            drainOut.start()
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                drainErr.join(5000)
                drainOut.join(5000)
                fail("timed out after 120 s: ${args.joinToString(" ")}")
            }
            drainErr.join()
            drainOut.join()
            val files =
                dir.walkTopDown()
                    .filter { it.isFile }
                    .associate { it.relativeTo(dir).invariantSeparatorsPath to it.readText() }
            return Run(process.exitValue(), out, err, files)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun assertSame(vararg args: String) {
        val javaCmd =
            listOf(File(System.getProperty("java.home"), "bin/java").path, "-jar", jar!!.path)
        val fromJar = run(javaCmd, args.toList())
        val fromBinary = run(listOf(binary!!.path), args.toList())
        val what = args.joinToString(" ")
        assertEquals(fromJar.code, fromBinary.code, "exit code for: $what")
        assertEquals(fromJar.out, fromBinary.out, "stdout for: $what")
        assertEquals(fromJar.err, fromBinary.err, "stderr for: $what")
        assertEquals(fromJar.files.keys, fromBinary.files.keys, "files written for: $what")
        fromJar.files.forEach { (path, text) ->
            assertEquals(text, fromBinary.files.getValue(path), "content of $path for: $what")
        }
    }

    private fun ready() {
        assumeTrue(
            binary != null && binary.isFile,
            "no native binary given; pass -Pschemata.nativeBinary=<path>",
        )
        assumeTrue(jar != null && jar.isFile, "shadow jar not built")
    }

    @Test
    fun `--version matches the jar and the build version`() {
        ready()
        assertSame("--version")
        assertEquals(
            "schemata $version" + System.lineSeparator(),
            run(listOf(binary!!.path), listOf("--version")).out,
        )
    }

    @Test
    fun `targets --format json matches the jar`() {
        ready()
        assertSame("targets", "--format", "json")
    }

    @Test
    fun `check with the human renderer matches the jar`() {
        ready()
        assertSame(
            "check",
            "--no-config",
            "--format",
            "human",
            "--color",
            "never",
            File(examples, "shop").path,
        )
    }

    @Test
    fun `compile to every target matches the jar on each example`() {
        ready()
        listOf("contacts", "shop", "ledger").forEach { name ->
            assertSame(
                "compile",
                "--no-config",
                "--format",
                "json",
                "--out",
                "out",
                "--target",
                "proto,sql,xsd",
                File(examples, name).path,
            )
        }
    }

    @Test
    fun `compile with a configuration file matches the jar`() {
        ready()
        val dir = Files.createTempDirectory("schemata-config").toFile()
        try {
            val toml = File(dir, "schemata.toml")
            toml.writeText("[proto]\njava_package = \"com.example.{schema}\"\n")
            val args =
                listOf(
                    "compile",
                    "--config",
                    toml.path,
                    "--format",
                    "json",
                    "--out",
                    "out",
                    "--target",
                    "proto",
                    File(examples, "shop").path,
                )
            assertSame(*args.toTypedArray())
            // The parity holds only if the binary read the file: its default reaches the output.
            val written = run(listOf(binary!!.path), args).files
            assertTrue(
                written.values.any { "option java_package = \"com.example.shop." in it },
                written.keys.toString(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `import from openapi matches the jar on the ecommerce and storefront documents`() {
        ready()
        val ecommerce = File("src/test/resources/import/openapi-ecommerce").canonicalFile
        val storefront = File(examples, "storefront/expected/openapi")
        listOf(
                ecommerce to "out/import/ecommerce.schemata",
                storefront to "out/import/storefront/orders.schemata",
            )
            .forEach { (dir, expected) ->
                val args =
                    listOf(
                        "import",
                        "--no-config",
                        "--from",
                        "openapi",
                        "--format",
                        "json",
                        "--out",
                        "out",
                        dir.path,
                    )
                assertSame(*args.toTypedArray())
                // The parity holds only if the binary read the documents: its import is written.
                val written = run(listOf(binary!!.path), args).files
                assertTrue(expected in written.keys, written.keys.toString())
            }
    }

    @Test
    fun `stateful migrate matches the jar`() {
        ready()
        val args =
            listOf(
                "migrate",
                "--no-config",
                "--format",
                "json",
                "--dir",
                "migrations",
                File(examples, "contacts").path,
            )
        assertSame(*args.toTypedArray())
        val written = run(listOf(binary!!.path), args).files
        assertTrue("migrations/0001_initial.sql" in written.keys, written.keys.toString())
        assertTrue("migrations/schemata.snapshot" in written.keys, written.keys.toString())
    }

    @Test
    fun `the language server serves a session from the native binary`() {
        ready()
        runLspSession(listOf(binary!!.path), examples)
    }
}
