package korda

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.*

private const val socketMarker = "korda-mxc-public-security-control\n"

/** Preserve ingress checks when the host defers positive egress checks. */
internal fun LinuxControlFixture.networkPolicy(): Map<String, Any?> {
    val uid = LinuxHost.run(listOf("id", "-u"), workspace, env).requireSuccess("Network host identity").stdout.trim()
    val restricted = profile == "lxc-unprivileged" && uid != "0"
    val ingress = if (restricted) mapOf("status" to "blocked", "category" to "permission") else ingressPolicies()
    val blocker = if (restricted) mapOf("status" to "blocked", "category" to "permission",
        "reason" to "LXC network configuration requires host root") else namespaceRefusal()
    return mapOf("ingress" to ingress, "egress" to (blocker ?: tcpPolicies()),
        "services" to if (blocker == null) networkServices() else mixedProxyWithoutNetwork())
}

/** Preserve the guest's own network configuration. */
private fun LinuxControlFixture.networkRequest(command: List<String>): Map<String, Any?> = request(command) { mounts ->
    mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>).filter { it != "/etc" }
}

/** Compare restrictive and explicitly unsupported ingress declarations. */
private fun LinuxControlFixture.ingressPolicies(): Map<String, Any?> {
    val marker = sandbox.resolve("ingress-control-marker")
    return listOf("restrictive", "default", "restored", "hostLoopback", "restoredAgain").associateWith { phase ->
        val field = phase.takeIf { it == "default" || it == "hostLoopback" }
        val ingress = mutableMapOf("default" to "deny", "hostLoopback" to "deny")
        if (field != null) ingress[field] = "allow"
        val spec = networkRequest(listOf("/usr/bin/touch", marker.toString())).toMutableMap()
        spec["network"] = mapOf("egress" to mapOf("default" to "deny"), "ingress" to ingress)
        marker.deleteIfExists()
        if (field == null) exact("ingress-$phase", spec, 0, "", reset = { marker.deleteIfExists() },
            post = { check(marker.isRegularFile()) { "Allowed ingress control did not run" } })
        else {
            val name = "network.ingress.$field"
            refusal("ingress-$phase", spec, 12) {
                if (profile == "bubblewrap") it.startsWith("Bubblewrap: $name='allow' is not supported.")
                else it.startsWith("Inbound network policy error: $name asks for permissive inbound")
            }.also { check(marker.notExists()) { "Ingress setup refusal ran the child" } }
        }
    }
}

/** Independently measure the namespace refusal, then confirm it through both native entry points. */
private fun LinuxControlFixture.namespaceRefusal(): Map<String, Any?>? {
    if (profile != "bubblewrap") return null
    val status = listOf(emptyList(), listOf("--net")).firstNotNullOfOrNull { flag ->
        val probe = LinuxHost.run(listOf("unshare", "--user", "--map-current-user", "--keep-caps") + flag +
            listOf("--", "/usr/bin/printf", "%s", "MXC_NETWORK_NAMESPACE_READY"), workspace, env + ("LC_ALL" to "C"))
        if (probe.status == 0 && probe.stdout == "MXC_NETWORK_NAMESPACE_READY") return@firstNotNullOfOrNull null
        check(probe.status == 1 && probe.stdout.isEmpty() && probe.stderr.startsWith("unshare: ") &&
            listOf("Operation not permitted", "Permission denied").any { probe.stderr.trim().endsWith(it) }) {
            "Unexpected namespace probe result: $probe"
        }
        probe.stderr.trim()
    } ?: return null
    ServerSocket().use { socket ->
        socket.bind(InetSocketAddress("127.0.0.1", 0))
        val spec = networkRequest(listOf("/usr/bin/true")).toMutableMap()
        spec["network"] = mapOf("egress" to mapOf("default" to "deny"),
            "ingress" to mapOf("default" to "deny", "hostLoopback" to "deny"))
        spec["runtimeConfig"] = mapOf("networkProxy" to "http://127.0.0.1:${socket.localPort}")
        return refusal("namespace-permission", spec, 12) { detail ->
            (detail.startsWith("Bubblewrap: user namespace startup exited during startup (exit status: 1): stderr:") &&
                status in detail) ||
                detail.startsWith("Bubblewrap: runtimeConfig.networkProxy requires unprivileged user and network namespaces, " +
                    "which this host refused (unshare --user --net exited with exit status: 1).")
        } + mapOf("status" to "blocked", "category" to "permission", "namespaceProbe" to status)
    }
}

/** Serve one run's nonce over a test-owned socket. */
private class LinuxEcho(private val server: ServerSocketChannel) : AutoCloseable {
    val nonce = UUID.randomUUID().toString()
    val hits = AtomicInteger()
    private val running = AtomicBoolean(true)
    private val failure = AtomicReference<Throwable>()
    private val worker = thread(name = "mxc-fixture-echo", isDaemon = true) { respond() }

