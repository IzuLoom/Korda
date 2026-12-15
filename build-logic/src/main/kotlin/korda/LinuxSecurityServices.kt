package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.InputStream
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.*

private const val serviceMarker = "korda-mxc-public-security-control\n"

/** Runs the paired firewall prerequisite checks. */
private fun LinuxControlFixture.firewallControls(): Map<String, Any?> {
    val fixture = workspace.resolve("firewall-tool").createDirectory()
    val marker = sandbox.resolve("firewall-tool-marker")
    val view = if (profile == "bubblewrap") bubblewrapFirewallView(fixture) else lxcFirewallView(fixture)
    if (view == null) return serviceBlocked(
        if (profile == "bubblewrap") "The firewall control requires Bubblewrap, /dev/net/tun and a usable private mount view"
        else "The LXC firewall control requires an empty private LXC mount, private bridge and no default route")
    val tool = view.links.first().first.name
    val rule = mapOf("to" to listOf(mapOf("cidr" to "192.0.2.1/32")),
        "ports" to listOf(mapOf("protocol" to "tcp", "port" to 1024)))
    val request = serviceRequest(listOf("/usr/bin/touch", marker.toString())) + ("network" to
        mapOf("egress" to mapOf("default" to "deny", "allow" to listOf(rule)), "ingress" to restrictedIngress))
    val spec = fixture.resolve("request.json")
    val encoded = JsonOutput.toJson(request)
    spec.writeText(encoded)
    val outcomes = linkedMapOf<String, Map<String, Any?>>()
    for (phase in listOf("present", "absent", "restored")) {
        for ((link, target) in view.links) {
            if (phase == "absent") Files.delete(link)
            if (phase == "restored") Files.createSymbolicLink(link, target)
        }
        val lookup = firewallLookup(view, tool)
        val present = phase != "absent"
        check(lookup.values.any { it != "absent" } == present &&
            (phase != "restored" || lookup == outcomes.getValue("present")["lookup"])) {
            "The measured $tool lookup differs from the fixture state in $phase"
        }
        outcomes[phase] = observeFirewall(view, spec, marker, present) + mapOf("lookup" to lookup)
        check(spec.readText() == encoded) { "Firewall control request was modified in $phase" }
    }
    if (view.evidence.isNotEmpty()) {
        check(Files.list(Path.of(view.environment.getValue("LXC_PATH"))).use { it.findAny().isEmpty }) {
            "Firewall controls left container state in the private LXC mount"
        }
    }
    return mapOf("status" to "passed", "tool" to tool, "searchDirectories" to view.environment.getValue("PATH").split(':'),
        "requestSha256" to linuxSha256(spec), "observations" to outcomes, "privateLxcFixture" to view.evidence)
}

/** Records the real executable lookup seen by both consumers for this phase. */
private fun LinuxControlFixture.firewallLookup(view: FirewallView, tool: String): Map<String, String> {
    return view.environment.getValue("PATH").split(':').map { Path.of(it, tool).toString() }.associateWith { file ->
        val probe = view.wrapper + listOf("/bin/sh", "-c",
            "if [ ! -e \"\$1\" ]; then echo absent; elif [ -f \"\$1\" ] && [ -x \"\$1\" ]; then /usr/bin/sha256sum -- \"\$1\"; else exit 1; fi",
            "lookup", file)
        val value = LinuxHost.run(probe, workspace, view.environment).requireSuccess("Firewall executable lookup").stdout.trim()
        if (value == "absent") value
        else value.substringBefore(' ').also { hash ->
            check(hash.matches(Regex("[0-9a-f]{64}"))) { "Cannot verify executable identity for $file" }
        }
    }
}

