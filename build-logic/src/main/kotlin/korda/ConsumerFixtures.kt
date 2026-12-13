package korda

import groovy.json.JsonSlurper
import java.io.File

private val consumerImports = listOf(
    "io.github.izuloom.korda.mxc.*", "io.github.izuloom.korda.mxc.config.*",
    "io.github.izuloom.korda.mxc.dev.*", "java.time.Duration", "java.util.List", "java.util.Map",
    "java.util.Optional", "java.util.concurrent.CompletionStage", "java.nio.file.Path",
    "java.nio.charset.Charset", "java.net.URI", "java.io.InputStream", "java.io.OutputStream",
    "java.math.BigDecimal", "java.math.BigInteger"
)

/** Splits fixture types on top-level commas without separating nested type arguments. */
private fun typeList(value: String): List<String> = buildList {
    var depth = 0
    var begin = 0
    value.forEachIndexed { index, character ->
        if (character in "<([") depth++
        if (character in ">)]") depth--
        if (character == ',' && depth == 0) {
            add(value.substring(begin, index).trim())
            begin = index + 1
        }
    }
    value.substring(begin).trim().takeIf(String::isNotEmpty)?.let(::add)
}

/** Adapts a catalog type for direct use in the generated Java consumer. */
private fun javaType(value: String): String = value.replace("@Nullable ", "").replace(Regex("\\bT\\b"), "Object")

/** Maps a Java catalog type to its Kotlin spelling, preserving nullability and array shape. */
private fun kotlinType(value: String): String {
    val type = value.removePrefix("@Nullable ")
    val primitives = mapOf("byte" to "Byte", "boolean" to "Boolean", "int" to "Int", "long" to "Long")
    val result = when {
        type.endsWith("[]") -> {
            val element = type.dropLast(2)
            primitives[element]?.plus("Array") ?: "Array<" + kotlinType(element) + ">"
        }
        '<' in type -> kotlinType(type.substringBefore('<')) + typeList(type.substringAfter('<').dropLast(1))
            .joinToString(prefix = "<", postfix = ">") { kotlinType(it) }
        else -> primitives[type] ?: when (type) {
            "void" -> "Unit"
            "Integer" -> "Int"
            "Object", "T" -> "Any"
            else -> type
        }
    }
    return if (type != value) "$result?" else result
}

/** Generate independent Java and Kotlin references for every reviewed public declaration. */
internal fun writeConsumerDeclarations(catalog: File, java: File, kotlin: File): Int {
    val symbols = (JsonSlurper().parse(catalog) as Map<*, *>)["symbols"] as List<*>
    val javaSource = mutableListOf("package consumer;")
    javaSource += consumerImports.map { "import $it;" }
    javaSource += listOf("/** Compile-only references to the reviewed SDK API. */", "final class AllPublicJava {")
    val kotlinSource = mutableListOf("package consumer")
    kotlinSource += consumerImports.filterNot { it in setOf("java.util.List", "java.util.Map") }.map { "import $it" }
    kotlinSource += "internal object AllPublicKotlin {"
    symbols.forEachIndexed { index, row ->
        val symbol = row as Map<*, *>
        val owner = symbol["owner"] as String
        val signature = symbol["signature"] as String
        val kind = symbol["kind"] as String
        val javaReceiver = owner + if (owner.endsWith(".MxcOperation")) "<Object>" else ""
        val kotlinReceiver = owner + if (owner.endsWith(".MxcOperation")) "<Any>" else ""
        val name = "symbol" + index.toString().padStart(4, '0')
        when (kind) {
            "type" -> {
                javaSource += "static Class<?> $name() { return $owner.class; }"
                kotlinSource += "fun $name(): Class<*> = $owner::class.java"
            }
            "constant", "enum_constant" -> {
                val type = signature.removePrefix("public static final ").substringBeforeLast(' ')
                val field = signature.substringAfterLast(' ')
                javaSource += "static ${javaType(type)} $name() { return $owner.$field; }"
                kotlinSource += "fun $name(): ${kotlinType(type)} = $owner." + escapedIdentifier(field)
            }
            else -> {
                val types = typeList(signature.substringAfter('(').substringBefore(')')).map { it.substringBeforeLast(' ') }
                val javaArguments = types.mapIndexed { i, type -> "${javaType(type)} a$i" }.toMutableList()
                val kotlinArguments = types.mapIndexed { i, type -> "a$i: ${kotlinType(type)}" }.toMutableList()
                val arguments = types.indices.joinToString { "a$it" }
                val javaReturn: String
                val kotlinReturn: String
                val javaCall: String
                val kotlinCall: String
                if (kind == "constructor") {
                    javaReturn = javaReceiver
                    kotlinReturn = kotlinReceiver
                    javaCall = "new $owner($arguments)"
                    kotlinCall = "$owner($arguments)"
                } else {
                    val header = signature.substringBefore('(').removePrefix("public ").removePrefix("static ")
                    val type = header.substringBeforeLast(' ')
                    val method = header.substringAfterLast(' ')
                    val receiver = if (" static " in signature) owner else "receiver"
                    if (receiver == "receiver") {
                        javaArguments.add(0, "$javaReceiver receiver")
                        kotlinArguments.add(0, "receiver: $kotlinReceiver")
                    }
                    javaReturn = javaType(type)
                    kotlinReturn = kotlinType(type)
                    javaCall = "$receiver.$method($arguments)"
                    kotlinCall = "$receiver.${escapedIdentifier(method)}($arguments)"
                }
                val statement = if (javaReturn == "void") javaCall else "return $javaCall"
                javaSource += "static $javaReturn $name(${javaArguments.joinToString()}) throws Exception { $statement; }"
                kotlinSource += "fun $name(${kotlinArguments.joinToString()}): $kotlinReturn = $kotlinCall"
            }
        }
    }
    java.parentFile.mkdirs()
    kotlin.parentFile.mkdirs()
    java.writeText((javaSource + "}").joinToString("\n", postfix = "\n"))
    kotlin.writeText((kotlinSource + "}").joinToString("\n", postfix = "\n"))
    return symbols.size
}

