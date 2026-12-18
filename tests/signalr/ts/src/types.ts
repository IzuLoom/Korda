export type TransportMode =
    | "WebSockets"
    | "ServerSentEvents"
    | "LongPolling"
    | "Auto"
    | "DirectWebSockets"
    | "All";

export type ProtocolName = "json" | "messagepack" | "all";

export type SuiteMode = "all" | "interop" | "negative-controls";

export interface DriverOptions {
    baseUrl: string;
    httpsBaseUrl?: string;
    httpBaseUrl?: string;
    transport: TransportMode;
    protocol: ProtocolName;
    caseFilter?: string;
    suite: SuiteMode;
    controlUrl?: string;
    controlTokenFile?: string;
    controlToken?: string;
    relayControlUrl?: string;
    relayControlTokenFile?: string;
    relayControlToken?: string;
    tokenFile?: string;
    caCert?: string;
    vectorsDir?: string;
    expectedVectorsDigest?: string;
    expectedRole?: string;
    expectedPid?: number;
    expectedChallenge?: string;
    expectedRunNonce?: string;
    expectedProfile?: string;
    runId: string;
    attempt: string;
    profile: string;
    seed: number;
    output?: string;
    metadataOnly: boolean;
}

export interface ObservationRecord {
    runId: string;
    attempt: string;
    case: string;
    variant: string;
    source: string;
    step: string;
    processRole: string;
    profile: string;
    transport: string | null;
    encoding: string | null;
    hubVersion: number | null;
    direction: string | null;
    connectionAlias: string | null;
    invocationAlias: string | null;
    event: string;
    ordinal: number | null;
    payloadDigest: string | null;
    frameLength: number | null;
    splitOffset: number | null;
    faultPhase: string | null;
    outcome: string;
    errorClass: string | null;
    dispatchCount: number | null;
    cancelled: boolean | null;
    resourceDelta: number | null;
    elapsedNanos: number;
}

export interface CustomObject {
    Name: string;
    Value: number;
}

export interface HostChallengeResponse {
    runNonce: string;
    pid: number;
    role: string;
    profile: string;
    uri: string;
    httpUri?: string;
    httpsUri?: string;
    challenge: string;
    runtimeVersions: Record<string, string>;
    libraryHashes: Record<string, string>;
}

export interface IntegrityReport {
    nodeVersion: string;
    signalrVersion: string;
    signalrIntegrity: string;
    msgpackVersion: string;
    msgpackIntegrity: string;
    packageLockSha256: string;
    signalrEntrySha256: string;
    msgpackEntrySha256: string;
    vectorsDigest?: string;
    vectorCaseCount?: number;
    hostChallenge?: HostChallengeResponse;
}

export interface CaseOutcome {
    caseId: string;
    variant: string;
    transport: string;
    encoding: string;
    passed: boolean;
    negativeControl: boolean;
    error?: string;
    elapsedMs: number;
}
