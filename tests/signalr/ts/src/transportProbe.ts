import {
    DefaultHttpClient,
    HttpClient,
    HttpRequest,
    HttpResponse,
    HttpTransportType,
    HubConnection,
    HubConnectionBuilder,
    HubMessage,
    IAuthenticationRefreshOptions,
    IHttpConnectionOptions,
    IHubProtocol,
    ILogger,
    JsonHubProtocol,
    LogLevel,
    MessageType,
    TransferFormat,
} from "@microsoft/signalr";
import { MessagePackHubProtocol } from "@microsoft/signalr-protocol-msgpack";
import { redactSecrets } from "./observation";

export interface NegotiateObservation {
    negotiateVersion: number;
    connectionId?: string;
    availableTransports: Array<{ transport: string; transferFormats: string[] }>;
    useStatefulReconnect?: boolean;
    tokenLifetimeSeconds?: number;
}

export interface WireFrameEvent {
    direction: "client_to_server" | "server_to_client";
    encoding: "json" | "messagepack";
    frameLength: number;
    messageType: MessageType;
    invocationId?: string;
    target?: string;
    rawText?: string;
    rawBytes?: Uint8Array;
}

/** Decode the first SSE or polling send without including its raw content in diagnostics. */
function readHttpHandshake(content: HttpRequest["content"]): { protocol: string; hubVersion: number } {
    if (typeof content !== "string" || !content.endsWith("\u001e")) {
        throw new Error("Missing HTTP Hub handshake");
    }
    let parsed: { protocol?: unknown; version?: unknown } | null;
    try {
        parsed = JSON.parse(content.slice(0, -1));
    } catch {
        throw new Error("Malformed HTTP Hub handshake");
    }
    if (!parsed || (parsed.protocol !== "json" && parsed.protocol !== "messagepack") ||
        (parsed.version !== 1 && parsed.version !== 2)) {
        throw new Error("Invalid HTTP Hub handshake protocol or version");
    }
    return { protocol: parsed.protocol, hubVersion: parsed.version };
}

export class TransportProbe {
    public negotiateCount = 0;
    public lastNegotiate?: NegotiateObservation;
    public observedTransport: string | null = null;
    public readonly httpHandshakes: Array<{ protocol: string; hubVersion: number }> = [];
    public observedTransferFormat: "Text" | "Binary" | null = null;
    public refreshRequests: Array<{ status: number }> = [];
    public lpGetCount = 0;
    public lpDeleteCount = 0;
    public postSendCount = 0;
    public inboundSequenceCount = 0;
    public outboundSequenceCount = 0;
    public inboundAckCount = 0;
    public outboundAckCount = 0;
    public frames: WireFrameEvent[] = [];
    public logs: string[] = [];

    public readonly logger: ILogger = {
        log: (level: LogLevel, message: string) => {
            const safe = redactSecrets(message);
            this.logs.push(`[${LogLevel[level]}] ${safe}`);
            if (/WebSocket connected/i.test(safe)) {
                this.observedTransport = "WebSockets";
            } else if (/SSE connected/i.test(safe)) {
                this.observedTransport = "ServerSentEvents";
            } else if (/LongPolling|sending data|Poll/i.test(safe) && !this.observedTransport) {
                if (this.lpGetCount > 0) {
                    this.observedTransport = "LongPolling";
                }
            }
        },
    };