/** Compares exit and refusal behavior and independently checks whether the marker ran. */
private fun LinuxControlFixture.observeFirewall(
    view: FirewallView, spec: Path, marker: Path, present: Boolean,
): Map<String, Any?> {
    Files.deleteIfExists(marker)
    val sdk = LinuxHost.run(view.wrapper + launcher + listOf("exact", spec.toString()), workspace, view.environment)
        .requireSuccess("Firewall SDK control").stdout.lines().filter(String::isNotBlank).map(String::trimEnd)
    val sdkMarker = marker.isRegularFile()
    Files.deleteIfExists(marker)
    val native = linuxReplay(reference, spec, emptyMap(), workspace, view.environment, prefix = view.wrapper)
    val nativeMarker = marker.isRegularFile()
    Files.deleteIfExists(marker)
    check(sdkMarker == present && nativeMarker == present) { "The SDK or C ABI produced an unexpected firewall marker" }
    if (present) {
        val digest = linuxSha256(ByteArray(0))
        check(sdk == listOf("EXACT_STDOUT 0 $digest", "EXACT_RESULT 0") && native["status"] == 0 &&
            native["exitCode"] == 0 && native["timedOut"] == false && native["stdoutBytes"] == 0 &&
            native["stderrBytes"] == 0 && native["stdoutSha256"] == digest) {
            "The same control did not complete with its firewall tool: $sdk / $native"
        }
    } else {
        val message = native["nativeMessage"] as? String ?: error("Missing native firewall prerequisite diagnostic")
        val refused = if (profile == "bubblewrap") {
            message.startsWith("Bubblewrap: network.egress requires 'iptables-restore', which was not found on PATH or in " +
                firewallSearch.joinToString(", ") + ".") && sdk == listOf("EXACT_SETUP 12 " + message.replace('\n', ' '))
        } else {
            matchesLxcFirewallRefusal(message, sdk)
        }
        check(refused && native["status"] == 12) {
            "Absent firewall tool did not produce the same prerequisite failure: $sdk / $native"
        }
    }
    return mapOf("sdk" to sdk, "native" to native, "sdkMarkerCreated" to sdkMarker, "nativeMarkerCreated" to nativeMarker)
}

/**
 * Each launch creates its own LXC container. Match both complete diagnostics independently,
 * allowing only the generated egress chain's three UUID digits and 80-bit base32 hash to vary.
 */
internal fun matchesLxcFirewallRefusal(message: String, sdk: List<String>): Boolean {
    val diagnostic = Regex("Network policy error: iptables -N MXC-mxc-[0-9a-f]{3}-[a-z2-7]{16} " +
        "failed: nsenter: failed to execute iptables: No such file or directory")
    val line = sdk.singleOrNull() ?: return false
    val prefix = "EXACT_SETUP 12 "
    return diagnostic.matches(message) && line.startsWith(prefix) && diagnostic.matches(line.removePrefix(prefix))
}

/** Runs the provider lifetime control. */
private fun LinuxControlFixture.providerLifetime(): Map<String, Any?> {
    val provider = LinuxHost.executable("slirp4netns", env)
        ?: return serviceBlocked("Provider lifetime requires the real slirp4netns executable")
    val timeout = LinuxHost.executable("timeout", env)
        ?: return serviceBlocked("Provider lifetime requires timeout")
    val flock = LinuxHost.executable("flock", env)
        ?: return serviceBlocked("Provider lifetime requires a host lease observer")
    val directory = workspace.resolve("provider-lifetime").createDirectory()
    val tools = directory.resolve("tools").createDirectory()
    val exit = directory.resolve("provider-exit")
    val ready = sandbox.resolve("provider-ready")
    val done = sandbox.resolve("provider-done")
    val lease = sandbox.resolve("provider-active").createFile()
    Files.setPosixFilePermissions(lease, PosixFilePermissions.fromString("rw-rw-rw-"))
    boundProvider(tools, provider, timeout)
    val uri = proxyUri()
    return TestTcpListener(loopback, 0, uri, true).use { listener ->
        val original = proxyRequest(listOf(workload.toString(), "provider", uri, ready.toString(),
            done.toString(), lease.toString()), listener.port)
        val process = (original["process"] as Map<*, *>).entries.associate { it.key.toString() to it.value }
        val request = original + ("process" to (process + ("timeout" to 40_000)))
        val document = JsonOutput.toJson(request)
        val spec = directory.resolve("request.json")
        spec.writeText(document)
        val phases = listOf("ordinary", "bounded", "restored").associateWith { phase ->
            val bounded = phase == "bounded"
            val environment = if (bounded) env + mapOf("PATH" to (tools.toString() + ":" + env.getValue("PATH")),
                "MXC_TEST_PROVIDER_EXIT" to exit.toString()) else env
            listOf("sdk", "native").associateWith { api ->
                for (entry in listOf(ready, done, exit)) Files.deleteIfExists(entry)
                val start = fixtureClock()
                val before = listener.hits.get()
                val observation = observeProvider(spec, environment, api, bounded)
                val observed = ready.readText().trim().toLong()
                check(observed in start..fixtureClock() && listener.hits.get() - before == 1) {
                    "$phase/$api lacks genuine workload readiness and its owned proxy reply"
                }
                val status = if (exit.isRegularFile()) exit.readText().trim().toInt() else null
                check(status == if (bounded) 124 else null) { "$phase/$api unexpected provider exit $status" }
                if (bounded) {
                    val remaining = (observed - fixtureClock()) / 1_000_000 + 11_000
                    if (remaining > 0) Thread.sleep(remaining)
                }
                LinuxHost.run(listOf(flock.toString(), "-n", lease.toString(), "/usr/bin/true"), workspace, env)
                    .requireSuccess("Released provider workload lease")
                val completed = done.isRegularFile()
                check(completed == !bounded && (!completed || done.readText() == "done") &&
                    listener.hits.get() - before == 1 && spec.readText() == document) {
                    "$phase/$api changed completion, service calls or request identity"
                }
                mapOf("result" to observation, "workloadReady" to true, "workloadCompleted" to completed,
                    "ownedProxyReplies" to 1, "boundedProviderExit" to status, "workloadLockReleased" to true)
            }
        }
        mapOf("status" to "passed", "requestSha256" to linuxSha256(spec), "providerSha256" to linuxSha256(provider),
            "dependencyLifetimeSeconds" to 6, "observations" to phases)
    }
}

