namespace Korda.SignalR.Driver;

public sealed record DriverOptions
{
    public string BaseUrl { get; init; } = "";
    public string Transport { get; init; } = "All";
    public string Protocol { get; init; } = "all";
    public string? CaseFilter { get; init; }
    public string Suite { get; init; } = "all";
    public string? ControlUrl { get; init; }
    public string? ControlTokenFile { get; init; }
    public string? ControlToken { get; init; }
    public string? RelayControlUrl { get; init; }
    public string? RelayControlTokenFile { get; init; }
    public string? RelayControlToken { get; init; }
    public string? TokenFile { get; init; }
    public string? CaCert { get; init; }
    public string? VectorsDir { get; init; }
    public string? ExpectedVectorsDigest { get; init; }
    public string? ExpectedRole { get; init; }
    public long? ExpectedPid { get; init; }
    public string? ExpectedChallenge { get; init; }
    public string? ExpectedRunNonce { get; init; }
    public string? ExpectedProfile { get; init; }
    public string RunId { get; init; } = Guid.NewGuid().ToString("D");
    public string Attempt { get; init; } = Guid.NewGuid().ToString("D");
    public string Profile { get; init; } = "dotnet-client";
    public int Seed { get; init; } = 114514;
    public string? Output { get; init; }
    public bool MetadataOnly { get; init; }

    public static DriverOptions Parse(string[] args)
    {
        var baseUrl = "";
        var transport = "All";
        var protocol = "all";
        string? caseFilter = null;
        var suite = "all";
        string? controlUrl = null;
        string? controlTokenFile = null;
        string? controlToken = null;
        string? relayControlUrl = null;
        string? relayControlTokenFile = null;
        string? relayControlToken = null;
        string? tokenFile = null;
        string? caCert = null;
        string? vectorsDir = null;
        string? expectedVectorsDigest = null;
        string? expectedRole = null;
        long? expectedPid = null;
        string? expectedChallenge = null;
        string? expectedRunNonce = null;
        string? expectedProfile = null;
        var runId = Guid.NewGuid().ToString("D");
        var attempt = Guid.NewGuid().ToString("D");
        var profile = "dotnet-client";
        var seed = 114514;
        string? output = null;
        var metadataOnly = false;

        for (var i = 0; i < args.Length; i++)
        {
            var arg = args[i];
            string Next()
            {
                if (i + 1 >= args.Length)
                {
                    throw new ArgumentException($"Missing value for CLI option {arg}");
                }
                return args[++i];
            }

            switch (arg)
            {
                case "--base-url": baseUrl = Next(); break;
                case "--transport": transport = Next(); break;
                case "--protocol": protocol = Next().ToLowerInvariant(); break;
                case "--case": caseFilter = Next(); break;
                case "--suite": suite = Next().ToLowerInvariant(); break;
                case "--control-url": controlUrl = Next(); break;
                case "--control-token-file": controlTokenFile = Next(); break;
                case "--control-token": controlToken = Next(); break;
                case "--relay-control-url": relayControlUrl = Next(); break;
                case "--relay-control-token-file": relayControlTokenFile = Next(); break;
                case "--relay-control-token": relayControlToken = Next(); break;
                case "--token-file": tokenFile = Next(); break;
                case "--ca-cert": caCert = Next(); break;
                case "--vectors-dir": vectorsDir = Next(); break;
                case "--expected-vectors-digest": expectedVectorsDigest = Next(); break;
                case "--expected-role": expectedRole = Next(); break;
                case "--expected-pid": expectedPid = long.Parse(Next(), System.Globalization.CultureInfo.InvariantCulture); break;
                case "--expected-challenge": expectedChallenge = Next(); break;
                case "--expected-run-nonce": expectedRunNonce = Next(); break;
                case "--expected-profile": expectedProfile = Next(); break;
                case "--run-id": runId = Next(); break;
                case "--attempt": attempt = Next(); break;
                case "--profile": profile = Next(); break;
                case "--seed": seed = int.Parse(Next(), System.Globalization.CultureInfo.InvariantCulture); break;
                case "--output": output = Next(); break;
                case "--metadata": metadataOnly = true; break;
                default:
                    throw new ArgumentException($"Unknown CLI argument: {arg}");
            }
        }

        if (transport is not ("All" or "Auto" or "WebSockets" or "DirectWebSockets" or "LongPolling" or "ServerSentEvents"))
            throw new ArgumentException("Unsupported --transport");
        if (protocol is not ("all" or "json" or "messagepack"))
            throw new ArgumentException("Unsupported --protocol");
        if (suite is not ("all" or "interop" or "negative-controls"))
            throw new ArgumentException("Unsupported --suite");
        if (controlUrl is not null) IntegrityVerifier.ValidateLoopbackUri(controlUrl);
        if (relayControlUrl is not null) IntegrityVerifier.ValidateLoopbackUri(relayControlUrl);
        if (expectedVectorsDigest is not null && string.IsNullOrWhiteSpace(vectorsDir))
            throw new ArgumentException("--expected-vectors-digest requires --vectors-dir");

        if (!metadataOnly)
        {
            if (string.IsNullOrWhiteSpace(baseUrl))
            {
                throw new ArgumentException("Missing required --base-url option");
            }
            IntegrityVerifier.ValidateLoopbackUri(baseUrl);
            var filter = caseFilter?.ToUpperInvariant();
            var complete = string.IsNullOrWhiteSpace(filter) || filter == "ALL";
            var controls = suite == "negative-controls" || (suite == "all" && filter == "SR-I12");
            if (complete || controls || filter is "SR-I02" or "SR-I08" or "SR-I09" or "SR-I10")
            {
                if (relayControlUrl is null || controlUrl is null)
                    throw new ArgumentException("Complete suites and SR-I12 require --relay-control-url and --control-url");
                if (expectedPid is null || string.IsNullOrWhiteSpace(expectedChallenge))
                    throw new ArgumentException("Complete suites and SR-I12 require --expected-pid and --expected-challenge");
            }
        }

        return new DriverOptions
        {
            BaseUrl = baseUrl.TrimEnd('/'),
            Transport = transport,
            Protocol = protocol,
            CaseFilter = caseFilter,
            Suite = suite,
            ControlUrl = controlUrl?.TrimEnd('/'),
            ControlTokenFile = controlTokenFile,
            ControlToken = controlToken,
            RelayControlUrl = relayControlUrl?.TrimEnd('/'),
            RelayControlTokenFile = relayControlTokenFile,
            RelayControlToken = relayControlToken,
            TokenFile = tokenFile,
            CaCert = caCert,
            VectorsDir = vectorsDir,
            ExpectedVectorsDigest = expectedVectorsDigest,
            ExpectedRole = expectedRole,
            ExpectedPid = expectedPid,
            ExpectedChallenge = expectedChallenge,
            ExpectedRunNonce = expectedRunNonce,
            ExpectedProfile = expectedProfile,
            RunId = runId,
            Attempt = attempt,
            Profile = profile,
            Seed = seed,
            Output = output,
            MetadataOnly = metadataOnly,
        };
    }
}
