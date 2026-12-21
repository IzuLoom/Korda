import * as childProcess from "child_process";
import * as crypto from "crypto";
import * as path from "path";
import { validateLoopbackUri, verifyPreConnectionIntegrity } from "./integrity";
import { readSecretFile, ReferenceHostControl, RelayControl } from "./labControl";
import { AliasRegistry, ObservationWriter, redactSecrets } from "./observation";
import { runRequestedScenarios } from "./scenarios";
import { DriverOptions, ProtocolName, SuiteMode, TransportMode } from "./types";

function parseServerUrls(raw: string): { httpsUrl?: string; httpUrl?: string; primary: string } {
    const parts = raw
        .split(";")
        .map((s) => s.trim())
        .filter((s) => s.length > 0);
    if (parts.length === 0) {
        throw new Error("Empty SERVER_URL / --base-url");
    }
    let httpsUrl: string | undefined;
    let httpUrl: string | undefined;
    for (const part of parts) {
        const u = validateLoopbackUri(part);
        if (u.protocol === "https:" && !httpsUrl) {
            httpsUrl = part;
        } else if (u.protocol === "http:" && !httpUrl) {
            httpUrl = part;
        }
    }
    // Upstream SERVER_URL order: HTTPS then HTTP separated by semicolon
    return { httpsUrl, httpUrl, primary: httpsUrl ?? httpUrl ?? parts[0] };
}

function parseArgs(argv: string[]): DriverOptions {
    let baseUrl = "";
    let transport: TransportMode = "All";
    let protocol: ProtocolName = "all";
    let caseFilter: string | undefined;
    let suite: SuiteMode = "all";
    let controlUrl: string | undefined;
    let controlTokenFile: string | undefined;
    let controlToken: string | undefined;
    let relayControlUrl: string | undefined;
    let relayControlTokenFile: string | undefined;
    let relayControlToken: string | undefined;
    let tokenFile: string | undefined;
    let caCert: string | undefined;
    let vectorsDir: string | undefined;
    let expectedVectorsDigest: string | undefined;
    let expectedRole: string | undefined;
    let expectedPid: number | undefined;
    let expectedChallenge: string | undefined;
    let expectedRunNonce: string | undefined;
    let expectedProfile: string | undefined;
    let runId: string = crypto.randomUUID();
    let attempt: string = crypto.randomUUID();
    let profile = "ts-node";
    let seed = 114514;
    let output: string | undefined;
    let metadataOnly = false;

    for (let i = 0; i < argv.length; i++) {
        const arg = argv[i];
        const next = (): string => {
            if (i + 1 >= argv.length) {
                throw new Error(`Missing value for ${arg}`);
            }
            return argv[++i];
        };
        switch (arg) {
            case "--base-url":
                baseUrl = next();
                break;
            case "--transport":
                transport = next() as TransportMode;
                break;
            case "--protocol":
                protocol = next().toLowerCase() as ProtocolName;
                break;
            case "--case":
                caseFilter = next();
                break;
            case "--suite":
                suite = next().toLowerCase() as SuiteMode;
                break;
            case "--control-url":
                controlUrl = next();
                break;
            case "--control-token-file":
                controlTokenFile = next();
                break;
            case "--control-token":
                controlToken = next();
                break;
            case "--relay-control-url":
                relayControlUrl = next();
                break;
            case "--relay-control-token-file":
                relayControlTokenFile = next();
                break;
            case "--relay-control-token":
                relayControlToken = next();
                break;
            case "--token-file":
                tokenFile = next();
                break;
            case "--ca-cert":
                caCert = next();
                break;
            case "--vectors-dir":
                vectorsDir = next();
                break;
            case "--expected-vectors-digest":
                expectedVectorsDigest = next();
                break;
            case "--expected-role":
                expectedRole = next();
                break;
            case "--expected-pid":
                expectedPid = Number(next());
                break;
            case "--expected-challenge":
                expectedChallenge = next();
                break;
            case "--expected-run-nonce":
                expectedRunNonce = next();
                break;
            case "--expected-profile":
                expectedProfile = next();
                break;
            case "--run-id":
                runId = next();
                break;
            case "--attempt":
                attempt = next();
                break;
            case "--profile":
                profile = next();
                break;
            case "--seed":
                seed = Number(next());
                break;
            case "--output":
                output = next();
                break;
            case "--metadata":
                metadataOnly = true;
                break;
            default:
                throw new Error(`Unknown CLI argument: ${arg}`);
        }
    }

    if (!baseUrl && process.env.SERVER_URL) {
        baseUrl = process.env.SERVER_URL;
    }

    if (!["All", "WebSockets", "LongPolling", "ServerSentEvents"].includes(transport)) {
        throw new Error("Unsupported --transport");
    }
    if (!["all", "json", "messagepack"].includes(protocol)) {
        throw new Error("Unsupported --protocol");
    }
    if (!["all", "interop", "negative-controls"].includes(suite)) {
        throw new Error("Unsupported --suite");
    }
    if (controlUrl !== undefined) validateLoopbackUri(controlUrl);
    if (relayControlUrl !== undefined) validateLoopbackUri(relayControlUrl);
    if (expectedVectorsDigest !== undefined && !vectorsDir) {
        throw new Error("--expected-vectors-digest requires --vectors-dir");
    }
    let primary = "";
    let httpsBaseUrl: string | undefined;
    let httpBaseUrl: string | undefined;
    if (!metadataOnly) {
        if (!baseUrl) {
            throw new Error("Missing --base-url or SERVER_URL environment variable");
        }
        const parsed = parseServerUrls(baseUrl);
        primary = parsed.primary;
        httpsBaseUrl = parsed.httpsUrl;
        httpBaseUrl = parsed.httpUrl;
        const complete = !caseFilter || caseFilter.toLowerCase() === "all";
        const controls = suite === "negative-controls" || (suite === "all" && caseFilter?.toUpperCase() === "SR-I12");
        if (complete || controls || caseFilter?.toUpperCase() === "SR-I11") {
            if (!relayControlUrl || !controlUrl) {
                throw new Error("Complete suites and SR-I12 require --relay-control-url and --control-url");
            }
            if (expectedPid === undefined || !expectedChallenge) {
                throw new Error("Complete suites and SR-I12 require --expected-pid and --expected-challenge");
            }
        }
    }

    return {
        baseUrl: primary,
        httpsBaseUrl,
        httpBaseUrl,
        transport,
        protocol,
        caseFilter,
        suite,
        controlUrl,
        controlTokenFile,
        controlToken,
        relayControlUrl,
        relayControlTokenFile,
        relayControlToken,
        tokenFile,
        caCert,
        vectorsDir,
        expectedVectorsDigest,
        expectedRole,
        expectedPid,
        expectedChallenge,
        expectedRunNonce,
        expectedProfile,
        runId,
        attempt,
        profile,
        seed,
        output,
        metadataOnly,
    };
}

