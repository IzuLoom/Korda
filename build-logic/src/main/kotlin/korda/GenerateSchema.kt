package korda

import java.nio.file.Files
import java.nio.file.Path

/** Binds a schema track to the SHA-256 digest of the reviewed upstream file. */
private data class LockedSchema(val track: String, val sha256: String)
private val lockedSchemas = linkedMapOf(
    "0.9.0-alpha" to LockedSchema("stable", "b5839fea7c6fa50aa829c2ebcfb4d8097f4da3693652129a218ccd41d582a7ea"),
    "1.0.0" to LockedSchema("stable", "207254fa94966a800fa70f01a2da73ae813d27fe8847200c92f4dd0e219649c2"),
    "1.1.0-alpha" to LockedSchema("dev", "f897524e847d9798d5d95e1005f8871d3c8460872232da5ee916cfba2a49cffd"),
)
private const val SCHEMA_COHORT = "34ec6be35a4ceec032e8ed28f214cc415e760488b3af01e122a938152fd02809"
private val annotations = setOf("\$schema", "\$id", "title", "description", "\$comment", "definitions")
private val assertions = setOf(
    "\$ref", "type", "properties", "additionalProperties", "required", "items", "minItems",
    "minLength", "maxLength", "minimum", "maximum", "pattern", "enum", "const", "allOf",
    "oneOf", "not", "if", "then", "else",
)
private val patternHashes = mapOf(
    "#/definitions/ProcessContainerCapability" to "325a4c52c5c271669353a73ef8acb55bb5160bbb49f7e6d983f1781724314a54",
    "#/definitions/ImageReference" to "fde94b69898cbbd744ea936610a992f31cdcad8dc52fa76e4d42e2ffcfb6c420",
    "#/definitions/W365AgentsGuid" to "f24a5bf995f39252116f6d7c6d019f8587657fe3076ecf8816dc0fcc4c1f8736",
)
private val structuralTypes = mapOf(
    "object" to "ObjectValue", "array" to "ArrayValue", "string" to "StringValue",
    "number" to "NumberValue", "boolean" to "BooleanValue", "null" to "NullValue",
)

/** Finds the locked original upstream schemas in their source tree. */
internal fun schemaPaths(upstream: Path): Map<String, Path> = lockedSchemas.mapValues { (version, pin) ->
    upstream.resolve("schemas/${pin.track}/mxc-config.schema.$version.json")
}

/** Verifies each original schema and returns the Java-visible cohort identity. */
internal fun schemaIdentity(upstream: Path): String {
    val hashes = schemaPaths(upstream).toSortedMap().map { (version, path) ->
        val hash = generatorHash(path)
        require(hash == lockedSchemas.getValue(version).sha256) { "Schema source hash mismatch: $path" }
        mapOf("version" to version, "sha256" to hash)
    }
    val digest = generatorHash(generatorCanonical(hashes).toByteArray(Charsets.UTF_8))
    require(digest == SCHEMA_COHORT) { "Schema cohort differs from the reviewed identity" }
    return digest
}

/** Appends an escaped JSON Pointer token. */
private fun pointerChild(parent: String, key: Any): String =
    parent + "/" + key.toString().replace("~", "~0").replace("/", "~1")

/** Reads an object-valued schema member, defaulting to an empty object when absent. */
private fun Map<String, Any?>.schemaObject(key: String): Map<String, Any?> =
    if (containsKey(key)) generatorObject(get(key)) else emptyMap()

/** Reads an array-valued schema member, defaulting to an empty array when absent. */
private fun Map<String, Any?>.schemaArray(key: String): List<Any?> =
    if (containsKey(key)) generatorArray(get(key)) else emptyList()

/** Compiles the reviewed Draft 7 subset into static Java predicates. */
internal class SchemaCompiler(schema: Map<String, Any?>) {
    val nodes = linkedMapOf<String, Any?>()
    val ids: Map<String, String>

    init {
        collect(schema, "#")
        ids = nodes.keys.sorted().mapIndexed { index, pointer -> pointer to "n$index" }.toMap()
    }

