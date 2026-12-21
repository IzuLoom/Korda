import * as crypto from "crypto";
import * as fs from "fs";
import * as path from "path";
import { ObservationRecord } from "./types";

export function sha256Hex(input: string | Buffer | Uint8Array): string {
    return crypto.createHash("sha256").update(input).digest("hex");
}

export function canonicalizeValue(value: unknown): unknown {
    if (value === null || typeof value !== "object") {
        return value;
    }
    if (Array.isArray(value)) {
        return value.map(canonicalizeValue);
    }
    const obj = value as Record<string, unknown>;
    const sorted: Record<string, unknown> = {};
    const keys = Object.keys(obj).sort((a, b) => Buffer.compare(Buffer.from(a, "utf8"), Buffer.from(b, "utf8")));
    for (const key of keys) {
        sorted[key] = canonicalizeValue(obj[key]);
    }
    return sorted;
}

export function payloadDigest(value: unknown): string {
    if (Buffer.isBuffer(value) || value instanceof Uint8Array) {
        return sha256Hex(value);
    }
    return sha256Hex(JSON.stringify(canonicalizeValue(value)));
}

export function redactSecrets(raw: string): string {
    return raw
        .replace(/([?&](?:access_token|id|token|code)=)[^&\s"'`]+/gi, "$1<redacted>")
        .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]+/gi, "$1<redacted>")
        .replace(/(X-(?:Lab|Relay)-Control-Token\s*:\s*)[^\r\n]+/gi, "$1<redacted>");
}

export function classifyError(err: unknown): string {
    if (err === null || err === undefined) {
        return "UnknownError";
    }
    if (err instanceof Error) {
        const msg = err.message || "";
        if (msg.includes("401") || /unauthorized/i.test(msg)) {
            return "Http401Unauthorized";
        }
        if (msg.includes("403") || /forbidden|user_changed|permission_change_rejected/i.test(msg)) {
            return "Http403Forbidden";
        }
        if (msg.includes("404") || /not found/i.test(msg)) {
            return "Http404NotFound";
        }
        if (/hubexception|unexpected error occurred on the server|test-denied|failed to invoke/i.test(msg)) {
            return "HubException";
        }
        if (/timeout|timed out/i.test(msg)) {
            return "TimeoutError";
        }
        if (/cancel/i.test(msg)) {
            return "CanceledError";
        }
        if (/transfer format|server-sent events|cannot use|unsupported|skipNegotiation/i.test(msg)) {
            return "TransportConfigurationError";
        }
        return err.name || "Error";
    }
    return typeof err;
}

export class AliasRegistry {
    private readonly connectionAliases = new Map<string, string>();
    private readonly invocationAliases = new Map<string, string>();
    private nextConnection = 1;
    private nextInvocation = 1;

    public connectionAlias(connectionId: string | null | undefined): string | null {
        if (!connectionId) {
            return null;
        }
        let alias = this.connectionAliases.get(connectionId);
        if (!alias) {
            alias = `c${this.nextConnection++}`;
            this.connectionAliases.set(connectionId, alias);
        }
        return alias;
    }

    public invocationAlias(direction: string, invocationId: string | null | undefined): string | null {
        if (!invocationId) {
            return null;
        }
        const key = `${direction}:${invocationId}`;
        let alias = this.invocationAliases.get(key);
        if (!alias) {
            alias = `${direction === "server_to_client" ? "s" : "i"}${this.nextInvocation++}`;
            this.invocationAliases.set(key, alias);
        }
        return alias;
    }
}

export class ObservationWriter {
    private readonly outputPath?: string;
    private readonly fd?: number;
    private readonly hash = crypto.createHash("sha256");
    private readonly startHr: bigint = process.hrtime.bigint();
    private readonly runId: string;
    private readonly attempt: string;
    private readonly profile: string;
    private readonly processRole: string;
    private count = 0;

    constructor(opts: {
        outputPath?: string;
        runId: string;
        attempt: string;
        profile: string;
        processRole?: string;
    }) {
        this.outputPath = opts.outputPath;
        this.runId = opts.runId;
        this.attempt = opts.attempt;
        this.profile = opts.profile;
        this.processRole = opts.processRole ?? "ts-driver";
        if (this.outputPath) {
            fs.mkdirSync(path.dirname(path.resolve(this.outputPath)), { recursive: true });
            this.fd = fs.openSync(this.outputPath, "w", 0o600);
        }
    }

    public elapsedNanos(): number {
        const diff = process.hrtime.bigint() - this.startHr;
        return Number(diff > BigInt(Number.MAX_SAFE_INTEGER) ? BigInt(Number.MAX_SAFE_INTEGER) : diff);
    }

    public emit(partial: {
        case: string;
        variant: string;
        source?: string;
        step: string;
        transport?: string | null;
        encoding?: string | null;
        hubVersion?: number | null;
        direction?: string | null;
        connectionAlias?: string | null;
        invocationAlias?: string | null;
        event: string;
        ordinal?: number | null;
        payloadDigest?: string | null;
        frameLength?: number | null;
        splitOffset?: number | null;
        faultPhase?: string | null;
        outcome: string;
        errorClass?: string | null;
        dispatchCount?: number | null;
        cancelled?: boolean | null;
        resourceDelta?: number | null;
        elapsedNanos?: number;
    }): ObservationRecord {
        const record: ObservationRecord = {
            runId: this.runId,
            attempt: this.attempt,
            case: partial.case,
            variant: partial.variant,
            source: partial.source ?? "ts-driver",
            step: partial.step,
            processRole: this.processRole,
            profile: this.profile,
            transport: partial.transport ?? null,
            encoding: partial.encoding ?? null,
            hubVersion: partial.hubVersion ?? null,
            direction: partial.direction ?? null,
            connectionAlias: partial.connectionAlias ?? null,
            invocationAlias: partial.invocationAlias ?? null,
            event: partial.event,
            ordinal: partial.ordinal ?? null,
            payloadDigest: partial.payloadDigest ?? null,
            frameLength: partial.frameLength ?? null,
            splitOffset: partial.splitOffset ?? null,
            faultPhase: partial.faultPhase ?? null,
            outcome: partial.outcome,
            errorClass: partial.errorClass ?? null,
            dispatchCount: partial.dispatchCount ?? null,
            cancelled: partial.cancelled ?? null,
            resourceDelta: partial.resourceDelta ?? null,
            elapsedNanos: partial.elapsedNanos ?? this.elapsedNanos(),
        };
        const line = JSON.stringify(record) + "\n";
        this.hash.update(line, "utf8");
        this.count += 1;
        if (this.fd !== undefined) {
            fs.writeSync(this.fd, line, undefined, "utf8");
        } else {
            process.stdout.write(line);
        }
        return record;
    }

    public getRecordCount(): number {
        return this.count;
    }

    public closeAndDigest(): string {
        if (this.fd !== undefined) {
            fs.closeSync(this.fd);
        }
        return this.hash.digest("hex");
    }
}