/** Interposes a bounded real provider only through a private test PATH directory. */
private fun boundProvider(tools: Path, provider: Path, timeout: Path) {
    val program = "'" + provider.toRealPath().toString().replace("'", "'\"'\"'") + "'"
    val clock = "'" + timeout.toRealPath().toString().replace("'", "'\"'\"'") + "'"
    val wrapper = tools.resolve("slirp4netns")
    wrapper.writeText(listOf("#!/bin/sh",
        "case \"\$1\" in --version|--help|-v|-h) exec $program \"\$@\" ;; esac",
        "$clock --foreground 6 $program \"\$@\"",
        "status=\$?",
        "printf '%s\\n' \"\$status\" > \"\$MXC_TEST_PROVIDER_EXIT\"",
        "exit \"\$status\"").joinToString("\n", postfix = "\n"))
    Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"))
}

/** Retrieves the same kernel clock used by the child readiness marker. */
private fun LinuxControlFixture.fixtureClock(): Long =
    LinuxHost.run(listOf(workload.toString(), "mono-clock"), workspace, env)
        .requireSuccess("Provider readiness clock").stdout.trim().toLong()

/** Verifies that only a bounded provider yields the matching native runtime error. */
private fun LinuxControlFixture.observeProvider(
    request: Path, environment: Map<String, String>, api: String, bounded: Boolean,
): Any {
    val digest = linuxSha256(serviceMarker.toByteArray())
    if (api == "sdk") {
        val actual = LinuxHost.run(launcher + listOf("exact", request.toString()), workspace, environment,
            Duration.ofSeconds(60)).requireSuccess("SDK provider lifetime").stdout.lines()
            .filter { it.startsWith("EXACT_") }.map(String::trimEnd)
        val expected = if (bounded) listOf("EXACT_SETUP 12") else listOf(
            "EXACT_STDOUT " + serviceMarker.toByteArray().size + " $digest", "EXACT_RESULT 0 " + serviceMarker.trim())
        check(actual == expected) { "Unexpected SDK provider lifetime result: $actual" }
        return actual
    }
    val actual = linuxReplay(reference, request, emptyMap(), workspace, environment)
    if (bounded) check(actual["runtimeStatus"] == 12 && actual["stage"] in listOf("poll", "finalization")) {
        "Native ABI did not report the bounded provider failure: $actual"
    }
    else check(actual["status"] == 0 && actual["exitCode"] == 0 && actual["timedOut"] == false &&
        actual["stdoutBytes"] == serviceMarker.toByteArray().size && actual["stdoutSha256"] == digest) {
        "Unexpected native ABI provider lifetime result: $actual"
    }
    return actual
}
private const val invalidProxyPolicy = "Configuration parse error: runtimeConfig.networkProxy requires " +
    "network.egress.default='deny' with no direct allow or deny rules"
private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private val restrictedIngress = mapOf("default" to "deny", "hostLoopback" to "deny")
private val restrictedNetwork = mapOf("egress" to mapOf("default" to "deny"), "ingress" to restrictedIngress)
private val firewallSearch = listOf("/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin")

