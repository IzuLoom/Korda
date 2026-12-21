import * as crypto from "crypto";
import * as fs from "fs";
import * as path from "path";
import { DriverOptions, HostChallengeResponse, IntegrityReport } from "./types";
import { sha256Hex } from "./observation";
import { ReferenceHostControl, RelayControl } from "./labControl";

const EXPECTED_NODE_VERSION = "24.23.0";
const EXPECTED_SIGNALR_VERSION = "11.0.0";
const EXPECTED_MSGPACK_VERSION = "11.0.0";
const CHALLENGE_HEX_RE = /^[0-9a-f]{32}$/;

function assertNoSymlink(filePath: string): void {
    const stat = fs.lstatSync(filePath);
    if (stat.isSymbolicLink()) {
        throw new Error(`Symbolic link forbidden in integrity check: ${filePath}`);
    }
}

function collectRegularFiles(rootDir: string, currentDir: string, out: string[]): void {
    const entries = fs.readdirSync(currentDir, { withFileTypes: true });
    for (const entry of entries) {
        const full = path.join(currentDir, entry.name);
        const stat = fs.lstatSync(full);
        if (stat.isSymbolicLink()) {
            throw new Error(`Symbolic link forbidden under vectors directory: ${full}`);
        }
        if (stat.isDirectory()) {
            collectRegularFiles(rootDir, full, out);
        } else if (stat.isFile()) {
            const rel = path.relative(rootDir, full).split(path.sep).join("/");
            out.push(rel);
        }
    }
}

export function computeVectorsDigest(vectorsDir: string): { digest: string; caseCount: number } {
    const resolved = path.resolve(vectorsDir);
    if (!fs.existsSync(resolved)) {
        throw new Error(`Vectors directory does not exist: ${resolved}`);
    }
    assertNoSymlink(resolved);
    const relPaths: string[] = [];
    collectRegularFiles(resolved, resolved, relPaths);
    if (relPaths.length === 0) {
        throw new Error(`Vectors directory is empty: ${resolved}`);
    }
    relPaths.sort((a, b) => Buffer.compare(Buffer.from(a, "utf8"), Buffer.from(b, "utf8")));

    const manifestChunks: Buffer[] = [];
    let caseCount = 0;
    for (const rel of relPaths) {
        const full = path.join(resolved, ...rel.split("/"));
        const bytes = fs.readFileSync(full);
        const fileHash = sha256Hex(bytes);
        manifestChunks.push(Buffer.from(`${fileHash} tests/signalr/vectors/${rel}\n`, "utf8"));
        if (rel.endsWith(".jsonl")) {
            const lines = bytes.toString("utf8").split("\n").filter((l) => l.trim().length > 0);
            caseCount += lines.length;
        } else if (rel.endsWith("inventory.json") || rel.endsWith("manifest.json")) {
            const parsed = JSON.parse(bytes.toString("utf8")) as Record<string, unknown>;
            if (Array.isArray(parsed.cases)) {
                caseCount = Math.max(caseCount, parsed.cases.length);
            } else if (typeof parsed.caseCount === "number") {
                caseCount = Math.max(caseCount, parsed.caseCount);
            }
        }
    }
    const digest = crypto.createHash("sha256").update(Buffer.concat(manifestChunks)).digest("hex");
    return { digest, caseCount };
}

export function validateLoopbackUri(rawUrl: string): URL {
    let parsed: URL;
    try {
        parsed = new URL(rawUrl);
    } catch {
        throw new Error("Malformed target URI");
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
        throw new Error(`Target URI must use http or https, got ${parsed.protocol}`);
    }
    if (parsed.username || parsed.password || parsed.search || parsed.hash) {
        throw new Error("Target base URI cannot carry credentials, query string, or fragment");
    }
    const host = parsed.hostname;
    if (host !== "127.0.0.1" && host !== "localhost" && host !== "::1" && host !== "[::1]") {
        throw new Error(`Target URI must bind strictly to loopback, got ${host}`);
    }
    return parsed;
}

