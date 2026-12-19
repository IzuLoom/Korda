import { strict as assert } from "node:assert";
import { execFile } from "node:child_process";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { promisify } from "node:util";
import { DefaultHttpClient, HttpRequest, HttpResponse } from "@microsoft/signalr";
import { TransportProbe } from "./transportProbe";

// By default test the independently built Node client. Pass SR_DOTNET_DRIVER
// to repeat the identical black-box checks against the locked .NET build.
const dll = process.env.SR_DOTNET_DRIVER;
const executable = dll ? "dotnet" : process.execPath;
const driver = dll || join(__dirname, "index.js");
const sseCase = (dll ? "SR-I02" : "SR-I11") + "-negative-sse-msgpack";

if (!dll) {
    const hub = "http://127.0.0.1/testhub";
    const handshake = '{"protocol":"json","version":1}\u001e';
    const close = '{"type":7}\u001e';
    const ok = new HttpResponse(200);

    /** Return a distinct private HTTP transport ID for each simulated negotiation. */
    function negotiation(id: string): HttpResponse {
        return new HttpResponse(200, "OK", JSON.stringify({
            negotiateVersion: 1, connectionId: "public-" + id, connectionToken: id,
        }));
    }

    test("a late SSE stop POST cannot consume the next start's handshake", async t => {
        let release!: (response: HttpResponse) => void;
        const delayed = new Promise<HttpResponse>(resolve => { release = resolve; });
        let generation = 0;
        t.mock.method(DefaultHttpClient.prototype, "send", async (request: HttpRequest) => {
            if (request.url?.endsWith("/negotiate")) return negotiation(String(++generation));
            return request.content === close ? delayed : ok;
        });
        const probe = new TransportProbe();
        const client = probe.createHttpClient();
        await client.post(hub + "/negotiate");
        await client.post(hub + "?id=1", { content: handshake });
        const stopping = client.post(hub + "?id=1", { content: close });
        await client.post(hub + "/negotiate");
        release(ok);
        await stopping;
        assert.deepEqual(probe.httpHandshakes, [{ protocol: "json", hubVersion: 1 }]);
        await client.post(hub + "?id=1", { content: close });
        await client.post(hub + "?id=2", { content: handshake });
        assert.equal(probe.negotiateCount, 2);
        assert.equal(probe.postSendCount, 4);
        assert.deepEqual(probe.httpHandshakes, [
            { protocol: "json", hubVersion: 1 }, { protocol: "json", hubVersion: 1 },
        ]);
    });

    test("failed HTTP sends cannot publish a handshake or disarm a later negotiation", async t => {
        let fail!: (error: Error) => void;
        const delayed = new Promise<HttpResponse>((_, reject) => { fail = reject; });
        let generation = 0;
        let sends = 0;
        t.mock.method(DefaultHttpClient.prototype, "send", async (request: HttpRequest) => {
            if (request.url?.endsWith("/negotiate")) return negotiation(String(++generation));
            if (++sends === 1) return delayed;
            if (sends === 2) throw new Error("retry");
            if (sends === 3) return new HttpResponse(503);
            return ok;
        });
        const probe = new TransportProbe();
        const client = probe.createHttpClient();
        await client.post(hub + "/negotiate");
        const stale = client.post(hub + "?id=1", { content: handshake });
        await client.post(hub + "/negotiate");
        fail(new Error("stopped"));
        await assert.rejects(stale, /stopped/);
        await assert.rejects(client.post(hub + "?id=2", { content: handshake }), /retry/);
        const failed = await client.post(hub + "?id=2", { content: handshake });
        assert.equal(failed.statusCode, 503);
        assert.equal(probe.postSendCount, 1);
        assert.equal(probe.httpHandshakes.length, 0);
        await client.post(hub + "?id=2", { content: '{"protocol":"messagepack","version":1}\u001e' });
        await client.post(hub + "?id=2", { content: new ArrayBuffer(1) });
        assert.deepEqual(probe.httpHandshakes, [{ protocol: "messagepack", hubVersion: 1 }]);
        assert.equal(probe.postSendCount, 3);
    });

    test("malformed first sends fail instead of being skipped or accepted as HTTP handshakes", async t => {
        t.mock.method(DefaultHttpClient.prototype, "send", async (request: HttpRequest) =>
            request.url?.endsWith("/negotiate") ? negotiation("token") : ok);
        for (const content of [close, '{"protocol":"json"}\u001e', '{"protocol":1,"version":1}\u001e',
            '{"protocol":"json","version":"1"}\u001e', handshake.slice(0, -1), new ArrayBuffer(1)]) {
            const probe = new TransportProbe();
            const client = probe.createHttpClient();
            await client.post(hub + "/negotiate");
            await assert.rejects(client.post(hub + "?id=token", { content }), /HTTP Hub handshake/);
            assert.deepEqual(probe.httpHandshakes, []);
        }
    });
}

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
