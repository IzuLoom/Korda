import { strict as assert } from "node:assert";
import { execFile } from "node:child_process";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { promisify } from "node:util";

// By default test the independently built Node client. Pass SR_DOTNET_DRIVER
// to repeat the identical black-box checks against the locked .NET build.
const dll = process.env.SR_DOTNET_DRIVER;
const executable = dll ? "dotnet" : process.execPath;
const driver = dll || join(__dirname, "index.js");
const sseCase = (dll ? "SR-I02" : "SR-I11") + "-negative-sse-msgpack";

async function run(...args: string[]): Promise<string> {
    const result = await promisify(execFile)(executable, [driver, ...args], { timeout: 10_000 });
    return result.stdout;
}

async function rejected(args: string[], reason: RegExp): Promise<void> {
    await assert.rejects(run(...args), (err: Error & { code: number; stdout: string; stderr: string }) => {
        assert.equal(err.code, 1);
        assert.match(err.stderr, reason);
        assert.doesNotMatch(err.stdout, /"event":"(defect_detected|rejected_before_dispatch)"/);
        return true;
    });
}

test("metadata remains usable without any lab peers", async () => {
    assert.ok(JSON.parse(await run("--metadata")));
});

test("an asserted host or vector fingerprint requires its input", async () => {
    await rejected(["--metadata", "--expected-profile", "kestrel"], /--control-url/);
    await rejected(["--metadata", "--expected-vectors-digest", "0".repeat(64)], /--vectors-dir/);
});

test("the driver rejects unknown transport and protocol selectors before running any cases", async () => {
    await rejected(["--metadata", "--transport", "unknown"], /--transport/);
    await rejected(["--metadata", "--protocol", "unknown"], /--protocol/);
});

test("fault controls never fall back to simulated successes without a relay", async () => {
    await rejected(["--base-url", "http://127.0.0.1:1", "--suite", "negative-controls"], /--relay-control-url/);
});

test("an unfiltered run requires both the spawned PID and challenge", async () => {
    const url = "http://127.0.0.1:1";
    const args = ["--base-url", url, "--control-url", url, "--relay-control-url", url];
    await rejected([...args, "--expected-pid", "1"], /--expected-challenge/);
    await rejected([...args, "--expected-challenge", "0".repeat(32)], /--expected-pid/);
});

test("a failed negotiation does not prove that MessagePack over SSE was refused", async () => {
    const peer = createServer((_request, response) => response.writeHead(401).end());
    await new Promise<void>((resolve) => peer.listen(0, "127.0.0.1", resolve));
    try {
        const address = peer.address();
        assert.ok(address && typeof address === "object");
        await rejected(["--base-url", "http://127.0.0.1:" + address.port, "--suite", "interop", "--case", sseCase],
            /"failedCases":1/);
    } finally {
        peer.close();
    }
});

test("a valid challenge cannot attest a different direct or relayed data endpoint", async () => {
    const peer = createServer((request, response) => {
        const uri = "http://127.0.0.1:" + request.socket.localPort;
        const body = request.url === "/__lab/challenge"
            ? { uri, pid: process.pid, challenge: "1".repeat(32), runNonce: "test", role: "reference-host",
                profile: "kestrel", runtimeVersions: { dotnet: "11.0.1" }, libraryHashes: { fixture: "0".repeat(64) } }
            : { ok: true, relayUri: uri, controlUri: uri, upstreamUri: "http://127.0.0.1:1" };
        response.setHeader("Content-Type", "application/json");
        response.end(JSON.stringify(body));
    });
    await new Promise<void>((resolve) => peer.listen(0, "127.0.0.1", resolve));
    try {
        const address = peer.address();
        assert.ok(address && typeof address === "object");
        const url = "http://127.0.0.1:" + address.port;
        await rejected(["--metadata", "--control-url", url, "--expected-profile", "other"], /profile mismatch/);
        const args = ["--suite", "interop", "--case", sseCase, "--control-url", url];
        await rejected([...args, "--base-url", "http://127.0.0.1:1"], /endpoint mismatch/);
        await rejected([...args, "--base-url", url, "--relay-control-url", url], /endpoint mismatch/);
    } finally {
        peer.close();
    }
});