    public createHttpClient(): HttpClient {
        const inner = new DefaultHttpClient(this.logger);
        const probe = this;
        // Keep the private transport ID out of observations. Only the first successful send owns a handshake.
        let pending: { id: string; sending: boolean } | undefined;
        return new (class ObservingHttpClient extends HttpClient {
            public override async send(request: HttpRequest): Promise<HttpResponse> {
                const method = (request.method ?? "GET").toUpperCase();
                const rawUrl = request.url ?? "";
                let pathname = "";
                let id: string | null = null;
                try {
                    const url = new URL(rawUrl);
                    pathname = url.pathname;
                    id = url.searchParams.get("id");
                } catch {
                    pathname = rawUrl;
                }

                if (method === "POST" && !pathname.endsWith("/negotiate") && !pathname.endsWith("/refresh")) {
                    // A stop POST can finish after the next negotiation. Bind the request before awaiting I/O.
                    const claim = pending && pending.id === id && !pending.sending ? pending : undefined;
                    const content = request.content;
                    if (claim) claim.sending = true;
                    try {
                        const response = await inner.send(request);
                        if (claim && response.statusCode >= 200 && response.statusCode < 300) {
                            probe.httpHandshakes.push(readHttpHandshake(content));
                            if (pending === claim) pending = undefined;
                        }
                        // Even a rejected HTTP status is a completed send for transport refusal controls.
                        probe.postSendCount += 1;
                        return response;
                    } finally {
                        // A failed request leaves only its own negotiation available for retry.
                        if (claim) claim.sending = false;
                    }
                }

                const response = await inner.send(request);

                if (method === "POST" && pathname.endsWith("/negotiate")) {
                    probe.negotiateCount += 1;
                    if (response.statusCode === 200 && typeof response.content === "string") {
                        try {
                            const parsed = JSON.parse(response.content) as Record<string, unknown>;
                            const token = parsed.negotiateVersion === 1 ? parsed.connectionToken : parsed.connectionId;
                            pending = typeof token === "string" && token.length > 0
                                ? { id: token, sending: false }
                                : undefined;
                            probe.lastNegotiate = {
                                negotiateVersion:
                                    typeof parsed.negotiateVersion === "number" ? parsed.negotiateVersion : 0,
                                connectionId:
                                    typeof parsed.connectionId === "string" ? parsed.connectionId : undefined,
                                availableTransports: Array.isArray(parsed.availableTransports)
                                    ? (parsed.availableTransports as Array<{
                                          transport: string;
                                          transferFormats: string[];
                                      }>)
                                    : [],
                                useStatefulReconnect:
                                    typeof parsed.useStatefulReconnect === "boolean"
                                        ? parsed.useStatefulReconnect
                                        : undefined,
                                tokenLifetimeSeconds:
                                    typeof parsed.tokenLifetimeSeconds === "number"
                                        ? parsed.tokenLifetimeSeconds
                                        : undefined,
                            };
                        } catch {
                            // Leave lastNegotiate undefined on malformed payload
                        }
                    }
                } else if (method === "POST" && pathname.endsWith("/refresh")) {
                    probe.refreshRequests.push({ status: response.statusCode });
                } else if (method === "DELETE") {
                    probe.lpDeleteCount += 1;
                    if (!probe.observedTransport) {
                        probe.observedTransport = "LongPolling";
                    }
                } else if (method === "GET") {
                    const accept = request.headers?.Accept ?? request.headers?.accept ?? "";
                    if (!accept.includes("text/event-stream")) {
                        probe.lpGetCount += 1;
                        if (!probe.observedTransport) {
                            probe.observedTransport = "LongPolling";
                        }
                    }
                }
                return response;
            }

            public override getCookieString(url: string): string {
                return inner.getCookieString(url);
            }
        })();
    }

    public createProtocol(encoding: "json" | "messagepack"): IHubProtocol {
        const inner: IHubProtocol =
            encoding === "messagepack" ? new MessagePackHubProtocol() : new JsonHubProtocol();
        const probe = this;
        return {
            get name(): string {
                return inner.name;
            },
            get version(): number {
                return inner.version;
            },
            get transferFormat(): TransferFormat {
                return inner.transferFormat;
            },
            parseMessages(input: string | ArrayBuffer, logger: ILogger): HubMessage[] {
                const isText = typeof input === "string";
                probe.observedTransferFormat = isText ? "Text" : "Binary";
                if (encoding === "json" && !isText) {
                    throw new Error("Protocol mismatch: expected Text transfer format for json protocol");
                }
                if (encoding === "messagepack" && isText) {
                    throw new Error("Protocol mismatch: expected Binary transfer format for messagepack protocol");
                }
                const bytes = isText
                    ? Buffer.from(input, "utf8")
                    : new Uint8Array(input instanceof ArrayBuffer ? input : input);
                const messages = inner.parseMessages(input, logger);
                for (const msg of messages) {
                    if (msg.type === MessageType.Sequence) {
                        probe.inboundSequenceCount += 1;
                    } else if (msg.type === MessageType.Ack) {
                        probe.inboundAckCount += 1;
                    }
                    probe.frames.push({
                        direction: "server_to_client",
                        encoding,
                        frameLength: bytes.byteLength,
                        messageType: msg.type,
                        invocationId: "invocationId" in msg ? msg.invocationId : undefined,
                        target: "target" in msg ? msg.target : undefined,
                        rawText: isText ? input : undefined,
                        rawBytes: isText ? undefined : new Uint8Array(bytes),
                    });
                }
                return messages;
            },
            writeMessage(message: HubMessage): string | ArrayBuffer {
                const out = inner.writeMessage(message);
                const isText = typeof out === "string";
                const frameLength = isText ? Buffer.byteLength(out, "utf8") : out.byteLength;
                if (message.type === MessageType.Sequence) {
                    probe.outboundSequenceCount += 1;
                } else if (message.type === MessageType.Ack) {
                    probe.outboundAckCount += 1;
                }
                probe.frames.push({
                    direction: "client_to_server",
                    encoding,
                    frameLength,
                    messageType: message.type,
                    invocationId: "invocationId" in message ? message.invocationId : undefined,
                    target: "target" in message ? message.target : undefined,
                    rawText: isText ? out : undefined,
                    rawBytes: isText ? undefined : new Uint8Array(out),
                });
                return out;
            },
        };
    }