export function verifyHostChallenge(
    actual: HostChallengeResponse,
    expected: {
        role?: string;
        pid?: number;
        challenge?: string;
        runNonce?: string;
        profile?: string;
    }
): void {
    if (!actual.runNonce || actual.runNonce.trim().length === 0) {
        throw new Error("Host challenge response missing runNonce");
    }
    if (!Number.isInteger(actual.pid) || actual.pid <= 0) {
        throw new Error(`Host challenge response invalid pid: ${actual.pid}`);
    }
    if (!actual.role || actual.role.trim().length === 0) {
        throw new Error("Host challenge response missing role");
    }
    if (!actual.profile || actual.profile.trim().length === 0) {
        throw new Error("Host challenge response missing profile");
    }
    if (!CHALLENGE_HEX_RE.test(actual.challenge)) {
        throw new Error("Host challenge response invalid 128-bit challenge format");
    }
    validateLoopbackUri(actual.uri);

    if (expected.runNonce !== undefined && actual.runNonce !== expected.runNonce) {
        throw new Error(`Substituted host detected: runNonce mismatch`);
    }
    if (expected.pid !== undefined && actual.pid !== expected.pid) {
        throw new Error(`Substituted host detected: PID mismatch (expected ${expected.pid}, got ${actual.pid})`);
    }
    if (expected.role !== undefined && actual.role !== expected.role) {
        throw new Error(`Substituted host detected: role mismatch (expected '${expected.role}', got '${actual.role}')`);
    }
    if (expected.profile !== undefined && actual.profile !== expected.profile) {
        throw new Error(`Substituted host detected: profile mismatch (expected '${expected.profile}', got '${actual.profile}')`);
    }
    if (expected.challenge !== undefined && actual.challenge !== expected.challenge) {
        throw new Error("Substituted host detected: 128-bit challenge mismatch");
    }
}

