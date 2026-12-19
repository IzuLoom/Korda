import * as fs from "fs";
import * as http from "http";
import * as https from "https";
import { HostChallengeResponse } from "./types";

export interface TokenMintRequest {
    sub: string;
    tenant?: string;
    scopes?: string[];
    lifetimeSeconds?: number;
    expiresAtUnix?: number;
    tokenId?: string;
}

export interface TokenMintResponse {
    token: string;
    sub: string;
    tenant?: string;
    scopes?: string[];
    exp?: number;
    tokenId?: string;
}

export interface LabObservationsResponse {
    counted?: Record<string, number>;
    events?: Array<Record<string, unknown>>;
    activeConnections?: number;
    authRefreshes?: number;
}

export interface RelayRuleRequest {
    id?: string;
    required?: boolean;
    expectedHits?: number;
    maxHits?: number;
    afterMatches?: number;
    direction?: "client_to_server" | "server_to_client" | "any";
    epoch?: number;
    wsEpoch?: number;
    httpMethod?: string;
    pathContains?: string;
    isWebSocketUpgrade?: boolean;
    messageType?: number;
    target?: string;
    invocationId?: string;
    sequenceId?: number;
    action:
        | "reject_ws_upgrade"
        | "fail_http"
        | "cut_http"
        | "hold_http"
        | "hold_frame"
        | "hold_ack"
        | "hold_completion"
        | "drop_frame"
        | "duplicate_frame"
        | "corrupt_frame"
        | "fragment_bytes"
        | "coalesce_frames"
        | "half_close"
        | "cut_before_frame"
        | "cut_after_frame";
    httpStatus?: number;
    barrierName?: string;
    corruptMode?: "flip_byte" | "truncate" | "bad_json" | "bad_varint" | "custom_hex";
    corruptHex?: string;
    chunkSizes?: number[];
    sliceSize?: number;
    coalesceCount?: number;
}

export interface RelayVerifyResult {
    ok: boolean;
    missedRules?: Array<Record<string, unknown>>;
    rules?: Array<Record<string, unknown>>;
}

export function readSecretFile(filePath?: string): string | undefined {
    if (!filePath) {
        return undefined;
    }
    const content = fs.readFileSync(filePath, "utf8").trim();
    if (!content) {
        throw new Error(`Secret file is empty: ${filePath}`);
    }
    return content;
}

async function httpJsonRequest<T>(
    baseUrl: string,
    method: string,
    routePath: string,
    headers: Record<string, string>,
    body?: unknown,
    caPem?: Buffer,
    timeoutMs = 15000
): Promise<{ status: number; data: T }> {
    const url = new URL(routePath, baseUrl.endsWith("/") ? baseUrl : `${baseUrl}/`);
    const payload = body === undefined ? undefined : Buffer.from(JSON.stringify(body), "utf8");
    const reqHeaders: Record<string, string> = {
        Accept: "application/json",
        ...headers,
    };
    if (payload !== undefined) {
        reqHeaders["Content-Type"] = "application/json";
        reqHeaders["Content-Length"] = String(payload.byteLength);
    }

    return new Promise((resolve, reject) => {
        const isHttps = url.protocol === "https:";
        const reqOpts: https.RequestOptions = {
            protocol: url.protocol,
            hostname: url.hostname,
            port: url.port,
            path: `${url.pathname}${url.search}`,
            method,
            headers: reqHeaders,
            timeout: timeoutMs,
            rejectUnauthorized: true,
            ...(isHttps && caPem ? { ca: caPem } : {}),
        };
        const transport = isHttps ? https : http;
        const req = transport.request(reqOpts, (res) => {
            const chunks: Buffer[] = [];
            res.on("data", (chunk: Buffer) => chunks.push(chunk));
            res.on("end", () => {
                const text = Buffer.concat(chunks).toString("utf8");
                let parsed: unknown = {};
                if (text.trim().length > 0) {
                    try {
                        parsed = JSON.parse(text);
                    } catch {
                        parsed = { raw: text };
                    }
                }
                resolve({ status: res.statusCode ?? 0, data: parsed as T });
            });
        });
        req.on("timeout", () => {
            req.destroy(new Error(`Control HTTP timeout on ${method} ${routePath}`));
        });
        req.on("error", reject);
        if (payload !== undefined) {
            req.write(payload);
        }
        req.end();
    });
}

export class ReferenceHostControl {
    private readonly baseUrl: string;
    private readonly controlToken?: string;
    private readonly caPem?: Buffer;

    constructor(baseUrl: string, controlToken?: string, caCertPath?: string) {
        this.baseUrl = baseUrl;
        this.controlToken = controlToken;
        this.caPem = caCertPath ? fs.readFileSync(caCertPath) : undefined;
    }

    private headers(): Record<string, string> {
        return this.controlToken ? { "X-Lab-Control-Token": this.controlToken } : {};
    }