/** Describes the test-private executable lookup seen by both SDK and native probes. */
private data class FirewallView(
    val wrapper: List<String>, val environment: Map<String, String>, val links: List<Pair<Path, Path>>,
    val evidence: Map<String, Any?> = emptyMap(),
)

/** Scope the missing-tool view to inherited read-only directories and owned shadow links. */
private fun LinuxControlFixture.bubblewrapFirewallView(fixture: Path): FirewallView? {
    val bwrap = LinuxHost.executable("bwrap", env) ?: return null
    if (Path.of("/dev/net/tun").notExists()) return null
    val cache = env["XDG_CACHE_HOME"] ?: return null
    val wrapper = mutableListOf(bwrap.toString(), "--die-with-parent", "--ro-bind", "/", "/", "--dev", "/dev",
        "--dev-bind", "/dev/net/tun", "/dev/net/tun", "--proc", "/proc",
        "--bind", workspace.toString(), workspace.toString(), "--bind", sandbox.toString(), sandbox.toString(),
        "--bind", cache, "/mnt")
    val directories = firewallSearch.map { Path.of(it) }.filter { it.resolve("iptables-restore").isRegularFile() }
        .map { it.toRealPath() }.distinct()
    if (directories.isEmpty()) return null
    val links = directories.mapIndexed { index, directory ->
        val original = fixture.resolve("original-$index").createDirectory()
        val shadow = fixture.resolve("shadow-$index").createDirectory()
        directory.listDirectoryEntries().forEach { entry ->
            Files.createSymbolicLink(shadow.resolve(entry.name), original.resolve(entry.name))
        }
        wrapper += listOf("--ro-bind", directory.toString(), original.toString(),
            "--ro-bind", shadow.toString(), directory.toString())
        shadow.resolve("iptables-restore") to original.resolve("iptables-restore")
    }
    wrapper += "--"
    val isolated = env + mapOf("PATH" to firewallSearch.joinToString(":"), "XDG_CACHE_HOME" to "/mnt", "LC_ALL" to "C")
    val probe = LinuxHost.run(wrapper + "/usr/bin/true", workspace, isolated, Duration.ofSeconds(15))
    if (probe.status != 0 && probe.stderr.startsWith("bwrap: Creating new namespace failed: Operation not permitted")) return null
    probe.requireSuccess("Private Bubblewrap firewall fixture")
    return FirewallView(wrapper, isolated, links)
}

/** Requires a private root namespace with no host LXC state before substituting the PATH fixture. */
private fun LinuxControlFixture.lxcFirewallView(fixture: Path): FirewallView? {
    if (LinuxHost.run(listOf("id", "-u"), workspace, env).requireSuccess("LXC firewall identity").stdout.trim() != "0") return null
    val namespaces = listOf("net", "mnt").associateWith { Files.readSymbolicLink(Path.of("/proc/self/ns/$it")).toString() }
    if (namespaces.any { (kind, value) -> Files.readSymbolicLink(Path.of("/proc/1/ns/$kind")).toString() == value }) return null
    val store = env["LXC_PATH"]?.let { Path.of(it) } ?: return null
    val hostStore = Path.of("/proc/1/root/var/lib/lxc")
    if (!store.isAbsolute || !store.isDirectory() || !hostStore.isDirectory() ||
        !Files.isSameFile(store, Path.of("/var/lib/lxc")) || Files.isSameFile(store, hostStore) ||
        Files.list(store).use { it.findAny().isPresent }) return null
    val list = LinuxHost.run(listOf("ip", "-j", "-d", "link", "show"), workspace, env)
        .requireSuccess("Private bridge inspection").stdout
    val interfaces = (JsonSlurper().parseText(list) as List<*>).map { it as Map<*, *> }.associate {
        it["ifname"].toString() to (it["linkinfo"] as? Map<*, *>)?.get("info_kind")
    }
    if (interfaces.keys != setOf("lo", "lxcbr0") || interfaces["lxcbr0"] != "bridge") return null
    for (family in listOf("-4", "-6")) {
        val routes = LinuxHost.run(listOf("ip", "-j", family, "route", "show", "default"), workspace, env)
            .requireSuccess("Private routing inspection").stdout
        if ((JsonSlurper().parseText(routes) as List<*>).isNotEmpty()) return null
    }
    val bin = fixture.resolve("bin").createDirectory()
    for (directory in firewallSearch.map { Path.of(it) }.filter { it.isDirectory() }) {
        for (entry in directory.listDirectoryEntries()) {
            val link = bin.resolve(entry.name)
            if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS) && entry.isRegularFile() && entry.isExecutable()) {
                Files.createSymbolicLink(link, entry)
            }
        }
    }
    val excluded = bin.resolve("iptables")
    if (!excluded.isSymbolicLink()) return null
    val proof = mapOf("namespaces" to namespaces, "interfaces" to interfaces, "store" to store.toString(),
        "storeDevice" to Files.getAttribute(store, "unix:dev"), "storeInode" to Files.getAttribute(store, "unix:ino"))
    return FirewallView(emptyList(), env + mapOf("PATH" to bin.toString(), "LC_ALL" to "C"),
        listOf(excluded to Files.readSymbolicLink(excluded)), proof)
}

