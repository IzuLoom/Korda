package korda

import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/** Asserts closed JPMS exports, exact API declarations and a clean public class inventory. */
internal class JvmApi(private val harness: JvmHarness) {
    /** Compares the reflected, annotated signatures with the reviewed declaration catalog. */
    fun check(catalog: Path) {
        val expected = parseCatalog(catalog)
        val owners = expected.filter { it.kind == "type" }.map { it.owner }.toSet()
        val work = harness.output
        Files.createDirectories(work)
        val inventory = work.resolve("api-class-inventory.txt")
        Files.write(inventory, owners.sorted().map { name ->
            val packageName = packageName(name)
            packageName + "." + name.substring(packageName.length + 1).replace('.', '$')
        })
        val result = harness.run(listOf(harness.tool("java"), "-cp", harness.classpath, "ApiProbe", inventory.toString()))
        val aliases = usualTypes + owners.associateWith { it.substring(packageName(it).length + 1) }
        val pattern = Regex("(?<![\\w.])(?:" + aliases.keys.sortedByDescending { it.length }.joinToString("|") {
            Regex.escape(it)
        } + ")(?![\\w.])")
        val rows = result.stdout.lineSequence().filter { '|' in it }.map { line ->
            val parts = line.split('|', limit = 3)
            require(parts.size == 3) { "Malformed compiled API row: $line" }
            val signature = pattern.replace(parts[2].replace("@org.jspecify.annotations.Nullable()", "@Nullable")) {
                aliases.getValue(it.value)
            }
            "${parts[0]}|${parts[1]}|$signature"
        }.toList()
        require(rows.size == rows.toSet().size) { "Compiled API contains duplicate rows" }
        val baseline = expected.mapTo(mutableSetOf()) { symbol ->
            val signature = when (symbol.kind) {
                "constructor", "method" -> replaceParameterNames(symbol.signature)
                else -> symbol.signature
            }
            "${symbol.kind}|${symbol.owner}|$signature"
        }
        val actual = rows.toSet()
        require(actual == baseline) {
            "Compiled API mismatch\nMissing: ${(baseline - actual).sorted().joinToString("\n")}" +
                "\nUnexpected: ${(actual - baseline).sorted().joinToString("\n")}"
        }
        require(actual.none { "internal." in it || "java.lang.foreign" in it }) {
            "An internal or FFM type escaped the public API"
        }
        JarFile(harness.candidate.toFile()).use { jar ->
            val publicFiles = jar.entries().asSequence().map { it.name }
                .filter { it.endsWith(".class") && !it.endsWith("package-info.class") }
                .filter { it.substringBeforeLast('/').replace('/', '.') in JvmHarness.packages }
                .map { it.removeSuffix(".class").replace('/', '.').replace('$', '.') }
                .toSet()
            require(publicFiles == owners) { "Unexpected public-package class inventory: ${(publicFiles - owners) + (owners - publicFiles)}" }
        }
        val description = harness.run(listOf(harness.tool("jar"), "--describe-module", "--file", harness.candidate.toString()))
        val exports = description.stdout.lineSequence().filter { it.startsWith("exports ") }
            .map { it.removePrefix("exports ").trim() }.toSet()
        require("qualified exports" !in description.stdout && exports == JvmHarness.packages) {
            "The product must export exactly its stable, configuration and Dev packages"
        }
        print(harness.run(listOf(harness.tool("java"), "-ea", "-cp", harness.classpath, "ApiBehavior")).stdout)
        Files.write(work.resolve("api-rows.txt"), actual.sorted())
        println("Verified ${actual.size} declarations across ${owners.size} public types.")
    }

    /** Parses the versioned declaration inventory used by the external consumer tests. */
    private fun parseCatalog(path: Path): List<ApiSymbol> {
        val document = JsonSlurper().parse(path.toFile()) as? Map<*, *> ?: error("Expected API catalog object")
        return (document["symbols"] as? List<*> ?: error("Expected API symbols")).map { entry ->
            val record = entry as? Map<*, *> ?: error("Expected API symbol object")
            ApiSymbol(record["kind"] as String, record["owner"] as String, record["signature"] as String)
        }
    }

    /** Finds the deepest exported package for a potentially nested declaration. */
    private fun packageName(name: String) = JvmHarness.packages.filter { name.startsWith("$it.") }.maxBy { it.length }

    /** Removes declaration-only names from parameters while preserving annotated generic types. */
    private fun replaceParameterNames(signature: String): String {
        val open = signature.indexOf('(')
        val close = signature.indexOf(')', open + 1)
        val arguments = signature.substring(open + 1, close)
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        for ((index, char) in arguments.withIndex()) {
            when (char) {
                '<', '(', '[' -> depth++
                '>', ')', ']' -> depth--
                ',' -> if (depth == 0) {
                    result += arguments.substring(start, index).trim().substringBeforeLast(' ')
                    start = index + 1
                }
            }
        }
        if (arguments.substring(start).isNotBlank()) result += arguments.substring(start).trim().substringBeforeLast(' ')
        return signature.substring(0, open + 1) + result.joinToString(", ") + signature.substring(close)
    }

    /** Records an expected public declaration from the compatibility catalog. */
    private data class ApiSymbol(val kind: String, val owner: String, val signature: String)

    private val usualTypes = mapOf(
        "java.io" to listOf("InputStream", "OutputStream"),
        "java.lang" to listOf("AutoCloseable", "Boolean", "Exception", "Integer", "InterruptedException",
            "Long", "Object", "RuntimeException", "String", "Throwable"),
        "java.math" to listOf("BigDecimal", "BigInteger"),
        "java.net" to listOf("URI"),
        "java.nio.charset" to listOf("CharacterCodingException", "Charset"),
        "java.nio.file" to listOf("Path"),
        "java.time" to listOf("Duration"),
        "java.util" to listOf("List", "Map", "Optional"),
        "java.util.concurrent" to listOf("CompletionStage", "TimeoutException")
    ).flatMap { (packageName, types) -> types.map { "$packageName.$it" to it } }.toMap()
}