    public async getChallenge(): Promise<HostChallengeResponse> {
        const res = await httpJsonRequest<HostChallengeResponse>(
            this.baseUrl,
            "GET",
            "/__lab/challenge",
            this.headers(),
            undefined,
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`GET /__lab/challenge failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async mintToken(req: TokenMintRequest): Promise<TokenMintResponse> {
        const res = await httpJsonRequest<TokenMintResponse>(
            this.baseUrl,
            "POST",
            "/__lab/tokens",
            this.headers(),
            req,
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`POST /__lab/tokens failed with HTTP ${res.status}`);
        }
        if (!res.data.token) {
            throw new Error("POST /__lab/tokens returned empty token");
        }
        return res.data;
    }

    public async revokeToken(req: { tokenId?: string; sub?: string; tenant?: string }): Promise<void> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__lab/tokens/revoke",
            this.headers(),
            req,
            this.caPem
        );
        if (res.status < 200 || res.status >= 300) {
            throw new Error(`POST /__lab/tokens/revoke failed with HTTP ${res.status}`);
        }
    }

    public async setPolicy(policy: Record<string, unknown>): Promise<void> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__lab/policy",
            this.headers(),
            policy,
            this.caPem
        );
        if (res.status < 200 || res.status >= 300) {
            throw new Error(`POST /__lab/policy failed with HTTP ${res.status}`);
        }
    }

    public async barrier(req: {
        action: "arm" | "wait" | "release" | "reset";
        name?: string;
        count?: number;
        timeoutMs?: number;
    }): Promise<Record<string, unknown>> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__lab/barrier",
            this.headers(),
            req,
            this.caPem,
            (req.timeoutMs ?? 15000) + 5000
        );
        if (res.status !== 200 || res.data.ok !== true || res.data.action !== req.action ||
            (req.name !== undefined && res.data.name !== req.name) ||
            (req.action === "wait" && res.data.arrived !== true)) {
            throw new Error(`POST /__lab/barrier (${req.action} ${req.name ?? ""}) failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async getObservations(): Promise<LabObservationsResponse> {
        const res = await httpJsonRequest<LabObservationsResponse>(
            this.baseUrl,
            "GET",
            "/__lab/observations",
            this.headers(),
            undefined,
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`GET /__lab/observations failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async resetObservations(): Promise<void> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__lab/observations/reset",
            this.headers(),
            {},
            this.caPem
        );
        if (res.status < 200 || res.status >= 300) {
            throw new Error(`POST /__lab/observations/reset failed with HTTP ${res.status}`);
        }
    }
}

export class RelayControl {
    private readonly baseUrl: string;
    private readonly controlToken?: string;
    private readonly caPem?: Buffer;

    constructor(baseUrl: string, controlToken?: string, caCertPath?: string) {
        this.baseUrl = baseUrl;
        this.controlToken = controlToken;
        this.caPem = caCertPath ? fs.readFileSync(caCertPath) : undefined;
    }

    private headers(): Record<string, string> {
        return this.controlToken ? { "X-Relay-Control-Token": this.controlToken } : {};
    }

    public async status(): Promise<Record<string, unknown>> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "GET",
            "/__relay/status",
            this.headers(),
            undefined,
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`GET /__relay/status failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async reset(): Promise<void> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__relay/reset",
            this.headers(),
            {},
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`POST /__relay/reset failed with HTTP ${res.status}`);
        }
    }

    public async addRule(rule: RelayRuleRequest): Promise<string> {
        const res = await httpJsonRequest<{ ok: boolean; id: string }>(
            this.baseUrl,
            "POST",
            "/__relay/rules",
            this.headers(),
            rule,
            this.caPem
        );
        if (res.status !== 200 || !res.data.ok) {
            throw new Error(`POST /__relay/rules failed with HTTP ${res.status}`);
        }
        return res.data.id;
    }

    public async waitBarrier(barrierName: string, timeoutMs = 15000): Promise<Record<string, unknown>> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__relay/barriers/wait",
            this.headers(),
            { barrierName, timeoutMs },
            this.caPem,
            timeoutMs + 5000
        );
        if (res.status !== 200 || res.data.ok !== true || res.data.reached !== true ||
            res.data.barrierName !== barrierName || typeof res.data.count !== "number" || res.data.count < 1) {
            throw new Error(`Relay barrier '${barrierName}' wait failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async releaseBarrier(
        barrierName: string,
        action: "forward" | "drop" | "cut" = "forward"
    ): Promise<Record<string, unknown>> {
        const res = await httpJsonRequest<Record<string, unknown>>(
            this.baseUrl,
            "POST",
            "/__relay/barriers/release",
            this.headers(),
            { barrierName, action },
            this.caPem
        );
        if (res.status !== 200 || res.data.ok !== true || res.data.barrierName !== barrierName ||
            typeof res.data.releasedCount !== "number" || res.data.releasedCount < 1) {
            throw new Error(`Relay barrier '${barrierName}' release failed with HTTP ${res.status}`);
        }
        return res.data;
    }

    public async cutConnections(req: {
        epoch?: number;
        wsEpoch?: number;
        mode?: "reset" | "half_close";
        direction?: "both" | "client" | "upstream";
    }): Promise<number> {
        const res = await httpJsonRequest<{ ok: boolean; affectedCount: number }>(
            this.baseUrl,
            "POST",
            "/__relay/connections/cut",
            this.headers(),
            req,
            this.caPem
        );
        if (res.status !== 200 || !res.data.ok) {
            throw new Error(`POST /__relay/connections/cut failed with HTTP ${res.status}`);
        }
        return res.data.affectedCount;
    }

    public async verifyRules(): Promise<RelayVerifyResult> {
        const res = await httpJsonRequest<RelayVerifyResult>(
            this.baseUrl,
            "POST",
            "/__relay/verify",
            this.headers(),
            {},
            this.caPem
        );
        if ((res.status === 200 && res.data.ok === true) || (res.status === 409 && res.data.ok === false)) {
            return res.data;
        }
        throw new Error(`Unexpected relay verification response (HTTP ${res.status})`);
    }

    public async getEvents(): Promise<Array<Record<string, unknown>>> {
        const res = await httpJsonRequest<{ events?: Array<Record<string, unknown>> }>(
            this.baseUrl,
            "GET",
            "/__relay/events",
            this.headers(),
            undefined,
            this.caPem
        );
        if (res.status !== 200) {
            throw new Error(`GET /__relay/events failed with HTTP ${res.status}`);
        }
        return res.data.events ?? [];
    }
}
