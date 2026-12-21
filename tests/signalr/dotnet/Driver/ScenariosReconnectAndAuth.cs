using System.Net;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Client;

namespace Korda.SignalR.Driver;

public static class ScenariosReconnectAndAuth
{
    private static readonly TimeSpan[] BoundedRetryDelays =
    [
        TimeSpan.Zero,
        TimeSpan.FromSeconds(1),
        TimeSpan.FromSeconds(2),
    ];

    /// <summary>Check the logical identity observed before and after a transport replacement.</summary>
    private static void AssertReconnectId(string before, string? after, bool stateful)
    {
        if (string.IsNullOrEmpty(before) || string.IsNullOrEmpty(after) || (before == after) != stateful)
            throw new InvalidOperationException(stateful
                ? "Stateful reconnect changed ConnectionId"
                : "Ordinary reconnect did not allocate a new ConnectionId");
    }

    // === SR-I08: Ordinary reconnect ===
    public static async Task RunSrI08TransportAsync(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        if (ctx.RelayControl is null)
        {
            throw new InvalidOperationException("SR-I08 requires --relay-control-url for transport cuts");
        }
        const string caseId = "SR-I08";
        var variant = $"{transport}-{encoding}";
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(30));

        await ctx.RelayControl.ResetAsync(cts.Token);
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: cts.Token);

        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/lab"),
            Transport: transport,
            Encoding: encoding,
            AccessTokenProvider: tok,
            PrivateCa: ctx.PrivateCa,
            AutomaticReconnectDelays: BoundedRetryDelays,
            StatefulReconnect: false));

        var reconnectingTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var reconnectedTcs = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
        var groupMsgs = new List<string>();
        var beforeWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);

        conn.Reconnecting += _ => { reconnectingTcs.TrySetResult(); return Task.CompletedTask; };
        conn.Reconnected += id => { reconnectedTcs.TrySetResult(id); return Task.CompletedTask; };
        conn.On<string>("GroupValue", v => { lock (groupMsgs) { groupMsgs.Add(v); } beforeWait.TrySetResult(v); });

        try
        {
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);
            var idBefore = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
            await conn.InvokeAsync("Join", "red", cts.Token);
            await conn.InvokeAsync("Publish", "red", "before", cts.Token);
            ScenarioContext.AssertEqual(await beforeWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "before", "GroupValue before cut");

            if (transport == "LongPolling")
            {
                await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                {
                    ["id"] = "sr-i08-lp-fail",
                    ["required"] = true,
                    ["expectedHits"] = 1,
                    ["maxHits"] = 1,
                    ["httpMethod"] = "GET",
                    ["pathContains"] = "/lab",
                    ["action"] = "fail_http",
                    ["httpStatus"] = 502,
                }, cts.Token);
            }
            await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);

            await reconnectingTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
            var idAfter = await reconnectedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
            AssertReconnectId(idBefore, idAfter, stateful: false);
            var serverIdAfter = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
            ScenarioContext.AssertEqual(serverIdAfter, idAfter, "Server ConnectionId after ordinary reconnect");

            // Group membership must NOT transfer
            await conn.InvokeAsync("Publish", "red", "after", cts.Token);
            var barrier = await conn.InvokeAsync<string>("Echo", "group-barrier", cts.Token);
            ScenarioContext.AssertEqual(barrier, "group-barrier", "barrier");
            ScenarioContext.AssertSequenceEqual(groupMsgs, ["before"], "Old red membership must not transfer");

            if (transport == "LongPolling")
            {
                var v = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                if (!v.Ok) throw new InvalidOperationException($"Relay LP cut rule not hit: {v.RawBody}");
            }

            ctx.Emit(caseId, variant, "reconnected", "ordinary_reconnect_verified", "pass",
                transport: transport, encoding: encoding, connectionId: idAfter, faultPhase: "transport_cut");
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
            await ctx.RelayControl.ResetAsync(CancellationToken.None);
        }
    }

    public static async Task RunSrI08EdgeTrialsAsync(ScenarioContext ctx, CancellationToken ct)
    {
        if (ctx.RelayControl is null)
        {
            throw new InvalidOperationException("SR-I08-edges requires --relay-control-url");
        }
        const string caseId = "SR-I08-edges";
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(45));
        var tok = await ctx.CreateTokenProviderAsync("userA", ct: cts.Token);

        // 1. Pending Counted("loss") does NOT replay across ordinary reconnect
        if (ctx.HostControl is not null)
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
            var lossKey = $"loss-{Guid.NewGuid():N}";
            await ctx.HostControl.BarrierAsync("arm", name: $"counted:{lossKey}", count: 1, ct: cts.Token);

            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa,
                AutomaticReconnectDelays: BoundedRetryDelays));
            var reconnectedTcs = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
            conn.Reconnected += id => { reconnectedTcs.TrySetResult(id); return Task.CompletedTask; };
            try
            {
                await conn.StartAsync(cts.Token);
                var pendingCall = conn.InvokeAsync<int>("Counted", lossKey, cts.Token);
                await ctx.HostControl.BarrierAsync("wait", name: $"counted:{lossKey}", timeoutMs: 10000, ct: cts.Token);

                // Cut transport while server handler is paused inside Counted(loss)
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                await ctx.HostControl.BarrierAsync("release", name: $"counted:{lossKey}", ct: cts.Token);

                var pendingFailed = false;
                try { await pendingCall; } catch { pendingFailed = true; }
                if (!pendingFailed) throw new InvalidOperationException("Pending Counted('loss') must fail on ordinary reconnect");

                await reconnectedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                var echo = await conn.InvokeAsync<string>("Echo", "loss-barrier", cts.Token);
                ScenarioContext.AssertEqual(echo, "loss-barrier", "loss-barrier");

                var obs = await ctx.HostControl.GetObservationsAsync(cts.Token);
                var count = obs.Counted is not null && obs.Counted.TryGetValue(lossKey, out var c) ? c : 0;
                ScenarioContext.AssertEqual(count, 1, "Counted('loss') server entry count");
            }
            finally
            {
                try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                await ScenarioContext.SafeDisposeAsync(conn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // 2. All retries denied -> terminal Closed
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa,
                AutomaticReconnectDelays: [TimeSpan.Zero, TimeSpan.FromMilliseconds(200)]));
            var closedTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            conn.Closed += _ => { closedTcs.TrySetResult(); return Task.CompletedTask; };
            try
            {
                await conn.StartAsync(cts.Token);
                await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                {
                    ["id"] = "deny-all-negotiate",
                    ["required"] = true,
                    ["expectedHits"] = 1,
                    ["maxHits"] = -1,
                    ["httpMethod"] = "POST",
                    ["pathContains"] = "/negotiate",
                    ["action"] = "fail_http",
                    ["httpStatus"] = 503,
                }, cts.Token);
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                await closedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                ScenarioContext.AssertEqual(conn.State, HubConnectionState.Disconnected, "State after retries exhausted");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // 3. StopAsync during retry barrier
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa,
                AutomaticReconnectDelays: [TimeSpan.Zero, TimeSpan.FromSeconds(5)]));
            var reconnectingTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var closedTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            conn.Reconnecting += _ => { reconnectingTcs.TrySetResult(); return Task.CompletedTask; };
            conn.Closed += _ => { closedTcs.TrySetResult(); return Task.CompletedTask; };
            try
            {
                await conn.StartAsync(cts.Token);
                await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                {
                    ["id"] = "hold-retry-negotiate",
                    ["required"] = true,
                    ["expectedHits"] = 1,
                    ["maxHits"] = 1,
                    ["httpMethod"] = "POST",
                    ["pathContains"] = "/negotiate",
                    ["action"] = "hold_http",
                    ["barrierName"] = "retry-hold",
                }, cts.Token);
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                await reconnectingTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                await ctx.RelayControl.WaitBarrierAsync("retry-hold", 10000, cts.Token);

                var stopTask = conn.StopAsync(cts.Token);
                await ctx.RelayControl.ReleaseBarrierAsync("retry-hold", "cut", cts.Token);
                await stopTask.WaitAsync(ScenarioContext.StopTimeout, cts.Token);
                await closedTcs.Task.WaitAsync(ScenarioContext.StopTimeout, cts.Token);
                ScenarioContext.AssertEqual(conn.State, HubConnectionState.Disconnected, "State after StopAsync in retry barrier");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // 4. SkipNegotiation WS reconnect (null client ID, server ID changes)
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "DirectWebSockets", Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa,
                AutomaticReconnectDelays: BoundedRetryDelays));
            var reconnectedTcs = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
            conn.Reconnected += id => { reconnectedTcs.TrySetResult(id); return Task.CompletedTask; };
            try
            {
                await conn.StartAsync(cts.Token);
                if (conn.ConnectionId is not null) throw new InvalidOperationException("Direct WS client ConnectionId must be null");
                var srvId1 = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                var recClientId = await reconnectedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                if (recClientId is not null) throw new InvalidOperationException("Direct WS reconnected client ConnectionId must be null");
                var srvId2 = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
                if (srvId2 == srvId1) throw new InvalidOperationException("Direct WS reconnect must create new server ConnectionId");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // 5. Intentional StopAsync schedules zero reconnects
        {
            var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa,
                AutomaticReconnectDelays: BoundedRetryDelays));
            var reconnectingFired = false;
            conn.Reconnecting += _ => { reconnectingFired = true; return Task.CompletedTask; };
            try
            {
                await conn.StartAsync(cts.Token);
                await conn.StopAsync(cts.Token);
                await Task.Delay(300, cts.Token);
                if (reconnectingFired) throw new InvalidOperationException("Intentional StopAsync must schedule zero reconnects");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
            }
        }

        ctx.Emit(caseId, "edges", "complete", "ordinary_reconnect_edges_verified", "pass",
            transport: "WebSockets", encoding: "json");
    }

    // === SR-I09: Stateful WebSocket recovery ===
    public static async Task RunSrI09Async(ScenarioContext ctx, string encoding, CancellationToken ct)
    {
        if (ctx.RelayControl is null)
        {
            throw new InvalidOperationException("SR-I09 requires --relay-control-url for ungraceful TCP cuts and barriers");
        }
        const string caseId = "SR-I09";
        var variant = $"WebSockets-{encoding}";
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(120));
        var tokA = await ctx.CreateTokenProviderAsync("userA", ct: cts.Token);
        var currentPhase = "init";

        try
        {
        // Part A: Echo("before"), detached Echo("during"), resumed Echo("after") + retained red group on SAME logical ID
        currentPhase = "partA-basic-resume";
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa,
                StatefulReconnect: true));

            var reconnectingFired = false;
            conn.Reconnecting += _ => { reconnectingFired = true; return Task.CompletedTask; };
            var groupWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            conn.On<string>("GroupValue", v => groupWait.TrySetResult(v));

            try
            {
                await conn.StartAsync(cts.Token);
                probe.AssertTransportMatched("WebSockets");
                if (!probe.LastUseStatefulReconnect)
                    throw new InvalidOperationException("Expected useStatefulReconnect=true in negotiate response");
                var negBefore = probe.NegotiateCount;
                var idBefore = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);
                await conn.InvokeAsync("Join", "red", cts.Token);
                ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "before", cts.Token), "before", "Echo before");

                await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                {
                    ["id"] = $"hold-ws-replace-{encoding}",
                    ["required"] = true,
                    ["expectedHits"] = 1,
                    ["maxHits"] = 1,
                    ["isWebSocketUpgrade"] = true,
                    ["pathContains"] = "/lab",
                    ["action"] = "hold_http",
                    ["barrierName"] = "sr-i09-replace",
                }, cts.Token);

                var cutCount = await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                if (cutCount < 1) throw new InvalidOperationException("TCP reset affected 0 connections");
                await ctx.RelayControl.WaitBarrierAsync("sr-i09-replace", 10000, cts.Token);

                var duringTask = conn.InvokeAsync<string>("Echo", "during", cts.Token);
                await ctx.RelayControl.ReleaseBarrierAsync("sr-i09-replace", "forward", cts.Token);

                ScenarioContext.AssertEqual(await duringTask.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "during", "Echo during");
                ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "after", cts.Token), "after", "Echo after");
                var idAfter = await conn.InvokeAsync<string>("GetCallerConnectionId", cts.Token);

                AssertReconnectId(idBefore, idAfter, stateful: true);
                probe.AssertHandshake(encoding, 2);
                ScenarioContext.AssertEqual(probe.HandshakeCount, 1, "Resume must not repeat the Hub handshake");
                ScenarioContext.AssertEqual(probe.NegotiateCount, negBefore, "Stateful WS resume must not re-negotiate");
                if (reconnectingFired) throw new InvalidOperationException("Stateful WS resume must not fire ordinary Reconnecting");
                if (probe.InboundSequenceCount < 1 || probe.OutboundSequenceCount < 1)
                    throw new InvalidOperationException($"Expected Sequence in both directions, got in={probe.InboundSequenceCount}, out={probe.OutboundSequenceCount}");

                await conn.InvokeAsync("Publish", "red", "resumed", cts.Token);
                ScenarioContext.AssertEqual(await groupWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "resumed", "Retained red group");

                var verify = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                if (!verify.Ok) throw new InvalidOperationException($"SR-I09 Part A relay verify failed: {verify.RawBody}");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(conn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // Part B: 3 exact Counted("k") cut boundaries + Gate(3) paused after item 0
        if (ctx.HostControl is not null)
        {
            // Boundary 1: Cut BEFORE delivery of Counted("k_before")
            currentPhase = "partB-boundary1-before-delivery";
            {
                await ctx.RelayControl.ResetAsync(cts.Token);
                var key = $"k-before-{encoding}-{Guid.NewGuid():N}";
                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                try
                {
                    await conn.StartAsync(cts.Token);
                    var idBefore = conn.ConnectionId!;
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "cut-before-counted",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["direction"] = "client_to_server",
                        ["messageType"] = 1,
                        ["target"] = "Counted",
                        ["action"] = "cut_before_frame",
                    }, cts.Token);

                    var res = await conn.InvokeAsync<int>("Counted", key, cts.Token);
                    ScenarioContext.AssertEqual(res, 1, "Cut-before-delivery Counted result");
                    ScenarioContext.AssertEqual(conn.ConnectionId, idBefore, "Same ID after cut-before-delivery");
                    var obs = await ctx.HostControl.GetObservationsAsync(cts.Token);
                    var entries = obs.Counted is not null && obs.Counted.TryGetValue(key, out var c) ? c : 0;
                    ScenarioContext.AssertEqual(entries, 1, "Cut-before-delivery entry count");
                    var verify = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                    if (!verify.Ok) throw new InvalidOperationException($"Boundary 1 relay rule missed: {verify.RawBody}");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }

            // Boundary 2: Cut AFTER entry BEFORE server Ack
            currentPhase = "partB-boundary2-after-entry-before-ack";
            {
                await ctx.RelayControl.ResetAsync(cts.Token);
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                var key = $"k-after-entry-{encoding}-{Guid.NewGuid():N}";
                await ctx.HostControl.BarrierAsync("arm", name: $"counted:{key}", count: 1, ct: cts.Token);

                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                try
                {
                    await conn.StartAsync(cts.Token);
                    var idBefore = conn.ConnectionId!;

                    // Hold server->client Ack so the cut occurs strictly BEFORE Ack reaches client
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "hold-s2c-ack",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["direction"] = "server_to_client",
                        ["messageType"] = 8,
                        ["action"] = "hold_ack",
                        ["barrierName"] = "s2c-ack-hold",
                    }, cts.Token);

                    var countedTask = conn.InvokeAsync<int>("Counted", key, cts.Token);
                    await ctx.HostControl.BarrierAsync("wait", name: $"counted:{key}", timeoutMs: 10000, ct: cts.Token);
                    await ctx.RelayControl.WaitBarrierAsync("s2c-ack-hold", 10000, cts.Token);

                    // Release the held Ack by cutting the connection (so Ack is never delivered before resume!)
                    await ctx.RelayControl.ReleaseBarrierAsync("s2c-ack-hold", "cut", cts.Token);
                    await ctx.HostControl.BarrierAsync("release", name: $"counted:{key}", ct: cts.Token);

                    var res = await countedTask.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                    ScenarioContext.AssertEqual(res, 1, "Cut-after-entry-before-Ack Counted result");
                    ScenarioContext.AssertEqual(conn.ConnectionId, idBefore, "Same ID after boundary 2");
                    var obs = await ctx.HostControl.GetObservationsAsync(cts.Token);
                    var entries = obs.Counted is not null && obs.Counted.TryGetValue(key, out var c) ? c : 0;
                    ScenarioContext.AssertEqual(entries, 1, "Cut-after-entry-before-Ack must execute handler ONCE");
                    var verify = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                    if (!verify.Ok) throw new InvalidOperationException($"Boundary 2 relay rule missed: {verify.RawBody}");
                }
                finally
                {
                    try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }

            // Boundary 3: Cut AFTER server Ack BEFORE Completion reply
            currentPhase = "partB-boundary3-after-ack-before-reply";
            {
                await ctx.RelayControl.ResetAsync(cts.Token);
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                var key = $"k-after-ack-{encoding}-{Guid.NewGuid():N}";
                await ctx.HostControl.BarrierAsync("arm", name: $"counted:{key}", count: 1, ct: cts.Token);

                var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                try
                {
                    await conn.StartAsync(cts.Token);
                    var idBefore = conn.ConnectionId!;
                    var acksBefore = probe.InboundAckCount;

                    var countedTask = conn.InvokeAsync<int>("Counted", key, cts.Token);
                    await ctx.HostControl.BarrierAsync("wait", name: $"counted:{key}", timeoutMs: 10000, ct: cts.Token);

                    // Wait for server's periodic 1s Ack to reach the client before cutting the Completion reply
                    var ackDeadline = DateTime.UtcNow.AddSeconds(5);
                    while (probe.InboundAckCount <= acksBefore && DateTime.UtcNow < ackDeadline)
                    {
                        await Task.Delay(50, cts.Token);
                    }
                    if (probe.InboundAckCount <= acksBefore)
                    {
                        throw new InvalidOperationException("Did not observe server Ack before boundary 3 cut");
                    }

                    // Cut right before the server's Completion frame is delivered to client
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "cut-before-completion",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["direction"] = "server_to_client",
                        ["messageType"] = 3,
                        ["action"] = "cut_before_frame",
                    }, cts.Token);

                    await ctx.HostControl.BarrierAsync("release", name: $"counted:{key}", ct: cts.Token);
                    var res = await countedTask.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                    ScenarioContext.AssertEqual(res, 1, "Cut-after-Ack-before-reply Counted result");
                    ScenarioContext.AssertEqual(conn.ConnectionId, idBefore, "Same ID after boundary 3");
                    var obs = await ctx.HostControl.GetObservationsAsync(cts.Token);
                    var entries = obs.Counted is not null && obs.Counted.TryGetValue(key, out var c) ? c : 0;
                    ScenarioContext.AssertEqual(entries, 1, "Cut-after-Ack-before-reply must execute handler ONCE");
                    var verify = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                    if (!verify.Ok) throw new InvalidOperationException($"Boundary 3 relay rule missed: {verify.RawBody}");
                }
                finally
                {
                    try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }

            // Gate(3) paused after item 0 -> cut TCP -> release -> client gets [0, 1, 2] exactly once
            currentPhase = "partB-gate3-resume";
            {
                await ctx.RelayControl.ResetAsync(cts.Token);
                await ctx.HostControl.BarrierAsync("reset", ct: cts.Token);
                await ctx.HostControl.BarrierAsync("arm", name: "gate:1", count: 1, ct: cts.Token);

                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                try
                {
                    await conn.StartAsync(cts.Token);
                    var idBefore = conn.ConnectionId!;
                    var ch = await conn.StreamAsChannelAsync<int>("Gate", 3, cts.Token);
                    var items = new List<int>();
                    if (!await ch.WaitToReadAsync(cts.Token) || !ch.TryRead(out var item0))
                        throw new InvalidOperationException("Missing Gate(3) item 0");
                    items.Add(item0);

                    await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                    await Task.Delay(200, cts.Token);
                    await ctx.HostControl.BarrierAsync("release", name: "gate:1", ct: cts.Token);

                    while (await ch.WaitToReadAsync(cts.Token))
                    {
                        while (ch.TryRead(out var x)) items.Add(x);
                    }
                    ScenarioContext.AssertSequenceEqual(items, [0, 1, 2], "Gate(3) resumed sequence");
                    ScenarioContext.AssertEqual(conn.ConnectionId, idBefore, "Same ID after Gate(3) resume");
                }
                finally
                {
                    try { await ctx.HostControl.BarrierAsync("reset", ct: CancellationToken.None); } catch { }
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }
        }

        // Part C: Negative replacements (userB, expired window, after Abort)
        {
            // 1. After server Abort() -> no stateful reconnect attempted
            currentPhase = "partC-after-abort";
            await ctx.RelayControl.ResetAsync(cts.Token);
            var (abortConn, abortProbe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
            var closedTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            abortConn.Closed += _ => { closedTcs.TrySetResult(); return Task.CompletedTask; };
            try
            {
                await abortConn.StartAsync(cts.Token);
                var wsBefore = abortProbe.WebSocketFactoryCalls;
                try { await abortConn.InvokeAsync("Abort", cts.Token); } catch { }
                await closedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                await Task.Delay(300, cts.Token);
                ScenarioContext.AssertEqual(abortProbe.WebSocketFactoryCalls, wsBefore, "Server Abort must not trigger stateful WS replacement");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(abortConn);
            }

            // 2. Replacement with userB token -> rejected
            if (ctx.HostControl is not null)
            {
                currentPhase = "partC-userB-replacement";
                await ctx.RelayControl.ResetAsync(cts.Token);
                var tokAVal = (await ctx.HostControl.MintTokenAsync("userA", ct: cts.Token)).Token;
                var tokBVal = (await ctx.HostControl.MintTokenAsync("userB", ct: cts.Token)).Token;
                var useUserB = false;

                var (userSwapConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: () => Task.FromResult<string?>(useUserB ? tokBVal : tokAVal),
                    PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                var swapClosed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
                userSwapConn.Closed += _ => { swapClosed.TrySetResult(); return Task.CompletedTask; };
                try
                {
                    await userSwapConn.StartAsync(cts.Token);
                    useUserB = true;
                    await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                    await swapClosed.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                    ScenarioContext.AssertEqual(userSwapConn.State, HubConnectionState.Disconnected, "Replacement with userB must be rejected");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(userSwapConn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }

                // 3. Replacement after expired attachment window (>15s DisconnectTimeout) -> rejected
                currentPhase = "partC-expired-window";
                await ctx.RelayControl.ResetAsync(cts.Token);
                var (expConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/lab"), Transport: "WebSockets", Encoding: encoding,
                    AccessTokenProvider: tokA, PrivateCa: ctx.PrivateCa, StatefulReconnect: true));
                var expClosed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
                expConn.Closed += _ => { expClosed.TrySetResult(); return Task.CompletedTask; };
                try
                {
                    await expConn.StartAsync(cts.Token);
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "hold-past-window",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["isWebSocketUpgrade"] = true,
                        ["pathContains"] = "/lab",
                        ["action"] = "hold_http",
                        ["barrierName"] = "expire-window",
                    }, cts.Token);
                    await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                    await ctx.RelayControl.WaitBarrierAsync("expire-window", 10000, cts.Token);
                    // Wait 18s (> 15s SR-HTTP / Kestrel DisconnectTimeout + heartbeat sweep)
                    await Task.Delay(TimeSpan.FromSeconds(18), cts.Token);
                    await ctx.RelayControl.ReleaseBarrierAsync("expire-window", "forward", cts.Token);
                    await expClosed.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                    ScenarioContext.AssertEqual(expConn.State, HubConnectionState.Disconnected, "Expired attachment window replacement must fail");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(expConn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }
        }

        ctx.Emit(caseId, variant, "complete", "stateful_ws_recovery_verified", "pass",
            transport: "WebSockets", encoding: encoding, hubVersion: 2);
        }
        catch (Exception ex) when (ex is not InvalidOperationException || !ex.Message.StartsWith($"[{currentPhase}]", StringComparison.Ordinal))
        {
            throw new InvalidOperationException($"[{currentPhase}] {ex.Message}", ex);
        }
    }

    // === SR-I10: Authentication changes ===
    public static async Task RunSrI10Async(ScenarioContext ctx, string transport, string encoding, CancellationToken ct)
    {
        if (ctx.HostControl is null)
        {
            throw new InvalidOperationException("SR-I10 requires --control-url to mint scoped and expiring tokens");
        }
        const string caseId = "SR-I10";
        var variant = $"{transport}-{encoding}";
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(45));

        var currentSub = "userA";
        var currentScopes = new[] { "protected", "chat" };
        var currentLifetime = 300;
        Task<string?> MintCurrentAsync() => Task.Run(async () =>
        {
            var m = await ctx.HostControl.MintTokenAsync(currentSub, "tenant1", currentScopes, currentLifetime, cts.Token);
            return (string?)m.Token;
        });

        // 1. Manual refresh, scope drop/restore, 403 userB rejection preserving userA SendToUser("userA","after")
        var (conn, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
            Url: ctx.HubUrl("/authRefreshHub"),
            Transport: transport,
            Encoding: encoding,
            AccessTokenProvider: MintCurrentAsync,
            PrivateCa: ctx.PrivateCa,
            AutomaticReconnectDelays: BoundedRetryDelays,
            EnableAuthRefresh: true,
            AutoAuthRefresh: false));

        var receivedWait = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        conn.On<string>("Receive", msg => receivedWait.TrySetResult(msg));
        var reconnectedTcs = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
        conn.Reconnected += id => { reconnectedTcs.TrySetResult(id); return Task.CompletedTask; };

        // Finish the current GET at the server, then hold its response until the explicit refresh has
        // updated the client's credential cache or the relay is armed for exactly the next GET.
        async Task<T> BetweenPollsAsync<T>(Func<Task<T>> action, bool disconnect = false)
        {
            if (transport != "LongPolling") return await action();
            var reached = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            Interlocked.Exchange(ref probe.BeforeNextPoll, token =>
            {
                reached.TrySetResult();
                return resume.Task.WaitAsync(token);
            });
            Task<string>? echo = null;
            try
            {
                if (disconnect)
                    // A push wakes the pending poll without leaving an invocation awaiting completion at the cut.
                    await conn.SendAsync("SendToUser", "userA", "wake-poll", cts.Token);
                else
                    echo = conn.InvokeAsync<string>("Echo", "poll-boundary", cts.Token);
                await reached.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                return await action();
            }
            finally
            {
                Interlocked.Exchange(ref probe.BeforeNextPoll, null);
                resume.TrySetResult();
                if (echo is not null)
                    ScenarioContext.AssertEqual(await echo, "poll-boundary", "Echo across explicit refresh");
            }
        }

        try
        {
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);
            var id1 = conn.ConnectionId!;

            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "hello", cts.Token), "hello", "Echo hello");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected initial");

            var ttl = await BetweenPollsAsync(() => conn.RefreshAuthenticationAsync(cts.Token));
            if (!ttl.HasValue || ttl.Value <= TimeSpan.Zero)
                throw new InvalidOperationException($"Expected positive token TTL from RefreshAuthenticationAsync, got {ttl}");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "world", cts.Token), "world", "Echo world");

            // Drop protected scope -> ScopeProtected fails while Echo works
            currentScopes = ["chat"];
            await BetweenPollsAsync(() => conn.RefreshAuthenticationAsync(cts.Token));
            var scopeDenied = false;
            try { await conn.InvokeAsync<string>("ScopeProtected", cts.Token); } catch (HubException) { scopeDenied = true; }
            if (!scopeDenied) throw new InvalidOperationException("Expected ScopeProtected to fail after removing scope");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "alive", cts.Token), "alive", "Echo alive without scope");

            // Restore protected scope -> ScopeProtected succeeds
            currentScopes = ["protected", "chat"];
            await BetweenPollsAsync(() => conn.RefreshAuthenticationAsync(cts.Token));
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected restored");

            // UserB rejection (403) preserving userA SendToUser("userA","after")
            var userBRejected = false;
            try
            {
                await BetweenPollsAsync(async () =>
                {
                    currentSub = "userB";
                    try { return await conn.RefreshAuthenticationAsync(cts.Token); }
                    finally { currentSub = "userA"; }
                });
            }
            catch (HttpRequestException ex) when (ex.StatusCode == HttpStatusCode.Forbidden) { userBRejected = true; }
            if (!userBRejected) throw new InvalidOperationException("Expected userB refresh to be rejected with 403");
            if (!probe.RefreshStatuses.Contains(HttpStatusCode.Forbidden))
                throw new InvalidOperationException("Expected HTTP 403 status on userB refresh");

            await conn.InvokeAsync("SendToUser", "userA", "after", cts.Token);
            ScenarioContext.AssertEqual(await receivedWait.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token), "after", "SendToUser('userA','after')");

            // Post-ordinary-reconnect refresh (when relay available)
            if (ctx.RelayControl is not null)
            {
                await ctx.RelayControl.ResetAsync(cts.Token);
                if (transport == "LongPolling")
                {
                    await BetweenPollsAsync(() => ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "auth-lp-cut",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["httpMethod"] = "GET",
                        ["pathContains"] = "/authRefreshHub",
                        ["action"] = "fail_http",
                        ["httpStatus"] = 502,
                    }, cts.Token), disconnect: true);
                }
                else
                {
                    await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                }
                var id2 = await reconnectedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                if (string.IsNullOrEmpty(id2) || id2 == id1)
                    throw new InvalidOperationException("Expected new ConnectionId on ordinary reconnect");
                if (transport == "LongPolling")
                {
                    var verified = await ctx.RelayControl.VerifyRulesAsync(cts.Token);
                    var rule = verified.RawBody.GetProperty("rules").EnumerateArray().Single();
                    if (!verified.Ok || rule.GetProperty("id").GetString() != "auth-lp-cut" ||
                        rule.GetProperty("hitCount").GetInt32() != 1)
                        throw new InvalidOperationException("Expected one failed SR-I10 poll");
                    var events = (await ctx.RelayControl.GetEventsAsync(cts.Token)).GetProperty("events").EnumerateArray().ToArray();
                    var fault = events.Single(e => e.GetProperty("kind").GetString() == "fault_applied");
                    var negotiate = events.First(e => e.GetProperty("target").GetString() == "POST /authRefreshHub/negotiate");
                    if (events.Any(e => e.GetProperty("kind").GetString() == "manual_cut") ||
                        fault.GetProperty("seq").GetInt64() >= negotiate.GetProperty("seq").GetInt64())
                        throw new InvalidOperationException("Expected the failed poll alone to trigger ordinary reconnect");
                }
                var ttlAfterRec = await BetweenPollsAsync(() => conn.RefreshAuthenticationAsync(cts.Token));
                if (!ttlAfterRec.HasValue || ttlAfterRec.Value <= TimeSpan.Zero)
                    throw new InvalidOperationException("Expected positive TTL on refresh after ordinary reconnect");
                ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected post-reconnect");
                await ctx.RelayControl.ResetAsync(cts.Token);
            }
        }
        finally
        {
            await ScenarioContext.SafeDisposeAsync(conn);
        }

        // 2. Post-WS-stateful-resume refresh (for WebSockets)
        if (transport == "WebSockets" && ctx.RelayControl is not null)
        {
            await ctx.RelayControl.ResetAsync(cts.Token);
            currentSub = "userA";
            currentScopes = ["chat"];
            var (wsConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/authRefreshHub"), Transport: "WebSockets", Encoding: encoding,
                AccessTokenProvider: MintCurrentAsync, PrivateCa: ctx.PrivateCa,
                StatefulReconnect: true, EnableAuthRefresh: true, AutoAuthRefresh: false));
            try
            {
                await wsConn.StartAsync(cts.Token);
                var idBefore = wsConn.ConnectionId!;
                var deniedInitially = false;
                try { await wsConn.InvokeAsync<string>("ScopeProtected", cts.Token); } catch (HubException) { deniedInitially = true; }
                if (!deniedInitially) throw new InvalidOperationException("Expected ScopeProtected denied initially");

                // Upgrade scope and trigger stateful WS replacement
                currentScopes = ["protected", "chat"];
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                await Task.Delay(300, cts.Token);
                ScenarioContext.AssertEqual(await wsConn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected after WS resume");
                ScenarioContext.AssertEqual(wsConn.ConnectionId, idBefore, "Same ID after WS resume auth update");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(wsConn);
                await ctx.RelayControl.ResetAsync(CancellationToken.None);
            }
        }

        // 3. Automatic refresh + denied renewal blocking post-expiry calls
        {
            var allowMint = true;
            var autoRefreshedTcs = new TaskCompletionSource<TimeSpan?>(TaskCreationOptions.RunContinuationsAsynchronously);
            var closedTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var (autoConn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/authRefreshHub"), Transport: transport, Encoding: encoding,
                AccessTokenProvider: async () =>
                {
                    if (!allowMint) throw new InvalidOperationException("renewal-denied");
                    var m = await ctx.HostControl.MintTokenAsync("userA", "tenant1", ["protected", "chat"], 4, cts.Token);
                    return m.Token;
                },
                PrivateCa: ctx.PrivateCa,
                EnableAuthRefresh: true,
                AutoAuthRefresh: true,
                RefreshBeforeExpiration: TimeSpan.FromSeconds(2)));
            autoConn.AuthenticationRefreshed += ev => { autoRefreshedTcs.TrySetResult(ev.NewTokenLifetime); return Task.CompletedTask; };
            autoConn.Closed += _ => { closedTcs.TrySetResult(); return Task.CompletedTask; };
            try
            {
                await autoConn.StartAsync(cts.Token);
                var autoTtl = await autoRefreshedTcs.Task.WaitAsync(TimeSpan.FromSeconds(10), cts.Token);
                if (!autoTtl.HasValue || autoTtl.Value <= TimeSpan.Zero)
                    throw new InvalidOperationException("Automatic refresh did not return positive TTL");
                ScenarioContext.AssertEqual(await autoConn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "Post-auto-refresh ScopeProtected");

                allowMint = false;
                await closedTcs.Task.WaitAsync(TimeSpan.FromSeconds(10), cts.Token);
                var postExpiryBlocked = false;
                try { await autoConn.InvokeAsync<string>("ScopeProtected", cts.Token); } catch { postExpiryBlocked = true; }
                if (!postExpiryBlocked) throw new InvalidOperationException("Expected post-expiry invocation to be blocked");
            }
            finally
            {
                await ScenarioContext.SafeDisposeAsync(autoConn);
            }
        }

        ctx.Emit(caseId, variant, "complete", "auth_refresh_verified", "pass",
            transport: transport, encoding: encoding);
    }

    // === SR-I12: Negative controls ===
    public static async Task<List<CaseOutcome>> RunSrI12NegativeControlsAsync(ScenarioContext ctx, CancellationToken ct)
    {
        var outcomes = new List<CaseOutcome>();

        async Task RunControlAsync(string name, Func<Task> fn)
        {
            var sw = System.Diagnostics.Stopwatch.StartNew();
            try
            {
                await fn();
                ctx.Emit("SR-I12", name, "negative-control", "defect_detected", "pass", faultPhase: name);
                outcomes.Add(new CaseOutcome("SR-I12", name, "control", "control", true, true, null, sw.ElapsedMilliseconds));
            }
            catch (Exception ex)
            {
                ctx.Emit("SR-I12", name, "negative-control", "defect_missed", "fail",
                    faultPhase: name, errorClass: SecretRedactor.ClassifyError(ex));
                outcomes.Add(new CaseOutcome("SR-I12", name, "control", "control", false, true, SecretRedactor.Redact(ex.Message), sw.ElapsedMilliseconds));
            }
        }

        var relay = ctx.RelayControl ?? throw new InvalidOperationException("SR-I12 requires --relay-control-url");
        var host = ctx.HostControl ?? throw new InvalidOperationException("SR-I12 requires --control-url");

        // Compare a valid observation against one deliberately incorrect expectation.
        static void ExpectMismatch(Action check)
        {
            try { check(); }
            catch (InvalidOperationException) { return; }
            throw new InvalidOperationException("The altered expectation was accepted");
        }

        await RunControlAsync("wrong-host-challenge", async () =>
        {
            var actual = await host.GetChallengeAsync(ct);
            IntegrityVerifier.VerifyHostChallenge(actual, ctx.Options.ExpectedRole, ctx.Options.ExpectedPid,
                ctx.Options.ExpectedChallenge, ctx.Options.ExpectedRunNonce, ctx.Options.ExpectedProfile);
            var wrongRole = actual.Role == "reference-host" ? "java-host" : "reference-host";
            ExpectMismatch(() => IntegrityVerifier.VerifyHostChallenge(actual, wrongRole, actual.Pid,
                actual.Challenge, actual.RunNonce, actual.Profile));
        });

        // Each trial owns one live connection. Prove the selected transport and a clean round trip before injection.
        async Task WithConnectionAsync(string transport, Func<HubConnection, ConnectionProbe, CancellationToken, Task> run)
        {
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
            deadline.CancelAfter(ScenarioContext.OrdinaryTimeout);
            var token = deadline.Token;
            await relay.ResetAsync(token);
            var tok = await ctx.CreateTokenProviderAsync("userA", ct: token);
            var (connection, probe) = ConnectionFactory.Build(new ConnectionBuildOptions(
                Url: ctx.HubUrl("/default"), Transport: transport, Encoding: "json",
                AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
            try
            {
                await connection.StartAsync(token);
                ScenarioContext.AssertEqual(await connection.InvokeAsync<string>("Echo", "clean", token), "clean", "Control Echo");
                probe.AssertTransportMatched(transport);
                await run(connection, probe, token);
            }
            finally
            {
                try { await connection.DisposeAsync().AsTask().WaitAsync(ScenarioContext.StopTimeout); }
                finally { await relay.ResetAsync(CancellationToken.None); }
            }
        }

        await RunControlAsync("missed-relay-barrier", () => WithConnectionAsync("WebSockets", async (conn, _, token) =>
        {
            const string id = "never-matched-rule";
            await relay.AddRuleAsync(new Dictionary<string, object?>
            {
                ["id"] = id, ["required"] = true, ["expectedHits"] = 1,
                ["messageType"] = 1, ["target"] = "NeverInvoked", ["action"] = "drop_frame",
            }, token);
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "probe", token), "probe", "Unaffected Echo");
            var verify = await relay.VerifyRulesAsync(token);
            var missed = verify.RawBody.GetProperty("missedRules").EnumerateArray().Single();
            if (verify.Ok || missed.GetProperty("id").GetString() != id || missed.GetProperty("hitCount").GetInt32() != 0)
                throw new InvalidOperationException("Relay failed to identify the missed rule");
        }));

        // Require exactly one hit on the intended frame, even when the observed client error matches.
        async Task InjectAsync(string id, string action, int messageType, Func<HubConnection, CancellationToken, Task> check)
        {
            await WithConnectionAsync("WebSockets", async (conn, _, token) =>
            {
                var rule = new Dictionary<string, object?>
                {
                    ["id"] = id, ["required"] = true, ["expectedHits"] = 1, ["maxHits"] = 1,
                    ["direction"] = "server_to_client", ["messageType"] = messageType, ["action"] = action,
                };
                if (action == "corrupt_frame") rule["corruptMode"] = "bad_json";
                await relay.AddRuleAsync(rule, token);
                await check(conn, token);
                var verify = await relay.VerifyRulesAsync(token);
                var actual = verify.RawBody.GetProperty("rules").EnumerateArray().Single();
                if (!verify.Ok || actual.GetProperty("id").GetString() != id || actual.GetProperty("hitCount").GetInt32() != 1)
                    throw new InvalidOperationException($"Expected one hit on {id}");
            });
        }

        await RunControlAsync("corrupt-response", () => InjectAsync("corrupt-echo-reply", "corrupt_frame", 3, async (conn, token) =>
        {
            try { await conn.InvokeAsync<string>("Echo", "bad-json", token); }
            catch (InvalidDataException) { return; }
            throw new InvalidOperationException("Corrupt response was accepted");
        }));

        await RunControlAsync("lost-completion", () => InjectAsync("drop-echo-completion", "drop_frame", 3, async (conn, token) =>
        {
            using var call = CancellationTokenSource.CreateLinkedTokenSource(token);
            call.CancelAfter(TimeSpan.FromSeconds(2));
            try { await conn.InvokeAsync<string>("Echo", "drop-me", call.Token); }
            catch (OperationCanceledException) when (call.IsCancellationRequested && !token.IsCancellationRequested)
            {
                ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "live", token), "live", "Echo after loss");
                return;
            }
            throw new InvalidOperationException("Lost completion unexpectedly returned");
        }));

        await RunControlAsync("repeated-stream-item", () => InjectAsync("dup-stream-item", "duplicate_frame", 2, async (conn, token) =>
        {
            var items = new List<int>();
            await foreach (var x in conn.StreamAsync<int>("Stream", 3, token)) items.Add(x);
            ScenarioContext.AssertSequenceEqual(items, [0, 0, 1, 2], "Injected duplicate");
            ExpectMismatch(() => ScenarioContext.AssertSequenceEqual(items, [0, 1, 2], "Stream(3)"));
        }));

        await RunControlAsync("wrong-id-continuity", () => WithConnectionAsync("WebSockets", async (conn, _, token) =>
        {
            var before = await conn.InvokeAsync<string>("GetCallerConnectionId", token);
            await conn.StopAsync(token);
            await conn.StartAsync(token);
            var after = await conn.InvokeAsync<string>("GetCallerConnectionId", token);
            AssertReconnectId(before, after, stateful: false);
            ExpectMismatch(() => AssertReconnectId(before, before, stateful: false));
            ExpectMismatch(() => AssertReconnectId(before, after, stateful: true));
        }));

        await RunControlAsync("wrong-codec", () => WithConnectionAsync("WebSockets", (_, probe, _) =>
        {
            probe.AssertHandshake("json", 1);
            ExpectMismatch(() => probe.AssertHandshake("messagepack", 1));
            return Task.CompletedTask;
        }));

        await RunControlAsync("silently-downgraded-transport", () => WithConnectionAsync("LongPolling", (_, probe, _) =>
        {
            ExpectMismatch(() => probe.AssertTransportMatched("WebSockets"));
            return Task.CompletedTask;
        }));

        return outcomes;
    }
}