export async function verifyPreConnectionIntegrity(
    options: DriverOptions,
    hostControl?: ReferenceHostControl,
    relayControl?: RelayControl
): Promise<IntegrityReport> {
    if (process.versions.node !== EXPECTED_NODE_VERSION) {
        throw new Error(
            `Node runtime mismatch: SR-LAB requires exact ${EXPECTED_NODE_VERSION}, got ${process.versions.node}`
        );
    }
    if (process.env.NODE_TLS_REJECT_UNAUTHORIZED === "0") {
        throw new Error("TLS verification disabled via NODE_TLS_REJECT_UNAUTHORIZED=0; failing closed per SR-LAB");
    }

    const projectRoot = path.resolve(__dirname, "..");
    const packageJsonPath = path.join(projectRoot, "package.json");
    const packageLockPath = path.join(projectRoot, "package-lock.json");
    assertNoSymlink(packageJsonPath);
    assertNoSymlink(packageLockPath);

    const pkgLockBytes = fs.readFileSync(packageLockPath);
    const packageLockSha256 = sha256Hex(pkgLockBytes);
    const pkgLock = JSON.parse(pkgLockBytes.toString("utf8")) as {
        packages?: Record<string, { version?: string; integrity?: string }>;
    };
    const lockPackages = pkgLock.packages ?? {};
    const lockSignalR = lockPackages["node_modules/@microsoft/signalr"];
    const lockMsgPack = lockPackages["node_modules/@microsoft/signalr-protocol-msgpack"];
    if (!lockSignalR || lockSignalR.version !== EXPECTED_SIGNALR_VERSION || !lockSignalR.integrity) {
        throw new Error(
            `package-lock.json must lock @microsoft/signalr@${EXPECTED_SIGNALR_VERSION} with integrity`
        );
    }
    if (!lockMsgPack || lockMsgPack.version !== EXPECTED_MSGPACK_VERSION || !lockMsgPack.integrity) {
        throw new Error(
            `package-lock.json must lock @microsoft/signalr-protocol-msgpack@${EXPECTED_MSGPACK_VERSION} with integrity`
        );
    }

    const signalrPkgPath = require.resolve("@microsoft/signalr/package.json");
    const msgpackPkgPath = require.resolve("@microsoft/signalr-protocol-msgpack/package.json");
    const signalrPkg = JSON.parse(fs.readFileSync(signalrPkgPath, "utf8")) as { version: string };
    const msgpackPkg = JSON.parse(fs.readFileSync(msgpackPkgPath, "utf8")) as { version: string };
    if (signalrPkg.version !== EXPECTED_SIGNALR_VERSION) {
        throw new Error(
            `Loaded @microsoft/signalr version mismatch: expected ${EXPECTED_SIGNALR_VERSION}, got ${signalrPkg.version}`
        );
    }
    if (msgpackPkg.version !== EXPECTED_MSGPACK_VERSION) {
        throw new Error(
            `Loaded @microsoft/signalr-protocol-msgpack version mismatch: expected ${EXPECTED_MSGPACK_VERSION}, got ${msgpackPkg.version}`
        );
    }

    const signalrEntryPath = require.resolve("@microsoft/signalr");
    const msgpackEntryPath = require.resolve("@microsoft/signalr-protocol-msgpack");
    const signalrEntrySha256 = sha256Hex(fs.readFileSync(signalrEntryPath));
    const msgpackEntrySha256 = sha256Hex(fs.readFileSync(msgpackEntryPath));

    let vectorsDigest: string | undefined;
    let vectorCaseCount: number | undefined;
    if (options.vectorsDir) {
        const vec = computeVectorsDigest(options.vectorsDir);
        vectorsDigest = vec.digest;
        vectorCaseCount = vec.caseCount;
        if (options.expectedVectorsDigest !== undefined && vec.digest !== options.expectedVectorsDigest) {
            throw new Error(
                `Vectors digest mismatch: expected ${options.expectedVectorsDigest}, got ${vec.digest}`
            );
        }
    }

    let hostChallenge: HostChallengeResponse | undefined;
    if (hostControl) {
        hostChallenge = await hostControl.getChallenge();
        verifyHostChallenge(hostChallenge, {
            role: options.expectedRole,
            pid: options.expectedPid,
            challenge: options.expectedChallenge,
            runNonce: options.expectedRunNonce,
            profile: options.expectedProfile,
        });
        if (!options.metadataOnly) {
            let endpoint = validateLoopbackUri(options.baseUrl).href;
            if (relayControl) {
                const status = await relayControl.status();
                if (status.ok !== true || typeof status.relayUri !== "string" || typeof status.controlUri !== "string" ||
                    typeof status.upstreamUri !== "string" || validateLoopbackUri(status.relayUri).href !== endpoint ||
                    validateLoopbackUri(status.controlUri).href !== validateLoopbackUri(options.relayControlUrl!).href) {
                    throw new Error("Relay endpoint mismatch");
                }
                endpoint = validateLoopbackUri(status.upstreamUri).href;
            }
            const advertised = [hostChallenge.uri, hostChallenge.httpUri, hostChallenge.httpsUri];
            if (!advertised.some(uri => uri && validateLoopbackUri(uri).href === endpoint)) {
                throw new Error("Host challenge endpoint mismatch");
            }
        }
    } else if ([options.expectedRole, options.expectedPid, options.expectedChallenge,
        options.expectedRunNonce, options.expectedProfile].some(value => value !== undefined)) {
        throw new Error("Expected host challenge parameters require --control-url");
    }

    return {
        nodeVersion: process.versions.node,
        signalrVersion: signalrPkg.version,
        signalrIntegrity: lockSignalR.integrity,
        msgpackVersion: msgpackPkg.version,
        msgpackIntegrity: lockMsgPack.integrity,
        packageLockSha256,
        signalrEntrySha256,
        msgpackEntrySha256,
        vectorsDigest,
        vectorCaseCount,
        hostChallenge,
    };
}