    /** Collects subschemas and checks every assertion and regular expression. */
    private fun collect(value: Any?, pointer: String) {
        require(value is Map<*, *> || value is Boolean) { "Expected a schema at $pointer" }
        nodes[pointer] = value
        if (value is Boolean) return
        val node = generatorObject(value)
        val unknown = node.keys - annotations - assertions
        require(unknown.isEmpty()) { "Unknown assertion at $pointer: $unknown" }
        if ("pattern" in node) {
            val digest = generatorHash(generatorText(node["pattern"]).toByteArray(Charsets.UTF_8))
            require(digest == patternHashes[pointer]) { "Unreviewed regular expression at $pointer" }
        }
        for (name in listOf("definitions", "properties")) {
            node.schemaObject(name).forEach { (key, child) -> collect(child, pointerChild(pointerChild(pointer, name), key)) }
        }
        for (name in listOf("allOf", "oneOf")) {
            node.schemaArray(name).forEachIndexed { index, child -> collect(child, pointerChild(pointerChild(pointer, name), index)) }
        }
        for (name in listOf("additionalProperties", "items", "not", "if", "then", "else")) {
            if (name in node) collect(node[name], pointerChild(pointer, name))
        }
    }

    /** Generates a call to a known subschema predicate. */
    private fun call(pointer: String, argument: String = "value"): String =
        (ids[pointer] ?: error("Unresolved local reference $pointer")) + "($argument)"

    /** Produces Java constructor code for a scalar enum or const value. */
    private fun literal(value: Any?): String = when (value) {
        null -> "JsonValue.NullValue.INSTANCE"
        is Boolean -> "new JsonValue.BooleanValue($value)"
        is String -> "new JsonValue.StringValue(${generatorCanonical(value)})"
        is Number -> "new JsonValue.NumberValue(new BigDecimal(${generatorCanonical(value.toString())}))"
        else -> error("The pinned enum/const subset only uses scalar values")
    }

    /** Generates one method at a time in ascending JSON Pointer order. */
    private fun method(pointer: String): String = buildString {
        appendLine("    static boolean ${ids.getValue(pointer)}(JsonValue value) {")
        val raw = nodes.getValue(pointer)
        if (raw is Boolean) {
            appendLine("        return $raw;")
        } else {
            val node = generatorObject(raw)
            if ("\$ref" in node) {
                val reference = generatorText(node["\$ref"])
                require(reference.startsWith("#/definitions/")) { "Unsupported reference $reference" }
                appendLine("        return ${call(reference)};")
            } else {
                addAssertions(this, pointer, node)
                appendLine("        return true;")
            }
        }
        appendLine("    }")
    }