/** Quotes a Java identifier for use at a Kotlin call site. */
private fun escapedIdentifier(name: String) = Char(96) + name + Char(96)

/** Compile fixture sources with javac using the external candidate dependency path. */
internal fun compileConsumerJava(
    candidate: ConsumerCandidate,
    output: File,
    sources: List<File>,
    modular: Boolean = false
) {
    output.mkdirs()
    consumerProcess(candidate.work, listOf(consumerTool(candidate.javaHome, "javac"),
        "--release", candidate.jvmRelease, "-Xlint:all", "-Werror", if (modular) "--module-path" else "-cp",
        candidate.classpath, "-d", output.path) + sources.map { it.path })
}

/** Confirm callers cannot bypass type, nullness or module boundaries. */
internal fun checkConsumerNegatives(candidate: ConsumerCandidate, compiler: ConsumerKotlin) {
    val fixtures = candidate.fixtures.resolve("negative")
    val cases = mapOf(
        "WrongType.java" to "compiler\\.err\\.(?:cant\\.apply\\.symbol|prob\\.found\\.req).*Containment",
        "SealedViolation.java" to "compiler\\.err\\.[a-z.]*sealed",
        "UnsupportedOverload.java" to "compiler\\.err\\.(?:cant\\.apply\\.symbols?|prob\\.found\\.req).*ContainerRequest",
        "Classifier.java" to "compiler\\.err\\.cant\\.resolve[.a-z]*.*classifier",
        "InternalSpi.java" to "compiler\\.misc\\.not\\.def\\.access\\.not\\.exported",
        "InternalFfm.java" to "compiler\\.misc\\.not\\.def\\.access\\.not\\.exported"
    )
    cases.forEach { (name, pattern) ->
        val module = name.startsWith("Internal")
        val directory = candidate.work.resolve("negative/" + name.substringBefore('.')).apply { mkdirs() }
        val sources = if (module) listOf("module-info.java", name) else listOf(name)
        val result = consumerProcess(candidate.work, listOf(consumerTool(candidate.javaHome, "javac"),
            "-XDrawDiagnostics", "--release", candidate.jvmRelease, if (module) "--module-path" else "-cp", candidate.classpath,
            "-d", directory.path) + sources.map { fixtures.resolve(it).path }, expected = null)
        check(result.exit != 0 && Regex(pattern).containsMatchIn(result.output)) {
            "$name did not fail for the expected Java diagnostic\n${result.output}"
        }
    }
    mapOf(
        "NullOptions.kt" to ("NULL_FOR_NONNULL_TYPE" to "ClientOptions"),
        "NullElement.kt" to ("ARGUMENT_TYPE_MISMATCH" to "EnvironmentEntry"),
        "WrongType.kt" to ("ARGUMENT_TYPE_MISMATCH" to "Containment")
    ).forEach { (name, expected) ->
        val result = compiler.compile(candidate.work, candidate.classpath,
            candidate.work.resolve("negative/kotlin-" + name.substringBefore('.')),
            listOf(fixtures.resolve(name)), expectSuccess = false)
        check(result.exit != 0 && result.output.lineSequence().any {
            "error: [${expected.first}]" in it && expected.second in it
        }) {
            "$name did not fail for the expected Kotlin diagnostic\n${result.output}"
        }
    }
}
