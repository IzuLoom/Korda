using System.Diagnostics;
using System.Text.Json;
using Korda.SignalR.Codec;
using Korda.SignalR.Driver;

if (args.Length > 0 && string.Equals(args[0], "codec", StringComparison.Ordinal))
{
    return await CodecCli.RunAsync(args[1..], Console.Out, Console.Error);
}

try
{
    var options = DriverOptions.Parse(args);
    using var privateCa = TlsFactory.LoadCaCertificate(options.CaCert);
    var controlSecret = options.ControlToken ?? SecretFiles.ReadTrimmed(options.ControlTokenFile);
    var relaySecret = options.RelayControlToken ?? SecretFiles.ReadTrimmed(options.RelayControlTokenFile);
    var staticToken = SecretFiles.ReadTrimmed(options.TokenFile);

    using var hostControl = !string.IsNullOrEmpty(options.ControlUrl)
        ? new ReferenceHostControl(options.ControlUrl, controlSecret, privateCa)
        : null;
    using var relayControl = !string.IsNullOrEmpty(options.RelayControlUrl)
        ? new RelayControl(options.RelayControlUrl, relaySecret, privateCa)
        : null;

    using var cts = new CancellationTokenSource();
    Console.CancelKeyPress += (_, e) => { e.Cancel = true; cts.Cancel(); };

    var integrity = await IntegrityVerifier.VerifyPreConnectionAsync(options, hostControl, relayControl, cts.Token);
    if (options.MetadataOnly)
    {
        Console.Out.WriteLine(JsonSerializer.Serialize(integrity, new JsonSerializerOptions { WriteIndented = true }));
        return 0;
    }

    using var writer = new ObservationWriter(options.Output, options.RunId, options.Attempt, options.Profile, "dotnet-driver");
    var aliases = new AliasRegistry();
    var ctx = new ScenarioContext(options, writer, aliases, hostControl, relayControl, privateCa, staticToken);

    writer.Emit(
        caseId: "SR-I01",
        variant: "pre-connection-integrity",
        step: "integrity-check",
        eventName: "integrity_verified",
        outcome: "pass",
        payload: integrity.AssemblyVersions);

    var outcomes = new List<CaseOutcome>();

    bool MatchesFilter(string caseId)
    {
        if (string.IsNullOrWhiteSpace(options.CaseFilter) ||
            string.Equals(options.CaseFilter, "all", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }
        return caseId.Equals(options.CaseFilter, StringComparison.OrdinalIgnoreCase) ||
               (options.CaseFilter.Length == "SR-I00".Length &&
                caseId.StartsWith(options.CaseFilter + "-", StringComparison.OrdinalIgnoreCase));
    }

    var selectedPairs = ScenariosCore.ForcedPairs.Where(p =>
        (options.Transport is "All" or "Auto" || string.Equals(options.Transport, p.Transport, StringComparison.OrdinalIgnoreCase)) &&
        (options.Protocol == "all" || string.Equals(options.Protocol, p.Encoding, StringComparison.OrdinalIgnoreCase))
    ).ToArray();

    async Task RunCaseAsync(string caseId, string variant, string transport, string encoding, Func<Task> fn)
    {
        if (!MatchesFilter(caseId))
        {
            return;
        }
        var sw = Stopwatch.StartNew();
        try
        {
            await fn();
            outcomes.Add(new CaseOutcome(caseId, variant, transport, encoding, true, false, null, sw.ElapsedMilliseconds));
        }
        catch (Exception ex)
        {
            var safeErr = SecretRedactor.Redact(ex.Message);
            ctx.Emit(caseId, variant, "error", "case_failed", "fail",
                transport: transport, encoding: encoding, errorClass: SecretRedactor.ClassifyError(ex));
            outcomes.Add(new CaseOutcome(caseId, variant, transport, encoding, false, false, safeErr, sw.ElapsedMilliseconds));
        }
    }

    if (options.Suite is "all" or "interop")
    {
        // SR-I02: 5 forced pairs, negative SSE+MsgPack, automatic fallback, direct WS
        foreach (var (t, e) in selectedPairs)
        {
            await RunCaseAsync("SR-I02-forced", $"{t}-{e}", t, e,
                () => ScenariosCore.RunSrI02ForcedPairAsync(ctx, t, e, cts.Token));
        }
        if ((options.Transport is "All" or "ServerSentEvents") && (options.Protocol is "all" or "messagepack"))
        {
            await RunCaseAsync("SR-I02-negative-sse-msgpack", "ServerSentEvents-messagepack", "ServerSentEvents", "messagepack",
                () => ScenariosCore.RunSrI02NegativeSseMessagePackAsync(ctx, cts.Token));
        }
        if (relayControl is not null && options.Transport is "All" or "Auto")
        {
            foreach (var enc in options.Protocol == "all" ? new[] { "json", "messagepack" } : [options.Protocol])
            {
                await RunCaseAsync("SR-I02-fallback", $"Auto-{enc}", "Auto", enc,
                    () => ScenariosCore.RunSrI02AutoFallbackAsync(ctx, enc, cts.Token));
            }
        }
        if (options.Transport is "All" or "DirectWebSockets")
        {
            foreach (var enc in options.Protocol == "all" ? new[] { "json", "messagepack" } : [options.Protocol])
            {
                await RunCaseAsync("SR-I02-direct-ws", $"DirectWebSockets-{enc}", "DirectWebSockets", enc,
                    () => ScenariosCore.RunSrI02DirectWebSocketsAsync(ctx, enc, cts.Token));
            }
        }

        // SR-I03..SR-I07 across all selected forced pairs
        foreach (var (t, e) in selectedPairs)
        {
            await RunCaseAsync("SR-I03", $"{t}-{e}", t, e, () => ScenariosCore.RunSrI03Async(ctx, t, e, cts.Token));
            await RunCaseAsync("SR-I04", $"{t}-{e}", t, e, () => ScenariosCore.RunSrI04Async(ctx, t, e, cts.Token));
            await RunCaseAsync("SR-I05", $"{t}-{e}", t, e, () => ScenariosCore.RunSrI05Async(ctx, t, e, cts.Token));
            await RunCaseAsync("SR-I06", $"{t}-{e}", t, e, () => ScenariosCore.RunSrI06Async(ctx, t, e, cts.Token));
            await RunCaseAsync("SR-I07", $"{t}-{e}", t, e, () => ScenariosCore.RunSrI07Async(ctx, t, e, cts.Token));
        }

        // SR-I08: Ordinary reconnect (when relay control URL is provided)
        if (relayControl is not null)
        {
            foreach (var (t, e) in selectedPairs)
            {
                await RunCaseAsync("SR-I08", $"{t}-{e}", t, e,
                    () => ScenariosReconnectAndAuth.RunSrI08TransportAsync(ctx, t, e, cts.Token));
            }
            if (options.Transport is "All" or "WebSockets" && options.Protocol is "all" or "json")
            {
                await RunCaseAsync("SR-I08-edges", "WebSockets-json", "WebSockets", "json",
                    () => ScenariosReconnectAndAuth.RunSrI08EdgeTrialsAsync(ctx, cts.Token));
            }

            // SR-I09: Stateful WS recovery (JSON & MessagePack)
            if (options.Transport is "All" or "WebSockets")
            {
                foreach (var enc in options.Protocol == "all" ? new[] { "json", "messagepack" } : [options.Protocol])
                {
                    await RunCaseAsync("SR-I09", $"WebSockets-{enc}", "WebSockets", enc,
                        () => ScenariosReconnectAndAuth.RunSrI09Async(ctx, enc, cts.Token));
                }
            }
        }

        // SR-I10: Authentication changes (when host control URL is provided)
        if (hostControl is not null)
        {
            foreach (var (t, e) in selectedPairs)
            {
                await RunCaseAsync("SR-I10", $"{t}-{e}", t, e,
                    () => ScenariosReconnectAndAuth.RunSrI10Async(ctx, t, e, cts.Token));
            }
        }
    }

    if (options.Suite == "negative-controls" || (options.Suite == "all" && MatchesFilter("SR-I12")))
    {
        if (MatchesFilter("SR-I12"))
        {
            var neg = await ScenariosReconnectAndAuth.RunSrI12NegativeControlsAsync(ctx, cts.Token);
            outcomes.AddRange(neg);
        }
    }

    var outputDigest = writer.CloseAndDigest();
    var baseline = outcomes.Where(o => !o.NegativeControl).ToList();
    var negControls = outcomes.Where(o => o.NegativeControl).ToList();
    var passed = outcomes.Count(o => o.Passed);
    var failed = outcomes.Count - passed;

    var summary = new
    {
        runId = options.RunId,
        attempt = options.Attempt,
        seed = options.Seed,
        profile = options.Profile,
        integrity,
        observationCount = writer.RecordCount,
        observationSha256 = outputDigest,
        totalCases = outcomes.Count,
        passedCases = passed,
        failedCases = failed,
        baselinePassed = baseline.Count(o => o.Passed),
        baselineTotal = baseline.Count,
        negativeControlsPassed = negControls.Count(o => o.Passed),
        negativeControlsTotal = negControls.Count,
        failures = outcomes.Where(o => !o.Passed).Select(o => new
        {
            caseId = o.CaseId,
            variant = o.Variant,
            error = o.Error,
        }).ToList(),
    };

    Console.Error.WriteLine(JsonSerializer.Serialize(summary));
    return (failed > 0 || outcomes.Count == 0) ? 1 : 0;
}
catch (Exception ex)
{
    Console.Error.WriteLine($"FATAL: {SecretRedactor.Redact(ex.ToString())}");
    return 1;
}