    /** Answer only the nonce issued to this test's child. */
    private fun respond() {
        try {
            server.configureBlocking(false)
            val expected = "$nonce\n".toByteArray()
            while (running.get()) {
                val request = server.accept()
                if (request == null) {
                    Thread.sleep(5)
                    continue
                }
                request.use { client ->
                    client.configureBlocking(false)
                    val input = ByteBuffer.allocate(expected.size)
                    val deadline = System.nanoTime() + 2_000_000_000L
                    while (input.hasRemaining() && System.nanoTime() < deadline && running.get()) {
                        val read = client.read(input)
                        if (read < 0) break
                        if (read == 0) Thread.sleep(5)
                    }
                    if (input.position() == expected.size && input.array().contentEquals(expected)) {
                        hits.incrementAndGet()
                        val reply = ByteBuffer.wrap(socketMarker.toByteArray())
                        while (reply.hasRemaining() && System.nanoTime() < deadline && running.get()) {
                            if (client.write(reply) == 0) Thread.sleep(5)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (running.get()) failure.set(error)
        }
    }

    /** Stop the fixture server and propagate test infrastructure failures. */
    override fun close() {
        running.set(false)
        server.close()
        worker.join(3000)
        check(!worker.isAlive) { "Fixture marker service did not stop" }
        failure.get()?.let { throw IllegalStateException("Marker service failed", it) }
    }
}

/** Observe access to a self-owned Unix socket in allowed, omitted, and restored mounts. */
internal fun LinuxControlFixture.unixEndpoint(): Map<String, Any?> {
    val folder = sandbox.parent.resolve("local-socket").createDirectory()
    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"))
    val socket = folder.resolve("echo")
    val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    server.bind(UnixDomainSocketAddress.of(socket))
    Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw-rw-"))
    LinuxEcho(server).use { echo ->
        val command = listOf(workload.toString(), "unix", folder.toString(), echo.nonce)
        return listOf("granted", "ungranted", "restored").associateWith { phase ->
            val permitted = phase != "ungranted"
            val visits = echo.hits.get()
            val spec = request(command) { mounts ->
                if (permitted) mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>) + folder.toString()
            }
            exact("unix-$phase", spec, if (permitted) 0 else 17, if (permitted) socketMarker else "").also {
                check(echo.hits.get() - visits == if (permitted) 2 else 0) { "Unix marker reachability differs in $phase" }
            }
        }
    }
}

/** Select an existing private IPv4 address and avoid touching any other service. */
private fun privateV4(): Inet4Address? = NetworkInterface.getNetworkInterfaces().toList()
    .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
    .firstOrNull { it.isSiteLocalAddress }

/** Bind a marker port for TCP, CIDR exception, and port range allow/deny controls. */
internal fun LinuxControlFixture.tcpPolicies(): Map<String, Any?> {
    val root = LinuxHost.run(listOf("id", "-u"), workspace, env).requireSuccess("Network test identity").stdout.trim() == "0"
    if (profile == "lxc-unprivileged" && !root) {
        return mapOf("status" to "blocked", "reason" to "LXC network configuration requires host root")
    }
    val address = privateV4() ?: return mapOf("status" to "blocked", "reason" to "No private IPv4 address on host")
    val server = ServerSocketChannel.open().bind(InetSocketAddress(address, 0))
    val port = (server.localAddress as InetSocketAddress).port
    LinuxEcho(server).use { echo ->
        val command = listOf(workload.toString(), "tcp", address.hostAddress, port.toString(), echo.nonce)
        val ip = address.hostAddress
        val host = mapOf("cidr" to "$ip/32")
        val octets = ip.split('.').toMutableList()
        val last = octets.last().toInt()
        octets[3] = (last and 254).toString()
        val cidr = octets.joinToString(".") + "/31"
        octets[3] = (last xor 1).toString()
        val neighbor = octets.joinToString(".") + "/32"
        val cases = listOf(
            "tcp" to (mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port))) to
                mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port)))),
            "cidr" to (mapOf("to" to listOf(mapOf("cidr" to cidr, "except" to listOf(neighbor))),
                "ports" to listOf(mapOf("protocol" to "tcp", "port" to port))) to
                mapOf("to" to listOf(mapOf("cidr" to cidr, "except" to listOf("$ip/32"))),
                    "ports" to listOf(mapOf("protocol" to "tcp", "port" to port)))),
            "port-first" to (mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port, "endPort" to port + 1))) to
                mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port + 1, "endPort" to port + 2)))),
            "port-last" to (mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port - 1, "endPort" to port))) to
                mapOf("to" to listOf(host), "ports" to listOf(mapOf("protocol" to "tcp", "port" to port - 2, "endPort" to port - 1)))),
        )
        return cases.associate { (name, rules) ->
            name to listOf("allow", "deny", "restored").associateWith { phase ->
                val allowed = phase != "deny"
                val policy = mutableMapOf<String, Any?>("default" to "deny", "allow" to listOf(if (allowed) rules.first else rules.second))
                if (name == "tcp" && !allowed) policy["deny"] = listOf(rules.first)
                val data = request(command) { mounts ->
                    mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>).filter { it != "/etc" }
                }.toMutableMap()
                data["network"] = mapOf("egress" to policy, "ingress" to mapOf("default" to "deny", "hostLoopback" to "deny"))
                val visits = echo.hits.get()
                exact("$name-$phase", data, if (allowed) 0 else 9, if (allowed) socketMarker else "").also {
                    check(echo.hits.get() - visits == if (allowed) 2 else 0) { "Controlled TCP marker results differ in $name/$phase" }
                }
            }
        }
    }
}