    /** Emits the Java predicate sequence for a concrete schema object. */
    private fun addAssertions(target: StringBuilder, pointer: String, node: Map<String, Any?>) {
        /** Appends an indented line to the generated Java method. */
        fun add(line: String) { target.appendLine("        $line") }
        if ("type" in node) {
            val types = (node["type"] as? List<*>) ?: listOf(node["type"])
            val conditions = types.map { raw ->
                val type = generatorText(raw)
                if (type == "integer") "value instanceof JsonValue.NumberValue n && integral(n.value())"
                else "value instanceof JsonValue." + (structuralTypes[type] ?: error("Unknown type $type"))
            }
            add("if (!(" + conditions.joinToString(" || ") { "($it)" } + ")) return false;")
        }
        for (keyword in listOf("const", "enum")) {
            if (keyword in node) {
                val values = if (keyword == "const") listOf(node[keyword]) else node.schemaArray(keyword)
                add("if (!(" + values.joinToString(" || ") { "value.equals(${literal(it)})" } + ")) return false;")
            }
        }
        if (listOf("properties", "additionalProperties", "required").any { it in node }) {
            add("if (value instanceof JsonValue.ObjectValue object) {")
            for (key in node.schemaArray("required")) {
                add("    if (!object.values().containsKey(${generatorCanonical(key)})) return false;")
            }
            for (key in node.schemaObject("properties").keys) {
                val child = pointerChild(pointerChild(pointer, "properties"), key)
                val quote = generatorCanonical(key)
                add("    if (object.values().containsKey($quote) && !${call(child, "object.values().get($quote)")}) return false;")
            }
            if ("additionalProperties" in node) {
                val names = node.schemaObject("properties").keys.joinToString(", ", transform = ::generatorCanonical)
                val test = call(pointerChild(pointer, "additionalProperties"), "entry.getValue()")
                add("    for (var entry : object.values().entrySet()) if (!Set.of($names).contains(entry.getKey()) && !$test) return false;")
            }
            add("}")
        }
        if ("items" in node || "minItems" in node) {
            add("if (value instanceof JsonValue.ArrayValue array) {")
            if ("minItems" in node) add("    if (array.values().size() < ${node["minItems"]}) return false;")
            if ("items" in node) {
                val item = call(pointerChild(pointer, "items"), "child")
                add("    for (JsonValue child : array.values()) if (!$item) return false;")
            }
            add("}")
        }
        if (listOf("minLength", "maxLength", "pattern").any { it in node }) {
            add("if (value instanceof JsonValue.StringValue string) {")
            if ("minLength" in node || "maxLength" in node) {
                add("    int length = string.value().codePointCount(0, string.value().length());")
                if ("minLength" in node) add("    if (length < ${node["minLength"]}) return false;")
                if ("maxLength" in node) add("    if (length > ${node["maxLength"]}) return false;")
            }
            if ("pattern" in node) add("    if (!${ids.getValue(pointer)}Pattern.matcher(string.value()).find()) return false;")
            add("}")
        }
        if ("minimum" in node || "maximum" in node) {
            add("if (value instanceof JsonValue.NumberValue number) {")
            for ((key, operator) in listOf("minimum" to "<", "maximum" to ">")) {
                if (key in node) {
                    val bound = generatorCanonical(node.getValue(key).toString())
                    add("    if (number.value().compareTo(new BigDecimal($bound)) $operator 0) return false;")
                }
            }
            add("}")
        }
        for (index in node.schemaArray("allOf").indices) {
            add("if (!${call(pointerChild(pointerChild(pointer, "allOf"), index))}) return false;")
        }
        if ("oneOf" in node) {
            add("int alternatives = 0;")
            for (index in node.schemaArray("oneOf").indices) {
                add("if (${call(pointerChild(pointerChild(pointer, "oneOf"), index))}) alternatives++;")
            }
            add("if (alternatives != 1) return false;")
        }
        if ("not" in node) add("if (${call(pointerChild(pointer, "not"))}) return false;")
        if ("if" in node) {
            val yes = if ("then" in node) call(pointerChild(pointer, "then")) else "true"
            val no = if ("else" in node) call(pointerChild(pointer, "else")) else "true"
            add("if (!(${call(pointerChild(pointer, "if"))} ? $yes : $no)) return false;")
        }
    }

    /** Returns the complete Java validator class for the requested package. */
    fun source(packageName: String, name: String): String = buildString {
        appendLine(
            """
            package $packageName;
            import io.github.izuloom.korda.mxc.config.JsonValue;
            import java.math.BigDecimal;
            import java.math.BigInteger;
            import java.util.Set;
            import java.util.regex.Pattern;
            /** Generated from original, SHA-256-verified MXC schema bytes. */
            final class $name {
                private $name() {}
                static void validate(JsonValue value) {
                    if (!${call("#")}) throw new IllegalArgumentException("Exact schema validation failed");
                }
                private static boolean integral(BigDecimal value) {
                    if (value.scale() <= 0 || value.signum() == 0) return true;
                    BigInteger coefficient = value.unscaledValue();
                    long scale = value.scale();
                    while (scale > 0) {
                        BigInteger[] pair = coefficient.divideAndRemainder(BigInteger.TEN);
                        if (pair[1].signum() != 0) return false;
                        coefficient = pair[0]; scale--;
                    }
                    return true;
                }
            """.trimIndent(),
        )
        for ((pointer, value) in nodes) {
            if (value is Map<*, *> && "pattern" in value && "\$ref" !in value) {
                appendLine("    private static final Pattern ${ids.getValue(pointer)}Pattern = Pattern.compile(${generatorCanonical(value["pattern"])});")
            }
        }
        for (pointer in ids.keys) append(method(pointer))
        appendLine("}")
    }
}

