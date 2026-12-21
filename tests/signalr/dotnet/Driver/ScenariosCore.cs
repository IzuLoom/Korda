using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Security.Cryptography.X509Certificates;
using System.Threading.Channels;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Client;

namespace Korda.SignalR.Driver;

public sealed record ScenarioContext(
    DriverOptions Options,
    ObservationWriter Writer,
    AliasRegistry Aliases,
    ReferenceHostControl? HostControl,
    RelayControl? RelayControl,
    X509Certificate2? PrivateCa,
    string? StaticToken
)
{
    public static readonly TimeSpan OrdinaryTimeout = TimeSpan.FromSeconds(15);
    public static readonly TimeSpan StopTimeout = TimeSpan.FromSeconds(10);

    public string HubUrl(string route) => Options.BaseUrl.TrimEnd('/') + route;

    public async Task<Func<Task<string?>>?> CreateTokenProviderAsync(
        string sub = "userA",
        string tenant = "tenant1",
        string[]? scopes = null,
        int lifetimeSeconds = 300,
        CancellationToken ct = default)
    {
        if (HostControl is not null)
        {
            var minted = await HostControl.MintTokenAsync(sub, tenant, scopes, lifetimeSeconds, ct);
            return () => Task.FromResult<string?>(minted.Token);
        }
        if (!string.IsNullOrEmpty(StaticToken))
        {
            return () => Task.FromResult<string?>(StaticToken);
        }
        return null;
    }

    public void Emit(
        string caseId,
        string variant,
        string step,
        string eventName,
        string outcome,
        string? transport = null,
        string? encoding = null,
        int? hubVersion = null,
        string? direction = "client_to_server",
        string? connectionId = null,
        string? invocationId = null,
        int? ordinal = null,
        object? payload = null,
        int? frameLength = null,
        string? faultPhase = null,
        string? errorClass = null,
        int? dispatchCount = null,
        bool? cancelled = null)
    {
        Writer.Emit(
            caseId: caseId,
            variant: variant,
            step: step,
            eventName: eventName,
            outcome: outcome,
            transport: transport,
            encoding: encoding,
            hubVersion: hubVersion,
            direction: direction,
            connectionAlias: Aliases.ConnectionAlias(connectionId),
            invocationAlias: Aliases.InvocationAlias(direction, invocationId),
            ordinal: ordinal,
            payload: payload,
            frameLength: frameLength,
            faultPhase: faultPhase,
            errorClass: errorClass,
            dispatchCount: dispatchCount,
            cancelled: cancelled);
    }

    /// <summary>Stop and dispose the test connection within the cleanup budget. Fail the case on cleanup errors.</summary>
    public static async Task SafeDisposeAsync(HubConnection? conn)
    {
        if (conn is null) return;
        using var cts = new CancellationTokenSource(StopTimeout);
        try
        {
            await conn.StopAsync(cts.Token).WaitAsync(cts.Token);
        }
        finally
        {
            await conn.DisposeAsync().AsTask().WaitAsync(cts.Token);
        }
    }

    public static void AssertEqual<T>(T actual, T expected, string label)
    {
        if (!EqualityComparer<T>.Default.Equals(actual, expected))
        {
            throw new InvalidOperationException($"{label}: expected '{expected}', got '{actual}'");
        }
    }

    public static void AssertSequenceEqual<T>(IReadOnlyList<T> actual, IReadOnlyList<T> expected, string label)
    {
        if (actual.Count != expected.Count)
        {
            throw new InvalidOperationException(
                $"{label}: expected count {expected.Count} [{string.Join(",", expected)}], got {actual.Count} [{string.Join(",", actual)}]");
        }
        for (var i = 0; i < expected.Count; i++)
        {
            if (!EqualityComparer<T>.Default.Equals(actual[i], expected[i]))
            {
                throw new InvalidOperationException($"{label}[{i}]: expected '{expected[i]}', got '{actual[i]}'");
            }
        }
    }
}

public static class ScenariosCore
{
    public static readonly (string Transport, string Encoding)[] ForcedPairs =
    [
        ("WebSockets", "json"),
        ("WebSockets", "messagepack"),
        ("ServerSentEvents", "json"),
        ("LongPolling", "json"),
        ("LongPolling", "messagepack"),
    ];