/** Exercises the DNS, HTTP proxy, firewall prerequisite and provider lifecycle controls. */
internal fun LinuxControlFixture.networkServices(): Map<String, Any?> {
    val address = ownedPrivateV4()
    val results = linkedMapOf<String, Any?>()
    results["dns"] = if (address == null) serviceBlocked("No private IPv4 address for the DNS fixture") else dnsControls(address)
    results["proxy"] = proxyControls(address)
    results["missingFirewallTool"] = firewallControls()
    if (profile == "bubblewrap") results["providerLifetime"] = providerLifetime()
    return results
}

/** Compares the request-policy error without needing a runnable network namespace. */
internal fun LinuxControlFixture.mixedProxyWithoutNetwork(): Map<String, Any?> =
    TestTcpListener(loopback, 0, proxyUri(), true).use { listener ->
        mixedProxyRefusal(proxyRequest(listOf("/usr/bin/true"), listener.port), listener)
    }

/** Selects an assigned private IPv4 address for a listener on this test host. */
private fun ownedPrivateV4(): Inet4Address? =
    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }

/** Returns a setup observation when an independently checked prerequisite is absent. */
private fun serviceBlocked(reason: String): Map<String, Any?> = mapOf("status" to "blocked", "reason" to reason)

/** Creates an exact request without covering the guest's own network configuration. */
private fun LinuxControlFixture.serviceRequest(command: List<String>): Map<String, Any?> = request(command) { mounts ->
    val runtimePaths = setOf("/usr", "/bin", "/lib", "/lib64", "/sbin", workload.parent.toString())
    mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>).filter { it in runtimePaths }
}

/** Restricts direct egress to one test-owned address, port and transport. */
private fun ownedRule(address: Inet4Address, port: Int, protocol: String): Map<String, Any> = mapOf(
    "to" to listOf(mapOf("cidr" to address.hostAddress + "/32")),
    "ports" to listOf(mapOf("protocol" to protocol, "port" to port)),
)

/** Records exactly one controlled connection per successful SDK and C invocation. */
private fun LinuxControlFixture.serviceExact(
    label: String, document: Map<String, Any?>, allowed: Boolean, hits: AtomicInteger, accepts: AtomicInteger? = null,
): Map<String, Any?> {
    var initialHits = 0
    var initialAccepts = 0
    val expected = if (allowed) 1 else 0
    val evidence = exact(label, document, if (allowed) 0 else 9, if (allowed) serviceMarker else "",
        reset = {
            initialHits = hits.get()
            initialAccepts = accepts?.get() ?: 0
        }, post = {
            check(hits.get() - initialHits == expected &&
                (accepts == null || accepts.get() - initialAccepts == expected)) {
                "$label did not observe exactly $expected service interactions in each API"
            }
        })
    return evidence + mapOf("sdkMatchingConnections" to expected, "nativeMatchingConnections" to expected)
}

/** Tests an ephemeral UDP port and the standard DNS port when this identity can bind it. */
private fun LinuxControlFixture.dnsControls(address: Inet4Address): Map<String, Any?> {
    val ephemeral = openDns(address, 0).use { server -> dnsPolicy(address, server, "ephemeral") }
    val standard = try {
        openDns(address, 53)
    } catch (failure: BindException) {
        return mapOf("status" to "passed", "ephemeral" to ephemeral,
            "standardPortPending" to serviceBlocked(failure.message ?: "UDP/53 is unavailable"))
    }
    return mapOf("status" to "passed", "ephemeral" to ephemeral,
        "standard" to standard.use { server -> dnsPolicy(address, server, "standard") })
}

