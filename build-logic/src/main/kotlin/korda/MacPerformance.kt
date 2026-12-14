package korda

import java.nio.file.Path
import kotlin.io.path.readText

/** Requires the matching installed JAR and library to have passed the independent Seatbelt platform check. */
internal fun checkSeatbeltCandidate(parity: PerformanceJson, jarHash: String, libraryHash: String) {
    check(parity["runtime"] == NativeRuntime.MACOS.id && parity["jarSha256"] == jarHash &&
        parity["librarySha256"] == libraryHash && parity["backendAvailable"] == true) {
        "Seatbelt performance requires successful platform parity for the measured JAR and library"
    }
    val scenarios = parity["scenarios"] as? List<*> ?: error("Missing Seatbelt platform scenarios")
    check(scenarios.containsAll(listOf("separate", "binary", "pty", "timeout", "read-allowed", "read-denied"))) {
        "Incomplete Seatbelt platform parity"
    }
}

/** Bind JVM and Native Image parity to the verified C workloads before allowing measurements or comparisons. */
internal fun seatbeltParity(cases: List<PerformanceCase>, verified: PerformanceJson): PerformanceJson {
    check(cases.isNotEmpty() && verified.keys == cases.map { it.name }.toSet())
    return listOf("jvm", "native-image").associate { mode ->
        for (case in cases) {
            val results = verified.objectAt(case.name)
            val native = results.objectAt("native")
            val sdk = results.objectAt(mode)
            val bytes = case.width.toLong() * (case.input + case.stdout + case.stderr)
            check((native["verifiedBytes"] as Number).toLong() == bytes &&
                listOf("requestSha256", "verifiedBytes", "verifiedWireBytes").all { native.getValue(it) == sdk.getValue(it) }) {
                "Seatbelt $mode and C disagree on the request or payload for ${case.name}"
            }
        }
        "seatbelt/$mode" to mapOf("status" to "passed", "positiveBackendAcceptance" to true, "workloads" to cases.size)
    }
}

/** Include all effective policies and workload code in comparisons, ignoring only the private run directory. */
internal fun seatbeltPolicyHash(requests: Map<String, Path>, fixture: LinuxFixture, source: Path): String {
    val root = fixture.sandbox.parent.toString()
    val policies = requests.toSortedMap().mapValues { (_, path) -> path.readText().replace(root, "<fixture>") }
    return performanceHash(nativeJson(listOf(performanceHash(source), policies)).toByteArray())
}