/** Emits stable and exact validators, recording the implementation coverage of every reviewed schema row. */
internal fun generateSchema(inputs: Path, pins: Path, upstream: Path, output: Path, receipt: Path) {
    val upstreamCommit = generatorText(generatorJson(pins)["upstreamCommit"])
    val mapping = generatorJson(inputs.resolve("schema-mapping.json"))
    require(mapping["upstream_commit"] == upstreamCommit) { "Schema mapping is bound to a different source commit" }
    val rows = generatorArray(mapping["entries"]).map(::generatorObject)
    val expected = rows.associateBy { generatorText(it["source_id"]) }
    require(expected.size == rows.size) { "Duplicate source IDs in schema mapping" }
    val cohort = schemaIdentity(upstream)
    val actual = linkedSetOf<String>()
    val schemas = mutableListOf<Map<String, Any?>>()
    val coverage = mutableListOf<Map<String, Any?>>()
    val dev = "$MXC_MODULE.dev.internal.schema"
    val stable = "$MXC_MODULE.internal.json"
    generatorReset(output)
    for ((version, path) in schemaPaths(upstream)) {
        val schema = generatorJson(path)
        val compiler = SchemaCompiler(schema)
        val targets = mutableListOf(dev to ("Schema" + version.replace('.', '_').replace('-', '_')))
        if (version == "1.0.0") targets.add(stable to "StableSchema")
        for ((pkg, name) in targets) generatorWrite(output.resolve(pkg.replace('.', '/') + "/$name.java"), compiler.source(pkg, name))
        schemas.add(mapOf("version" to version, "sha256" to lockedSchemas.getValue(version).sha256, "nodes" to compiler.nodes.size))
        for ((name, definition) in schema.schemaObject("definitions")) {
            val definitionPointer = "#/definitions/$name"
            val pointers = mutableListOf(definitionPointer)
            generatorObject(definition).schemaObject("properties").keys.mapTo(pointers) {
                pointerChild("$definitionPointer/properties", it)
            }
            for ((pointer, node) in compiler.nodes) {
                if ((pointer == definitionPointer || pointer.startsWith("$definitionPointer/")) && node is Map<*, *>) {
                    generatorObject(node).schemaArray("enum").indices.mapTo(pointers) { pointerChild("$pointer/enum", it) }
                }
            }
            for (pointer in pointers) {
                val sourceId = version + pointer
                actual.add(sourceId)
                val row = expected[sourceId] ?: error("Unmapped schema row: $sourceId")
                require(generatorArray(row["java_symbols"]).isNotEmpty()) { "Unmapped schema row: $sourceId" }
                val validator = compiler.ids.getValue(pointer.substringBeforeLast("/enum/"))
                coverage.add(row + ("validators" to targets.map { (pkg, type) -> "$pkg.$type.$validator" }))
            }
        }
    }
    require(actual == expected.keys && actual.size == 785) {
        "Unmapped schema rows: missing=${actual - expected.keys}, stale=${expected.keys - actual}"
    }
    generatorWrite(output.resolve(stable.replace('.', '/') + "/GeneratedRequestCodec.java"), Files.readString(inputs.resolve("codec.java.in")))
    generatorWrite(output.resolve(dev.replace('.', '/') + "/DevSchemaValidation.java"), devSchemaFacade(dev, cohort))
    generatorWriteJson(receipt, mapOf("upstream_commit" to upstreamCommit, "schemas" to schemas, "coverage" to coverage))
}

/** Emits the same-module dispatcher for the three exact-schema releases. */
private fun devSchemaFacade(pkg: String, cohort: String): String =
    """
    package $pkg;
    import io.github.izuloom.korda.mxc.config.JsonValue;
    /** Entry point for the same-module Dev facade, never exported by JPMS. */
    public final class DevSchemaValidation {
        /** SHA-256 identity of the version-sorted original schema hash array. */
        public static final String SCHEMA_SHA256 = "$cohort";
        private DevSchemaValidation() {}
        /**
         * Validates the exact request against its pinned draft-07 schema.
         * @param value immutable request object
         * @param version exact supported schema version
         * @throws IllegalArgumentException if the version or request is invalid
         */
        public static void validate(JsonValue value, String version) {
            switch (version) {
                case "0.9.0-alpha" -> Schema0_9_0_alpha.validate(value);
                case "1.0.0" -> Schema1_0_0.validate(value);
                case "1.1.0-alpha" -> Schema1_1_0_alpha.validate(value);
                default -> throw new IllegalArgumentException("Unregistered exact schema version");
            }
        }
    }
    """.trimIndent() + "\n"