    public assertEncoding(encoding: "json" | "messagepack"): void {
        const expected = encoding === "json" ? "Text" : "Binary";
        if (this.observedTransferFormat !== expected) {
            throw new Error(`Expected ${expected} for ${encoding}, observed ${this.observedTransferFormat}`);
        }
    }

    public assertTransportMatched(expectedTransport: string): void {
        if (expectedTransport === "Auto") {
            return;
        }
        const normalizedExpected =
            expectedTransport === "DirectWebSockets" ? "WebSockets" : expectedTransport;
        if (!this.observedTransport) {
            throw new Error(
                `Expected active transport '${normalizedExpected}', but no transport activation was observed`
            );
        }
        if (this.observedTransport !== normalizedExpected) {
            throw new Error(
                `Transport mismatch: expected '${normalizedExpected}', observed '${this.observedTransport}'`
            );
        }
    }

    public assertWireContainsCustomObjectPascalCase(encoding: "json" | "messagepack"): void {
        const needleName = Buffer.from("Name", "utf8");
        const needleValue = Buffer.from("Value", "utf8");
        const inbound = this.frames.filter(
            (f) => f.direction === "server_to_client" && f.target === "CustomObject"
        );
        if (inbound.length === 0) {
            throw new Error("Expected inbound CustomObject wire frame, found none");
        }
        const last = inbound[inbound.length - 1];
        if (encoding === "json") {
            const raw = last.rawText ?? "";
            if (!raw.includes('"Name":"test"') || !raw.includes('"Value":42')) {
                throw new Error(`Expected exact PascalCase JSON members Name/Value on wire, got: ${raw}`);
            }
        } else {
            const buf = Buffer.from(last.rawBytes ?? new Uint8Array());
            if (!buf.includes(needleName) || !buf.includes(needleValue)) {
                throw new Error("Expected exact PascalCase MessagePack map keys 'Name' and 'Value' on wire");
            }
        }
    }
}

export interface BuildConnectionOptions {
    url: string;
    transport: "WebSockets" | "ServerSentEvents" | "LongPolling" | "Auto" | "DirectWebSockets";
    encoding: "json" | "messagepack";
    accessTokenFactory?: () => string | Promise<string>;
    automaticReconnectDelays?: number[];
    statefulReconnect?: boolean;
    authRefreshOptions?: IAuthenticationRefreshOptions;
}

export function mapTransportType(
    mode: BuildConnectionOptions["transport"]
): { transport?: HttpTransportType; skipNegotiation?: boolean } {
    switch (mode) {
        case "WebSockets":
            return { transport: HttpTransportType.WebSockets };
        case "ServerSentEvents":
            return { transport: HttpTransportType.ServerSentEvents };
        case "LongPolling":
            return { transport: HttpTransportType.LongPolling };
        case "DirectWebSockets":
            return { transport: HttpTransportType.WebSockets, skipNegotiation: true };
        case "Auto":
            return {};
    }
}

export function buildProbedConnection(opts: BuildConnectionOptions): {
    connection: HubConnection;
    probe: TransportProbe;
} {
    const probe = new TransportProbe();
    const mapped = mapTransportType(opts.transport);
    const httpOptions: IHttpConnectionOptions = {
        httpClient: probe.createHttpClient(),
        logger: probe.logger,
        logMessageContent: false,
    };
    if (mapped.transport !== undefined) {
        httpOptions.transport = mapped.transport;
    }
    if (mapped.skipNegotiation !== undefined) {
        httpOptions.skipNegotiation = mapped.skipNegotiation;
    }
    if (opts.accessTokenFactory) {
        httpOptions.accessTokenFactory = opts.accessTokenFactory;
    }

    const builder = new HubConnectionBuilder()
        .withUrl(opts.url, httpOptions)
        .withHubProtocol(probe.createProtocol(opts.encoding))
        .configureLogging(probe.logger);

    if (opts.automaticReconnectDelays) {
        builder.withAutomaticReconnect(opts.automaticReconnectDelays);
    }
    if (opts.statefulReconnect) {
        builder.withStatefulReconnect();
    }
    if (opts.authRefreshOptions) {
        builder.withAuthenticationRefresh(opts.authRefreshOptions);
    }

    const connection = builder.build();
    return { connection, probe };
}