/** Binds a disposable IPv4 UDP listener and closes it when setup is refused. */
private fun openDns(address: Inet4Address, port: Int): DatagramSocket {
    val server = DatagramSocket(null)
    try {
        server.bind(InetSocketAddress(address, port))
        server.soTimeout = 100
        return server
    } catch (failure: Exception) {
        server.close()
        throw failure
    }
}

/** Sends an allow, deny and restored DNS request to a responder bound only for this test. */
private fun LinuxControlFixture.dnsPolicy(
    address: Inet4Address, server: DatagramSocket, phase: String,
): Map<String, Any?> {
    val label = UUID.randomUUID().toString().replace("-", "").toByteArray()
    val suffix = byteArrayOf(4) + "test".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
    val hex = HexFormat.of()
    val question = byteArrayOf(label.size.toByte()) + label + suffix
    val requestPacket = hex.parseHex("f31201000001000000000000") + question
    val responsePacket = hex.parseHex("f31281800001000100000000") + question +
        hex.parseHex("c00c00010001000000000004c0000207")
    val visits = AtomicInteger()
    val failure = AtomicReference<Throwable>()
    val responder = thread(isDaemon = true, name = "mxc-owned-dns") {
        try {
            while (!server.isClosed) {
                val packet = DatagramPacket(ByteArray(512), 512)
                try {
                    server.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (packet.length == requestPacket.size && packet.data.copyOf(packet.length).contentEquals(requestPacket)) {
                    visits.incrementAndGet()
                    server.send(DatagramPacket(responsePacket, responsePacket.size, packet.socketAddress))
                }
            }
        } catch (error: Exception) {
            if (!server.isClosed) failure.set(error)
        }
    }
    try {
        val port = server.localPort
        val request = serviceRequest(listOf(workload.toString(), "dns", address.hostAddress, port.toString(),
            hex.formatHex(requestPacket), hex.formatHex(responsePacket)))
        val rule = ownedRule(address, port, "udp")
        val observations = listOf("allow", "deny", "restored").associateWith { name ->
            val egress = mutableMapOf<String, Any>("default" to "deny", "allow" to listOf(rule))
            if (name == "deny") egress["deny"] = listOf(rule)
            val document = request + ("network" to mapOf("egress" to egress, "ingress" to restrictedIngress))
            serviceExact("dns-$phase-$name", document, name != "deny", visits)
        }
        return mapOf("status" to "passed", "testedPort" to port, "transport" to "udp", "responses" to visits.get(),
            "allowDenyAllow" to listOf(0, 9, 0), "phases" to observations)
    } finally {
        server.close()
        responder.join(3000)
        check(!responder.isAlive) { "The DNS test responder did not stop" }
        failure.get()?.let { throw IllegalStateException("DNS test responder failed", it) }
    }
}

/** Generates a synthetic URI that the owned proxy matches literally and never forwards. */
private fun proxyUri(): String = "http://korda-mxc-owned.invalid/" + UUID.randomUUID()

/** Hosts a local, bounded marker responder for HTTP proxy and ordinary TCP checks. */
private class TestTcpListener(address: InetAddress, requested: Int, private val token: String, private val http: Boolean) :
    AutoCloseable {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(address, requested))
        soTimeout = 100
    }
    val port = server.localPort
    val hits = AtomicInteger()
    val accepts = AtomicInteger()
    private val failure = AtomicReference<Throwable>()
    private val responder = thread(name = "mxc-owned-marker", isDaemon = true) { respond() }

    /** Reads a bounded ASCII line or returns null when the client disconnects. */
    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        repeat(1024) {
            val next = input.read()
            if (next < 0) return null
            if (next == 10) return text.toString().trimEnd('\r')
            text.append(next.toChar())
        }
        return null
    }

    /** Counts actual accepts and sends the marker only for this test's nonce or URI. */
    private fun respond() {
        try {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                accepts.incrementAndGet()
                client.use {
                    try {
                        it.soTimeout = 2000
                        val input = it.getInputStream().buffered()
                        val expected = if (http) "GET $token HTTP/1.1" else token
                        if (line(input) != expected) return@use
                        if (http) {
                            var complete = false
                            for (index in 0 until 16) {
                                val header = line(input) ?: return@use
                                if (header.isEmpty()) {
                                    complete = true
                                    break
                                }
                            }
                            if (!complete) return@use
                        }
                        hits.incrementAndGet()
                        val header = if (http) "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                            serviceMarker.toByteArray().size + "\r\n\r\n" else ""
                        it.getOutputStream().write((header + serviceMarker).toByteArray())
                    } catch (_: SocketException) {
                        // The guest can close a refused or interrupted request before reading a reply.
                    } catch (_: SocketTimeoutException) {
                        // Do not let unrelated or abandoned sockets block the test's listener.
                    }
                }
            }
        } catch (error: Exception) {
            if (!server.isClosed) failure.set(error)
        }
    }

    /** Stops the fixture and propagates responder setup or processing failures. */
    override fun close() {
        server.close()
        responder.join(3000)
        check(!responder.isAlive) { "The TCP marker responder did not stop" }
        failure.get()?.let { throw IllegalStateException("TCP marker responder failed", it) }
    }
}