    // === SR-I02: Connection and transport selection ===
    public static async Task RunSrI02ForcedPairAsync(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I02-forced";
        var variant = $"{transport}-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"),
            Transport: transport,
            Encoding: encoding,
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa));

        try
        {
            using var startCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            startCts.CancelAfter(ScenarioContext.OrdinaryTimeout);
            await conn.StartAsync(startCts.Token);

            probe.AssertTransportMatched(transport);
            probe.AssertHandshake(encoding, 1);
            ScenarioContext.AssertEqual(probe.HandshakeCount, 1, "Initial handshake count");
            var id1 = conn.ConnectionId ?? throw new InvalidOperationException("Negotiated ConnectionId must not be null");
            var serverId1 = await conn.InvokeAsync<string>("GetCallerConnectionId", startCts.Token);
            ScenarioContext.AssertEqual(serverId1, id1, "GetCallerConnectionId");

            try
            {
                var activeTransport = await conn.InvokeAsync<string>("GetActiveTransportName", startCts.Token);
                if (!string.IsNullOrEmpty(activeTransport) &&
                    !string.Equals(activeTransport, transport, StringComparison.OrdinalIgnoreCase))
                {
                    throw new InvalidOperationException($"GetActiveTransportName mismatch: expected {transport}, got {activeTransport}");
                }
            }
            catch (HubException)
            {
                // Allowed only on Java hosts where GetActiveTransportName is reference-only
            }

            var echo = await conn.InvokeAsync<string>("Echo", "sr-i02", startCts.Token);
            ScenarioContext.AssertEqual(echo, "sr-i02", "Echo");

            // Start -> Stop -> Start must produce fresh ID
            await conn.StopAsync(startCts.Token);
            await conn.StartAsync(startCts.Token);
            probe.AssertHandshake(encoding, 1);
            ScenarioContext.AssertEqual(probe.HandshakeCount, 2, "Restart handshake count");
            var id2 = conn.ConnectionId ?? throw new InvalidOperationException("Second ConnectionId must not be null");
            if (id2 == id1)
            {
                throw new InvalidOperationException($"Expected fresh ConnectionId after stop/start, got same '{id2}'");
            }
            var serverId2 = await conn.InvokeAsync<string>("GetCallerConnectionId", startCts.Token);
            ScenarioContext.AssertEqual(serverId2, id2, "Second GetCallerConnectionId");

            ctx.Emit(caseId, variant, "complete", "forced_pair_verified", "pass",
                transport: transport, encoding: encoding, hubVersion: probe.ObservedHubVersion,
                connectionId: id2, payload: new { negotiateVersion = probe.LastNegotiateVersion });
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }
    }

    public static async Task RunSrI02NegativeSseMessagePackAsync(ScenarioContext ctx, CancellationToken ct)
    {
        const string caseId = "SR-I02-negative-sse-msgpack";
        const string variant = "ServerSentEvents-messagepack";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"),
            Transport: "ServerSentEvents",
            Encoding: "messagepack",
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa));
        try
        {
            var rejected = false;
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(ScenarioContext.OrdinaryTimeout);
                await conn.StartAsync(cts.Token);
            }
            catch (AggregateException ex) when (probe.NegotiateCount == 1 && probe.LastNegotiateVersion == 1 &&
                                                probe.AdvertisedTextOnlySse && probe.ObservedTransport is null)
            {
                rejected = true;
                ctx.Emit(caseId, variant, "connect", "rejected_before_dispatch", "pass",
                    transport: "ServerSentEvents", encoding: "messagepack",
                    errorClass: SecretRedactor.ClassifyError(ex));
            }
            if (!rejected)
            {
                throw new InvalidOperationException("Forced SSE + MessagePack unexpectedly succeeded");
            }
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }
    }

    public static async Task RunSrI02AutoFallbackAsync(ScenarioContext ctx, string encoding, CancellationToken ct)
    {
        if (ctx.RelayControl is null)
        {
            throw new InvalidOperationException("SR-I02-fallback requires --relay-control-url");
        }
        const string caseId = "SR-I02-fallback";
        var variant = $"Auto-{encoding}";
        await ctx.RelayControl.ResetAsync(ct);

        await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
        {
            ["id"] = $"reject-ws-{encoding}",
            ["required"] = true,
            ["expectedHits"] = 1,
            ["maxHits"] = 2,
            ["isWebSocketUpgrade"] = true,
            ["pathContains"] = "/default-nowebsockets",
            ["action"] = "reject_ws_upgrade",
            ["httpStatus"] = 502,
        }, ct);

        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default-nowebsockets"),
            Transport: "Auto",
            Encoding: encoding,
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa));

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(ScenarioContext.OrdinaryTimeout);
            await conn.StartAsync(cts.Token);

            var expectedFallback = encoding == "json" ? "ServerSentEvents" : "LongPolling";
            probe.AssertTransportMatched(expectedFallback);
            probe.AssertHandshake(encoding, 1);
            if (probe.WebSocketFactoryCalls < 1)
            {
                throw new InvalidOperationException("Expected client to attempt WebSockets before falling back");
            }
            var echoed = await conn.InvokeAsync<string>("Echo", $"fallback-{encoding}", cts.Token);
            ScenarioContext.AssertEqual(echoed, $"fallback-{encoding}", "Fallback Echo");

            var verify = await ctx.RelayControl.VerifyRulesAsync(ct);
            if (!verify.Ok)
            {
                throw new InvalidOperationException($"Relay WS-rejection rule was not hit: {verify.RawBody}");
            }

            ctx.Emit(caseId, variant, "fallback", "transport_fallback_verified", "pass",
                transport: probe.ObservedTransport, encoding: encoding, hubVersion: probe.ObservedHubVersion,
                connectionId: conn.ConnectionId, faultPhase: "reject_ws_upgrade");
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
            await ctx.RelayControl.ResetAsync(ct);
        }
    }

    public static async Task RunSrI02DirectWebSocketsAsync(ScenarioContext ctx, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I02-direct-ws";
        var variant = $"DirectWebSockets-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"),
            Transport: "DirectWebSockets",
            Encoding: encoding,
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa));

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(ScenarioContext.OrdinaryTimeout);
            await conn.StartAsync(cts.Token);

            probe.AssertHandshake(encoding, 1);
            ScenarioContext.AssertEqual(probe.NegotiateCount, 0, "Direct WS must not call /negotiate");
            if (conn.ConnectionId is not null)
            {
                throw new InvalidOperationException($"Direct WS client ConnectionId must be null, got '{conn.ConnectionId}'");
            }
            var serverId = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
            if (string.IsNullOrEmpty(serverId))
            {
                throw new InvalidOperationException("Direct WS GetCallerConnectionId must return real server ID");
            }
            var echoed = await conn.InvokeAsync<string>("Echo", $"direct-{encoding}", cts.Token);
            ScenarioContext.AssertEqual(echoed, $"direct-{encoding}", "Direct WS Echo");

            // Direct SSE and Direct LongPolling must be rejected
            foreach (var badTransport in new[] { "ServerSentEvents", "LongPolling" })
            {
                var (badConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/default"),
                    Transport: badTransport,
                    Encoding: "json",
                    AccessTokenProvider: tok,
                    PrivateCa: ctx.PrivateCa,
                    SkipNegotiationOverride: true));
                try
                {
                    var rejected = false;
                    try
                    {
                        await badConn.StartAsync(cts.Token);
                    }
                    catch
                    {
                        rejected = true;
                    }
                    if (!rejected)
                    {
                        throw new InvalidOperationException($"SkipNegotiation with {badTransport} unexpectedly succeeded");
                    }
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(badConn);
                }
            }

            ctx.Emit(caseId, variant, "complete", "direct_ws_verified", "pass",
                transport: "WebSockets", encoding: encoding, hubVersion: probe.ObservedHubVersion,
                connectionId: serverId);
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }
    }

    // === SR-I03: Calls and failures ===
    public static async Task RunSrI03Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I03";
        var variant = $"{transport}-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"),
            Transport: transport,
            Encoding: encoding,
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa));

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(ScenarioContext.OrdinaryTimeout);
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);
            var connId = conn.ConnectionId!;

            // HelloWorld
            var hello = await conn.InvokeAsync<string>("HelloWorld", cts.Token);
            ScenarioContext.AssertEqual(hello, "Hello World!", "HelloWorld");

            // Case-insensitive eChO with all Unicode/control/null inputs
            string?[] inputs =
            [
                "SignalR",
                "",
                null,
                "你好，世界！",
                "\U0001F315",
                "line1\nline2",
                "before\u001eafter",
            ];
            for (var i = 0; i < inputs.Length; i++)
            {
                var inp = inputs[i];
                var result = await conn.InvokeAsync<string?>("eChO", inp, cts.Token);
                ScenarioContext.AssertEqual(result, inp, $"eChO[{i}]");
            }

            // Verify explicit null Completion vs void Completion wire distinction
            var nullCompletions = probe.Frames.Where(f =>
                f.Direction == "server_to_client" && f.MessageType == "CompletionMessage" && f.HasResult && f.ResultIsNull).ToList();
            if (nullCompletions.Count == 0)
            {
                throw new InvalidOperationException("Expected wire CompletionMessage with HasResult=true and Result=null for Echo(null)");
            }
            await conn.InvokeAsync("CallHandlerThatDoesntExist", cts.Token);

            // Failure matrix + same-connection recovery Echo after each failure
            async Task ExpectFailureAsync(string label, Func<Task> action, string? requiredMessageSubstr = null)
            {
                var failed = false;
                try
                {
                    await action();
                }
                catch (Exception ex)
                {
                    failed = true;
                    if (requiredMessageSubstr is not null &&
                        !ex.Message.Contains(requiredMessageSubstr, StringComparison.Ordinal))
                    {
                        throw new InvalidOperationException($"{label}: expected message containing '{requiredMessageSubstr}', got '{ex.Message}'");
                    }
                }
                if (!failed)
                {
                    throw new InvalidOperationException($"{label}: expected failure, but call succeeded");
                }
                var recovered = await conn.InvokeAsync<string>("Echo", $"ok-{label}", cts.Token);
                ScenarioContext.AssertEqual(recovered, $"ok-{label}", $"Recovery Echo after {label}");
            }

            await ExpectFailureAsync("missing-0-args", () => conn.InvokeAsync("NonExistentMethod", cts.Token));
            await ExpectFailureAsync("missing-2-args", () => conn.InvokeAsync("NonExistentMethod", "a", "b", cts.Token));
            await ExpectFailureAsync("wrong-arity-0", () => conn.InvokeAsync<string>("Echo", cts.Token));
            await ExpectFailureAsync("wrong-arity-2", () => conn.InvokeAsync<string>("Echo", "a", "b", cts.Token));
            await ExpectFailureAsync("wrong-type-stream", async () =>
            {
                await foreach (var _ in conn.StreamAsync<int>("Stream", new { bad = "object" }, cts.Token)) { }
            });
            await ExpectFailureAsync("invoke-exception", () => conn.InvokeAsync<string>("InvokeException", cts.Token));
            await ExpectFailureAsync("safe-failure", () => conn.InvokeAsync("SafeFailure", cts.Token), "test-denied");
            await ExpectFailureAsync("unary-on-stream", () => conn.InvokeAsync<int>("Stream", 3, cts.Token));
            await ExpectFailureAsync("stream-on-unary", async () =>
            {
                await foreach (var _ in conn.StreamAsync<string>("HelloWorld", cts.Token)) { }
            });

            // Fire-and-forget notification on /lab: Counted("notify") -> 1 entry, zero Completion
            if (ctx.HostControl is not null)
            {
                var notifyKey = $"notify-{variant}-{Guid.NewGuid():N}";
                var (labConn, labProbe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"),
                    Transport: transport,
                    Encoding: encoding,
                    AccessTokenProvider: tok,
                    PrivateCa: ctx.PrivateCa));
                try
                {
                    await labConn.StartAsync(cts.Token);
                    var completionsBefore = labProbe.Frames.Count(f =>
                        f.Direction == "server_to_client" && f.MessageType == "CompletionMessage");
                    await labConn.SendAsync("Counted", notifyKey, cts.Token);
                    // Barrier Echo on same connection ensures notification processed
                    var b = await labConn.InvokeAsync<string>("Echo", "notify-barrier", cts.Token);
                    ScenarioContext.AssertEqual(b, "notify-barrier", "notify-barrier");
                    var completionsAfter = labProbe.Frames.Count(f =>
                        f.Direction == "server_to_client" && f.MessageType == "CompletionMessage");
                    // Only 1 completion (for Echo), ZERO for Counted notification
                    ScenarioContext.AssertEqual(completionsAfter - completionsBefore, 1, "Zero Completion for SendAsync notification");

                    var obs = await ctx.HostControl.GetObservationsAsync(cts.Token);
                    var count = obs.Counted is not null && obs.Counted.TryGetValue(notifyKey, out var c) ? c : 0;
                    ScenarioContext.AssertEqual(count, 1, $"Server Counted('{notifyKey}') entry count");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(labConn);
                }
            }

            ctx.Emit(caseId, variant, "complete", "calls_and_failures_verified", "pass",
                transport: transport, encoding: encoding, hubVersion: probe.ObservedHubVersion,
                connectionId: connId);
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }
    }

    // === SR-I04: Server push, routing and results ===
    public static async Task RunSrI04Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I04";
        var variant = $"{transport}-{encoding}";
        var tokA = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        var tokB = await ctx.CreateTokenProviderAsync("userB", ct: ct);
        var tokC = await ctx.CreateTokenProviderAsync("userC", ct: ct);

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(30));

        // Part 1: /default CallEcho + nested Echo("nested") + NoClientHandler
        var (defConn, defProbe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
        var nestedTcs = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        defConn.On<string>("Echo", msg =>
        {
            // Dispatch nested call without blocking the receive loop
            _ = Task.Run(async () =>
            {
                try
                {
                    var nested = await defConn.InvokeAsync<string>("Echo", $"nested:{msg}", cts.Token);
                    nestedTcs.TrySetResult(nested);
                }
                catch (Exception ex)
                {
                    nestedTcs.TrySetException(ex);
                }
            }, cts.Token);
        });
        try
        {
            await defConn.StartAsync(cts.Token);
            defProbe.AssertTransportMatched(transport);
            await defConn.InvokeAsync("CallEcho", "SignalR", cts.Token);
            var nestedVal = await nestedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
            ScenarioContext.AssertEqual(nestedVal, "nested:SignalR", "Nested Echo inside push handler");
            await defConn.InvokeAsync("CallHandlerThatDoesntExist", cts.Token);
            var alive = await defConn.InvokeAsync<string>("Echo", "still-ok", cts.Token);
            ScenarioContext.AssertEqual(alive, "still-ok", "Echo after NoClientHandler");
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(defConn);
        }

        // Part 2: /lab AskClient(21) -> Calculate(21) == 42 + independent negative client result trials
        {
            // 2a. Valid AskClient(21) == 42 + throwing handler
            var (calcConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
            var calcMode = "ok";
            var calcCount = 0;
            calcConn.On<int, int>("Calculate", n =>
            {
                Interlocked.Increment(ref calcCount);
                if (calcMode == "throw")
                {
                    throw new InvalidOperationException("client-calc-boom");
                }
                return n * 2;
            });
            try
            {
                await calcConn.StartAsync(cts.Token);
                var calcResult = await calcConn.InvokeAsync<int>("AskClient", 21, cts.Token);
                ScenarioContext.AssertEqual(calcResult, 42, "AskClient(21)");
                ScenarioContext.AssertEqual(calcCount, 1, "Calculate invocation count");

                calcMode = "throw";
                var throwFailed = false;
                try { await calcConn.InvokeAsync<int>("AskClient", 21, cts.Token); } catch (HubException) { throwFailed = true; }
                if (!throwFailed) throw new InvalidOperationException("Expected AskClient to fail on throwing client handler");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(calcConn);
            }

            // 2b. Wrong-type client return on fresh connection (server may fail call or close connection)
            var (wtConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
            wtConn.On<int, string>("Calculate", _ => "not-an-integer");
            try
            {
                await wtConn.StartAsync(cts.Token);
                var wrongTypeFailed = false;
                try { await wtConn.InvokeAsync<int>("AskClient", 21, cts.Token); } catch { wrongTypeFailed = true; }
                if (!wrongTypeFailed) throw new InvalidOperationException("Expected AskClient to fail on wrong-type client return");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(wtConn);
            }

            // 2c. Missing client handler on fresh connection
            var (missConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tokB, PrivateCa: ctx.PrivateCa));
            try
            {
                await missConn.StartAsync(cts.Token);
                var missingFailed = false;
                try { await missConn.InvokeAsync<int>("AskClient", 21, cts.Token); } catch (HubException) { missingFailed = true; }
                if (!missingFailed) throw new InvalidOperationException("Expected AskClient to fail on missing client handler");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(missConn);
            }

            // 2d. Timeout handler on fresh connection (5s server deadline + 5s headroom)
            var (toConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
            var releaseTimeoutTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            toConn.On<int, Task<int>>("Calculate", async _ =>
            {
                await releaseTimeoutTcs.Task;
                return 0;
            });
            try
            {
                await toConn.StartAsync(cts.Token);
                var timeoutFailed = false;
                using (var timeoutCts = new CancellationTokenSource(TimeSpan.FromSeconds(10)))
                {
                    try { await toConn.InvokeAsync<int>("AskClient", 21, timeoutCts.Token); } catch (HubException) { timeoutFailed = true; }
                }
                if (!timeoutFailed) throw new InvalidOperationException("Expected AskClient to fail after 5s client result deadline");
            }
            finally
            {
                releaseTimeoutTcs.TrySetResult();
                await ScenarioContext.SafeDisposeAsync(toConn);
            }
        }

        // Part 3: /lab Groups + /lab2 path isolation
        var (a, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
        var (b, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tokB, PrivateCa: ctx.PrivateCa));
        var (c, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tokC, PrivateCa: ctx.PrivateCa));
        var (lab2, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/lab2"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tokC, PrivateCa: ctx.PrivateCa));

        var aMsgs = new List<string>();
        var bMsgs = new List<string>();
        var cMsgs = new List<string>();
        var lab2Msgs = new List<string>();
        var aWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        var bWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);

        a.On<string>("GroupValue", v => { lock (aMsgs) { aMsgs.Add(v); } aWait.TrySetResult(v); });
        b.On<string>("GroupValue", v => { lock (bMsgs) { bMsgs.Add(v); } bWait.TrySetResult(v); });
        c.On<string>("GroupValue", v => { lock (cMsgs) { cMsgs.Add(v); } });
        lab2.On<string>("GroupValue", v => { lock (lab2Msgs) { lab2Msgs.Add(v); } });

        try
        {
            await Task.WhenAll(a.StartAsync(cts.Token), b.StartAsync(cts.Token), c.StartAsync(cts.Token), lab2.StartAsync(cts.Token));

            // Groups: A joined twice, B once to red; C to blue; lab2 to red
            await a.InvokeAsync("Join", "red", cts.Token);
            await a.InvokeAsync("Join", "red", cts.Token);
            await b.InvokeAsync("Join", "red", cts.Token);
            await c.InvokeAsync("Join", "blue", cts.Token);
            await lab2.InvokeAsync("Join", "red", cts.Token);

            await a.InvokeAsync("Publish", "red", "p1", cts.Token);
            ScenarioContext.AssertEqual(await aWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "p1", "A p1");
            ScenarioContext.AssertEqual(await bWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "p1", "B p1");

            // Ordered per-client barriers before checking zero counts
            await c.InvokeAsync<string>("Echo", "barrier-c", cts.Token);
            await lab2.InvokeAsync<string>("Echo", "barrier-lab2", cts.Token);
            ScenarioContext.AssertSequenceEqual(aMsgs, ["p1"], "A single p1 despite double Join");
            ScenarioContext.AssertSequenceEqual(bMsgs, ["p1"], "B single p1");
            ScenarioContext.AssertSequenceEqual(cMsgs, [], "C zero red msgs");
            ScenarioContext.AssertSequenceEqual(lab2Msgs, [], "lab2 isolated from /lab red");

            // Remove B twice -> publish p2 -> only A gets it
            await b.InvokeAsync("Leave", "red", cts.Token);
            await b.InvokeAsync("Leave", "red", cts.Token);
            aWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            await a.InvokeAsync("Publish", "red", "p2", cts.Token);
            ScenarioContext.AssertEqual(await aWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "p2", "A p2");
            await b.InvokeAsync<string>("Echo", "barrier-b", cts.Token);
            ScenarioContext.AssertSequenceEqual(aMsgs, ["p1", "p2"], "A p1,p2");
            ScenarioContext.AssertSequenceEqual(bMsgs, ["p1"], "B unsubscribed");

            // Close A -> fresh connection A2 must NOT inherit red membership
            await a.StopAsync(cts.Token);
            var (a2, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa));
            var a2Msgs = new List<string>();
            a2.On<string>("GroupValue", v => { lock (a2Msgs) { a2Msgs.Add(v); } });
            try
            {
                await a2.StartAsync(cts.Token);
                await b.InvokeAsync("Publish", "red", "p3", cts.Token);
                await a2.InvokeAsync<string>("Echo", "barrier-a2", cts.Token);
                ScenarioContext.AssertSequenceEqual(a2Msgs, [], "Fresh connection A2 must not inherit old group membership");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(a2);
            }

            ctx.Emit(caseId, variant, "complete", "push_results_groups_verified", "pass",
                transport: transport, encoding: encoding, connectionId: b.ConnectionId);
        }
        finally
        {
            await Task.WhenAll(
                ScenarioContext.SafeDisposeAsync(a),
                ScenarioContext.SafeDisposeAsync(b),
                ScenarioContext.SafeDisposeAsync(c),
                ScenarioContext.SafeDisposeAsync(lab2));
        }
    }

    // === SR-I05: Server streams ===
    public static async Task RunSrI05Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I05";
        var variant = $"{transport}-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(25));

        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));

        try
        {
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);

            // Stream(0) via ChannelReader and IAsyncEnumerable
            var ch0 = await conn.StreamAsChannelAsync<int>("Stream", 0, cts.Token);
            var listCh0 = new List<int>();
            while (await ch0.WaitToReadAsync(cts.Token))
            {
                while (ch0.TryRead(out var item)) listCh0.Add(item);
            }
            ScenarioContext.AssertSequenceEqual(listCh0, [], "Stream(0) ChannelReader");

            var listEnum0 = new List<int>();
            await foreach (var item in conn.StreamAsync<int>("Stream", 0, cts.Token)) listEnum0.Add(item);
            ScenarioContext.AssertSequenceEqual(listEnum0, [], "Stream(0) IAsyncEnumerable");

            // Stream(5) via ChannelReader and IAsyncEnumerable
            var ch5 = await conn.StreamAsChannelAsync<int>("Stream", 5, cts.Token);
            var listCh5 = new List<int>();
            while (await ch5.WaitToReadAsync(cts.Token))
            {
                while (ch5.TryRead(out var item)) listCh5.Add(item);
            }
            ScenarioContext.AssertSequenceEqual(listCh5, [0, 1, 2, 3, 4], "Stream(5) ChannelReader");

            var listEnum5 = new List<int>();
            await foreach (var item in conn.StreamAsync<int>("Stream", 5, cts.Token)) listEnum5.Add(item);
            ScenarioContext.AssertSequenceEqual(listEnum5, [0, 1, 2, 3, 4], "Stream(5) IAsyncEnumerable");

            // StreamException and StreamBroken
            foreach (var badStream in new[] { "StreamException", "StreamBroken" })
            {
                var failed = false;
                try
                {
                    await foreach (var _ in conn.StreamAsync<object>(badStream, cts.Token)) { }
                }
                catch (HubException)
                {
                    failed = true;
                }
                if (!failed) throw new InvalidOperationException($"{badStream} expected to fault");
            }

            // Consumer pause & early disposal while paused
            var enumerator = conn.StreamAsync<int>("Stream", 5, cts.Token).GetAsyncEnumerator(cts.Token);
            try
            {
                if (!await enumerator.MoveNextAsync()) throw new InvalidOperationException("Expected item 0");
                ScenarioContext.AssertEqual(enumerator.Current, 0, "Paused stream item 0");
                await Task.Delay(150, cts.Token);
            }
            finally
            {
                await enumerator.DisposeAsync();
            }
            var postDisposeEcho = await conn.InvokeAsync<string>("Echo", "after-stream-dispose", cts.Token);
            ScenarioContext.AssertEqual(postDisposeEcho, "after-stream-dispose", "Echo after stream dispose");
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }

        // /lab Gate(3) paused after item 0 while Echo("live") succeeds before releasing 1 & 2
        if (ctx.HostControl is not null)
        {
            var (labConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                await ctx.HostControl.BarrierAsync("arm", name: "gate:1", count: 1, ct: cts.Token);
                await labConn.StartAsync(cts.Token);

                var ch = await labConn.StreamAsChannelAsync<int>("Gate", 3, cts.Token);
                var items = new List<int>();
                if (!await ch.WaitToReadAsync(cts.Token) || !ch.TryRead(out var first))
                {
                    throw new InvalidOperationException("Expected Gate(3) item 0");
                }
                items.Add(first);
                ScenarioContext.AssertEqual(first, 0, "Gate(3) item 0");

                // While Gate(3) is paused before item 1, Echo("live") must succeed on same connection
                var live = await labConn.InvokeAsync<string>("Echo", "live", cts.Token);
                ScenarioContext.AssertEqual(live, "live", "Concurrent Echo('live') while Gate(3) paused");

                // Release remaining items 1 & 2
                await ctx.HostControl.BarrierAsync("release", name: "gate:1", ct: cts.Token);
                while (await ch.WaitToReadAsync(cts.Token))
                {
                    while (ch.TryRead(out var nextItem)) items.Add(nextItem);
                }
                ScenarioContext.AssertSequenceEqual(items, [0, 1, 2], "Gate(3) full sequence");
            }
            finally
            {
                try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                await ScenarioContext.SafeDisposeAsync(labConn);
            }
        }

        ctx.Emit(caseId, variant, "complete", "server_streams_verified", "pass",
            transport: transport, encoding: encoding);
    }

    // === SR-I06: Upload and duplex ===
    public static async Task RunSrI06Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I06";
        var variant = $"{transport}-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(25));

        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));

        try
        {
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);

            // 1. Interactive bounded channel (cap 5) StreamEcho: "1"->"1" then "2"->"2"
            var inputCh = Channel.CreateBounded<string>(5);
            var outCh = await conn.StreamAsChannelAsync<string>("StreamEcho", inputCh.Reader, cts.Token);
            await inputCh.Writer.WriteAsync("1", cts.Token);
            if (!await outCh.WaitToReadAsync(cts.Token) || !outCh.TryRead(out var r1))
                throw new InvalidOperationException("Missing interactive StreamEcho item 1");
            ScenarioContext.AssertEqual(r1, "1", "StreamEcho interactive 1");

            await inputCh.Writer.WriteAsync("2", cts.Token);
            if (!await outCh.WaitToReadAsync(cts.Token) || !outCh.TryRead(out var r2))
                throw new InvalidOperationException("Missing interactive StreamEcho item 2");
            ScenarioContext.AssertEqual(r2, "2", "StreamEcho interactive 2");

            inputCh.Writer.Complete();
            if (await outCh.WaitToReadAsync(cts.Token))
                throw new InvalidOperationException("Unexpected extra item after StreamEcho completion");

            // 2. IAsyncEnumerable A, B, C, D and empty source
            static async IAsyncEnumerable<string> YieldStrings(string[] vals, [EnumeratorCancellation] CancellationToken token = default)
            {
                foreach (var v in vals)
                {
                    await Task.Yield();
                    token.ThrowIfCancellationRequested();
                    yield return v;
                }
            }

            var abcd = new List<string>();
            await foreach (var item in conn.StreamAsync<string>("StreamEcho", YieldStrings(["A", "B", "C", "D"], cts.Token), cts.Token))
            {
                abcd.Add(item);
            }
            ScenarioContext.AssertSequenceEqual(abcd, ["A", "B", "C", "D"], "StreamEcho ABCD");

            var empty = new List<string>();
            await foreach (var item in conn.StreamAsync<string>("StreamEcho", YieldStrings([], cts.Token), cts.Token))
            {
                empty.Add(item);
            }
            ScenarioContext.AssertSequenceEqual(empty, [], "StreamEcho empty");

            // 3. StreamEchoInt and StreamIAsyncConsumer (0..4)
            static async IAsyncEnumerable<int> YieldInts(int count, [EnumeratorCancellation] CancellationToken token = default)
            {
                for (var i = 0; i < count; i++)
                {
                    await Task.Yield();
                    token.ThrowIfCancellationRequested();
                    yield return i;
                }
            }

            foreach (var intMethod in new[] { "StreamEchoInt", "StreamIAsyncConsumer" })
            {
                var nums = new List<int>();
                await foreach (var n in conn.StreamAsync<int>(intMethod, YieldInts(5, cts.Token), cts.Token))
                {
                    nums.Add(n);
                }
                ScenarioContext.AssertSequenceEqual(nums, [0, 1, 2, 3, 4], intMethod);
            }

            // 4. Concurrent dual uploads without crossing
            var up1 = Channel.CreateBounded<string>(5);
            var up2 = Channel.CreateBounded<string>(5);
            var down1 = await conn.StreamAsChannelAsync<string>("StreamEcho", up1.Reader, cts.Token);
            var down2 = await conn.StreamAsChannelAsync<string>("StreamEcho", up2.Reader, cts.Token);

            var collect1 = Task.Run(async () =>
            {
                var l = new List<string>();
                await foreach (var x in down1.ReadAllAsync(cts.Token)) l.Add(x);
                return l;
            }, cts.Token);
            var collect2 = Task.Run(async () =>
            {
                var l = new List<string>();
                await foreach (var x in down2.ReadAllAsync(cts.Token)) l.Add(x);
                return l;
            }, cts.Token);

            for (var i = 0; i < 4; i++)
            {
                await up1.Writer.WriteAsync($"s1-{i}", cts.Token);
                await up2.Writer.WriteAsync($"s2-{i}", cts.Token);
            }
            up1.Writer.Complete();
            up2.Writer.Complete();

            ScenarioContext.AssertSequenceEqual(await collect1, ["s1-0", "s1-1", "s1-2", "s1-3"], "Concurrent upload 1");
            ScenarioContext.AssertSequenceEqual(await collect2, ["s2-0", "s2-1", "s2-2", "s2-3"], "Concurrent upload 2");
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }

        // 5. /testhub StreamingConcat (a, β, c -> aβc) + faulted upload after 1 item
        var (thConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/testhub"), Transport: transport, Encoding: encoding,
            AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
        try
        {
            await thConn.StartAsync(cts.Token);
            var chOk = Channel.CreateUnbounded<string>();
            var concatTask = thConn.InvokeAsync<string>("StreamingConcat", chOk.Reader, cts.Token);
            await chOk.Writer.WriteAsync("a", cts.Token);
            await chOk.Writer.WriteAsync("β", cts.Token);
            await chOk.Writer.WriteAsync("c", cts.Token);
            chOk.Writer.Complete();
            var concatResult = await concatTask;
            ScenarioContext.AssertEqual(concatResult, "aβc", "StreamingConcat");

            // Faulted upload after 1 item
            var chFault = Channel.CreateUnbounded<string>();
            var faultTask = thConn.InvokeAsync<string>("StreamingConcat", chFault.Reader, cts.Token);
            await chFault.Writer.WriteAsync("first-item", cts.Token);
            await Task.Delay(50, cts.Token);
            chFault.Writer.Complete(new InvalidOperationException("controlled-upload-error"));
            var uploadFailed = false;
            try
            {
                await faultTask;
            }
            catch
            {
                uploadFailed = true;
            }
            if (!uploadFailed)
            {
                throw new InvalidOperationException("Expected StreamingConcat to fail when upload faults after 1 item");
            }
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(thConn);
        }

        ctx.Emit(caseId, variant, "complete", "upload_and_duplex_verified", "pass",
            transport: transport, encoding: encoding);
    }

    // === SR-I07: Cancellation races ===
    public static async Task RunSrI07Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        const string caseId = "SR-I07";
        var variant = $"{transport}-{encoding}";
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(25));

        // 1. Pre-canceled Stream(5) -> no stream starts
        {
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await conn.StartAsync(cts.Token);
                using var preCanceled = new CancellationTokenSource();
                preCanceled.Cancel();
                var canceled = false;
                try
                {
                    await foreach (var _ in conn.StreamAsync<int>("Stream", 5, preCanceled.Token)) { }
                }
                catch (OperationCanceledException)
                {
                    canceled = true;
                }
                if (!canceled) throw new InvalidOperationException("Pre-canceled Stream(5) must throw OperationCanceledException");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
            }
        }

        // 2. Active enumerator cancellation & disposal of Stream(5) and Stream(1000) after item 1
        //    (mirrors upstream StreamAsyncCanBeCanceledThroughGetAsyncEnumerator)
        {
            var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await conn.StartAsync(cts.Token);
                var items = new List<int>();
                using var cancel5 = new CancellationTokenSource();
                var en = conn.StreamAsync<int>("Stream", 5).GetAsyncEnumerator(cancel5.Token);
                try
                {
                    try
                    {
                        while (await en.MoveNextAsync())
                        {
                            items.Add(en.Current);
                            if (items.Count == 2)
                            {
                                cancel5.Cancel();
                                break;
                            }
                        }
                    }
                    catch (OperationCanceledException)
                    {
                    }
                }
                finally
                {
                    await en.DisposeAsync();
                }
                ScenarioContext.AssertSequenceEqual(items, [0, 1], "Stream(5) items before cancellation");

                // Long stream (1000 items) canceled via GetAsyncEnumerator(ct) guarantees CancelInvocationMessage is sent
                var longItems = new List<int>();
                using var cancelLong = new CancellationTokenSource();
                var longEn = conn.StreamAsync<int>("Stream", 1000).GetAsyncEnumerator(cancelLong.Token);
                try
                {
                    try
                    {
                        while (await longEn.MoveNextAsync())
                        {
                            longItems.Add(longEn.Current);
                            if (longItems.Count == 2)
                            {
                                cancelLong.Cancel();
                                break;
                            }
                        }
                    }
                    catch (OperationCanceledException)
                    {
                    }
                }
                finally
                {
                    await longEn.DisposeAsync();
                }
                ScenarioContext.AssertSequenceEqual(longItems, [0, 1], "Stream(1000) items before cancellation");
                var echo = await conn.InvokeAsync<string>("Echo", "post-cancel", cts.Token);
                ScenarioContext.AssertEqual(echo, "post-cancel", "Echo after stream cancel");
                var cancelSent = probe.Frames.Any(f =>
                    f.Direction == "client_to_server" && f.MessageType == "CancelInvocationMessage");
                if (!cancelSent)
                {
                    throw new InvalidOperationException("Expected CancelInvocationMessage on active stream cancellation");
                }
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
            }
        }

        // 3. Interrupted StreamEchoInt upload
        {
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/default"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await conn.StartAsync(cts.Token);
                var disposed = false;
                using var uploadCts = new CancellationTokenSource();

                async IAsyncEnumerable<int> InterruptedUpload([EnumeratorCancellation] CancellationToken token = default)
                {
                    try
                    {
                        for (var i = 0; i < 100; i++)
                        {
                            token.ThrowIfCancellationRequested();
                            yield return i;
                            await Task.Delay(30, token);
                        }
                    }
                    finally
                    {
                        disposed = true;
                    }
                }

                var received = new List<int>();
                try
                {
                    await foreach (var x in conn.StreamAsync<int>("StreamEchoInt", InterruptedUpload(uploadCts.Token), cts.Token))
                    {
                        received.Add(x);
                        if (received.Count == 2)
                        {
                            uploadCts.Cancel();
                        }
                    }
                }
                catch
                {
                    // Expected error/cancellation when upload enumerator cancels
                }
                if (!disposed)
                {
                    throw new InvalidOperationException("Interrupted upload enumerator was not disposed");
                }
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
            }
        }

        // 4 & 5. /lab Gate(5) cancel after item 1, and separate disconnect while paused
        if (ctx.HostControl is not null)
        {
            // Trial 4: cancel after item 1
            var (labConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                await ctx.HostControl.BarrierAsync("arm", name: "gate:2", count: 1, ct: cts.Token);
                await labConn.StartAsync(cts.Token);

                using var streamCts = CancellationTokenSource.CreateLinkedTokenSource(cts.Token);
                var items = new List<int>();
                try
                {
                    await foreach (var x in labConn.StreamAsync<int>("Gate", 5, streamCts.Token))
                    {
                        items.Add(x);
                        if (items.Count == 2)
                        {
                            streamCts.Cancel();
                            break;
                        }
                    }
                }
                catch (OperationCanceledException)
                {
                }
                ScenarioContext.AssertSequenceEqual(items, [0, 1], "Gate(5) canceled after item 1");
                await labConn.InvokeAsync<string>("Echo", "after-gate-cancel", cts.Token);
            }
            finally
            {
                try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                await ScenarioContext.SafeDisposeAsync(labConn);
            }

            // Trial 5: disconnect while Gate(5) is paused
            var (labConn2, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                await ctx.HostControl.BarrierAsync("arm", name: "gate:1", count: 1, ct: cts.Token);
                await labConn2.StartAsync(cts.Token);

                var ch = await labConn2.StreamAsChannelAsync<int>("Gate", 5, cts.Token);
                if (!await ch.WaitToReadAsync(cts.Token) || !ch.TryRead(out var item0) || item0 != 0)
                {
                    throw new InvalidOperationException("Expected Gate(5) item 0 before paused disconnect");
                }
                await labConn2.StopAsync(cts.Token);
            }
            finally
            {
                try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                await ScenarioContext.SafeDisposeAsync(labConn2);
            }
        }

        ctx.Emit(caseId, variant, "complete", "cancellation_races_verified", "pass",
            transport: transport, encoding: encoding, cancelled: true);
    }
}