async function main(): Promise<void> {
    const argv = process.argv.slice(2);
    const options = parseArgs(argv);

    // If --ca-cert is provided and Node did not start with NODE_EXTRA_CA_CERTS pointing to it,
    // re-exec once so Node's native OpenSSL root store trusts the private test CA across fetch, ws, and EventSource.
    if (options.caCert && !process.env.KORDA_TS_CA_REEXEC) {
        const resolvedCa = path.resolve(options.caCert);
        if (process.env.NODE_EXTRA_CA_CERTS !== resolvedCa) {
            const res = childProcess.spawnSync(process.execPath, [process.argv[1], ...argv], {
                stdio: "inherit",
                env: {
                    ...process.env,
                    NODE_EXTRA_CA_CERTS: resolvedCa,
                    KORDA_TS_CA_REEXEC: "1",
                },
            });
            process.exit(res.status ?? 1);
        }
    }

    const controlSecret = options.controlToken ?? readSecretFile(options.controlTokenFile);
    const relaySecret = options.relayControlToken ?? readSecretFile(options.relayControlTokenFile);
    const staticToken = readSecretFile(options.tokenFile);

    const hostControl = options.controlUrl
        ? new ReferenceHostControl(options.controlUrl, controlSecret, options.caCert)
        : undefined;
    const relayControl = options.relayControlUrl
        ? new RelayControl(options.relayControlUrl, relaySecret, options.caCert)
        : undefined;

    const integrity = await verifyPreConnectionIntegrity(options, hostControl, relayControl);
    if (options.metadataOnly) {
        process.stdout.write(JSON.stringify(integrity, null, 2) + "\n");
        return;
    }

    const writer = new ObservationWriter({
        outputPath: options.output,
        runId: options.runId,
        attempt: options.attempt,
        profile: options.profile,
        processRole: "ts-driver",
    });

    writer.emit({
        case: "SR-I01",
        variant: "pre-connection-integrity",
        step: "integrity-check",
        event: "integrity_verified",
        outcome: "pass",
        payloadDigest: integrity.packageLockSha256,
    });

    const outcomes = await runRequestedScenarios({
        options,
        writer,
        aliases: new AliasRegistry(),
        hostControl,
        relayControl,
        staticToken,
    });

    const outputDigest = writer.closeAndDigest();
    const baseline = outcomes.filter((o) => !o.negativeControl);
    const negControls = outcomes.filter((o) => o.negativeControl);
    const passed = outcomes.filter((o) => o.passed).length;
    const failed = outcomes.length - passed;

    const summary = {
        runId: options.runId,
        attempt: options.attempt,
        seed: options.seed,
        profile: options.profile,
        integrity,
        observationCount: writer.getRecordCount(),
        observationSha256: outputDigest,
        totalCases: outcomes.length,
        passedCases: passed,
        failedCases: failed,
        baselinePassed: baseline.filter((o) => o.passed).length,
        baselineTotal: baseline.length,
        negativeControlsPassed: negControls.filter((o) => o.passed).length,
        negativeControlsTotal: negControls.length,
        failures: outcomes.filter((o) => !o.passed).map((o) => ({
            caseId: o.caseId,
            variant: o.variant,
            error: redactSecrets(o.error ?? "unknown"),
        })),
    };

    process.stderr.write(JSON.stringify(summary) + "\n");
    if (failed > 0 || outcomes.length === 0) {
        process.exit(1);
    }
}

main().catch((err) => {
    const msg = err instanceof Error ? err.stack || err.message : String(err);
    process.stderr.write(`FATAL: ${redactSecrets(msg)}\n`);
    process.exit(1);
});