/** Builds a proxy-only policy that explicitly denies ordinary egress and ingress. */
private fun LinuxControlFixture.proxyRequest(command: List<String>, port: Int): Map<String, Any?> =
    serviceRequest(command) + mapOf("network" to restrictedNetwork,
        "runtimeConfig" to mapOf("networkProxy" to "http://127.0.0.1:$port"))

/** Confirms a mixed direct and proxy policy refuses admission before either API connects. */
private fun LinuxControlFixture.mixedProxyRefusal(
    request: Map<String, Any?>, listener: TestTcpListener,
): Map<String, Any?> {
    val mixed = request + ("network" to (restrictedNetwork + ("egress" to mapOf("default" to "allow"))))
    val before = listener.accepts.get()
    val observation = refusal("proxy-mixed", mixed, 1) { it == invalidProxyPolicy }
    check(listener.accepts.get() == before) { "A rejected mixed proxy configuration contacted the test endpoint" }
    return observation + ("ownedProxyReplies" to 0)
}

/** Repeats an identical proxy request before, during and after an endpoint outage. */
private fun LinuxControlFixture.proxyControls(address: Inet4Address?): Map<String, Any?> {
    val uri = proxyUri()
    val command = listOf(workload.toString(), "proxy", uri)
    val port: Int
    val request: Map<String, Any?>
    val results = linkedMapOf<String, Any?>()
    TestTcpListener(loopback, 0, uri, true).use { listener ->
        port = listener.port
        request = proxyRequest(command, port)
        results["available"] = serviceExact("proxy-available", request, true, listener.hits)
        results["mixedConfigurationRejected"] = mixedProxyRefusal(request, listener)
    }
    serviceExact("proxy-closed", request, false, AtomicInteger()).also { results["closed"] = it }
    TestTcpListener(loopback, port, uri, true).use { listener ->
        results["restored"] = serviceExact("proxy-restored", request, true, listener.hits)
        val before = listener.accepts.get()
        results["ordinaryOrigin"] = if (address == null) serviceBlocked("No private IPv4 address for the ordinary origin")
            else ordinaryOrigin(address, request)
        check(listener.accepts.get() == before) { "The ordinary TCP client contacted the marker proxy" }
        results["proxyStillWorking"] = serviceExact("proxy-confirmed", request, true, listener.hits)
    }
    return mapOf("status" to "passed", "externalEndpointAvailableClosedRestored" to listOf(0, 9, 0)) + results
}

/** Verifies a TCP client allowed by direct policy cannot reach its origin in proxy-only mode. */
private fun LinuxControlFixture.ordinaryOrigin(address: Inet4Address, proxy: Map<String, Any?>): Map<String, Any?> {
    val nonce = UUID.randomUUID().toString()
    return TestTcpListener(address, 0, nonce, false).use { listener ->
        val origin = serviceRequest(listOf(workload.toString(), "tcp", address.hostAddress, listener.port.toString(), nonce))
        val allow = origin + ("network" to mapOf("ingress" to restrictedIngress, "egress" to
            mapOf("default" to "deny", "allow" to listOf(ownedRule(address, listener.port, "tcp")))))
        val confined = origin + mapOf("network" to proxy.getValue("network"), "runtimeConfig" to proxy.getValue("runtimeConfig"))
        val results = listOf("allowed", "proxy-only", "restored").associateWith { name ->
            val permitted = name != "proxy-only"
            serviceExact("origin-$name", if (permitted) allow else confined, permitted, listener.hits, listener.accepts)
        }
        mapOf("status" to "passed", "address" to address.hostAddress, "port" to listener.port, "phases" to results)
    }
}
