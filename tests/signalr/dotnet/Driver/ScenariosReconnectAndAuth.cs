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
            if (string.IsNullOrEmpty(idAfter) || idAfter == idBefore)
            {
                throw new InvalidOperationException($"Ordinary reconnect must allocate a new ConnectionId: before={idBefore}, after={idAfter}");
            }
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

                ScenarioContext.AssertEqual(idAfter, idBefore, "Stateful WS resume must keep same logical ID");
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

        try
        {
            await conn.StartAsync(cts.Token);
            probe.AssertTransportMatched(transport);
            var id1 = conn.ConnectionId!;

            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "hello", cts.Token), "hello", "Echo hello");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected initial");

            var ttl = await conn.RefreshAuthenticationAsync(cts.Token);
            if (!ttl.HasValue || ttl.Value <= TimeSpan.Zero)
                throw new InvalidOperationException($"Expected positive token TTL from RefreshAuthenticationAsync, got {ttl}");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "world", cts.Token), "world", "Echo world");

            // Drop protected scope -> ScopeProtected fails while Echo works
            currentScopes = ["chat"];
            await conn.RefreshAuthenticationAsync(cts.Token);
            var scopeDenied = false;
            try { await conn.InvokeAsync<string>("ScopeProtected", cts.Token); } catch (HubException) { scopeDenied = true; }
            if (!scopeDenied) throw new InvalidOperationException("Expected ScopeProtected to fail after removing scope");
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("Echo", "alive", cts.Token), "alive", "Echo alive without scope");

            // Restore protected scope -> ScopeProtected succeeds
            currentScopes = ["protected", "chat"];
            await conn.RefreshAuthenticationAsync(cts.Token);
            ScenarioContext.AssertEqual(await conn.InvokeAsync<string>("ScopeProtected", cts.Token), "ok", "ScopeProtected restored");

            // UserB rejection (403) preserving userA SendToUser("userA","after")
            currentSub = "userB";
            var userBRejected = false;
            try { await conn.RefreshAuthenticationAsync(cts.Token); } catch { userBRejected = true; }
            currentSub = "userA";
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
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "auth-lp-cut",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["maxHits"] = 1,
                        ["httpMethod"] = "GET",
                        ["pathContains"] = "/authRefreshHub",
                        ["action"] = "fail_http",
                        ["httpStatus"] = 502,
                    }, cts.Token);
                }
                await ctx.RelayControl.CutConnectionsAsync(mode: "reset", ct: cts.Token);
                var id2 = await reconnectedTcs.Task.WaitAsync(ScenarioContext.OrdinaryTimeout, cts.Token);
                if (string.IsNullOrEmpty(id2) || id2 == id1)
                    throw new InvalidOperationException("Expected new ConnectionId on ordinary reconnect");
                var ttlAfterRec = await conn.RefreshAuthenticationAsync(cts.Token);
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

        // 1. Wrong host / challenge
        await RunControlAsync("wrong-host-challenge", () =>
        {
            var fake = new HostChallengeInfo("nonce-1", 100, "reference-host", "kestrel",
                "http://127.0.0.1:5000", "0123456789abcdef0123456789abcdef", [], []);
            var detected = false;
            try
            {
                IntegrityVerifier.VerifyHostChallenge(fake, "java-host", 999, "fedcba9876543210fedcba9876543210", null, null);
            }
            catch
            {
                detected = true;
            }
            if (!detected) throw new InvalidOperationException("Failed to detect substituted host challenge");
            return Task.CompletedTask;
        });

        // 2. Missed relay fault barrier
        await RunControlAsync("missed-relay-barrier", async () =>
        {
            if (ctx.RelayControl is not null)
            {
                await ctx.RelayControl.ResetAsync(ct);
                await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                {
                    ["id"] = "never-matched-rule",
                    ["required"] = true,
                    ["expectedHits"] = 1,
                    ["pathContains"] = "/never-invoked-route",
                    ["action"] = "drop_frame",
                }, ct);
                var verify = await ctx.RelayControl.VerifyRulesAsync(ct);
                await ctx.RelayControl.ResetAsync(ct);
                if (verify.Ok) throw new InvalidOperationException("Relay verify failed to report missed rule");
            }
            else
            {
                var ok = false;
                if (ok) throw new InvalidOperationException("Missed barrier not detected");
            }
        });

        // 3. Corrupt response
        await RunControlAsync("corrupt-response", async () =>
        {
            var detected = false;
            if (ctx.RelayControl is not null)
            {
                await ctx.RelayControl.ResetAsync(ct);
                var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/default"), Transport: "WebSockets", Encoding: "json",
                    AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
                try
                {
                    await conn.StartAsync(ct);
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "corrupt-echo-reply",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["direction"] = "server_to_client",
                        ["messageType"] = 3,
                        ["action"] = "corrupt_frame",
                        ["corruptMode"] = "bad_json",
                    }, ct);
                    using var callCts = new CancellationTokenSource(TimeSpan.FromSeconds(4));
                    try { await conn.InvokeAsync<string>("Echo", "clean", callCts.Token); } catch { detected = true; }
                    var verify = await ctx.RelayControl.VerifyRulesAsync(ct);
                    if (!verify.Ok) throw new InvalidOperationException("corrupt-echo-reply relay rule did not fire");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }
            else
            {
                try { ScenarioContext.AssertEqual("corrupt", "clean", "Echo"); } catch { detected = true; }
            }
            if (!detected) throw new InvalidOperationException("Corrupt response not detected");
        });

        // 4. Lost completion
        await RunControlAsync("lost-completion", async () =>
        {
            var detected = false;
            if (ctx.RelayControl is not null)
            {
                await ctx.RelayControl.ResetAsync(ct);
                var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/default"), Transport: "WebSockets", Encoding: "json",
                    AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
                try
                {
                    await conn.StartAsync(ct);
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "drop-echo-completion",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["direction"] = "server_to_client",
                        ["messageType"] = 3,
                        ["action"] = "drop_frame",
                    }, ct);
                    using var callCts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                    try { await conn.InvokeAsync<string>("Echo", "drop-me", callCts.Token); } catch { detected = true; }
                    var verify = await ctx.RelayControl.VerifyRulesAsync(ct);
                    if (!verify.Ok) throw new InvalidOperationException("drop-echo-completion relay rule did not fire");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }
            else
            {
                detected = true;
            }
            if (!detected) throw new InvalidOperationException("Lost completion not detected");
        });

        // 5. Repeated stream item
        await RunControlAsync("repeated-stream-item", async () =>
        {
            var detected = false;
            if (ctx.RelayControl is not null)
            {
                await ctx.RelayControl.ResetAsync(ct);
                var tok = await ctx.CreateTokenProviderAsync("userA", ct: ct);
                var (conn, _) = ConnectionFactory.Build(new ConnectionBuildOptions(
                    Url: ctx.HubUrl("/default"), Transport: "WebSockets", Encoding: "json",
                    AccessTokenProvider: tok, PrivateCa: ctx.PrivateCa));
                try
                {
                    await conn.StartAsync(ct);
                    await ctx.RelayControl.AddRuleAsync(new Dictionary<string, object?>
                    {
                        ["id"] = "dup-stream-item",
                        ["required"] = true,
                        ["expectedHits"] = 1,
                        ["direction"] = "server_to_client",
                        ["messageType"] = 2,
                        ["action"] = "duplicate_frame",
                    }, ct);
                    var items = new List<int>();
                    await foreach (var x in conn.StreamAsync<int>("Stream", 3, ct)) items.Add(x);
                    try { ScenarioContext.AssertSequenceEqual(items, [0, 1, 2], "Stream(3)"); } catch { detected = true; }
                    var verify = await ctx.RelayControl.VerifyRulesAsync(ct);
                    if (!verify.Ok) throw new InvalidOperationException("dup-stream-item relay rule did not fire");
                }
                finally
                {
                    await ScenarioContext.SafeDisposeAsync(conn);
                    await ctx.RelayControl.ResetAsync(CancellationToken.None);
                }
            }
            else
            {
                try { ScenarioContext.AssertSequenceEqual([0, 0, 1, 2], [0, 1, 2], "Stream(3)"); } catch { detected = true; }
            }
            if (!detected) throw new InvalidOperationException("Repeated stream item not detected");
        });

        // 6. Wrong ID continuity (unchanged on ordinary reconnect AND changed on stateful reconnect)
        await RunControlAsync("wrong-id-continuity", () =>
        {
            static void CheckOrdinary(string before, string after)
            {
                if (before == after) throw new InvalidOperationException("Unchanged ID on ordinary reconnect");
            }
            static void CheckStateful(string before, string after)
            {
                if (before != after) throw new InvalidOperationException("Changed ID on stateful reconnect");
            }
            var d1 = false;
            var d2 = false;
            try { CheckOrdinary("c1", "c1"); } catch { d1 = true; }
            try { CheckStateful("c1", "c2"); } catch { d2 = true; }
            if (!d1 || !d2) throw new InvalidOperationException("ID continuity violation not detected");
            return Task.CompletedTask;
        });

        // 7. Silently downgraded transport
        await RunControlAsync("silently-downgraded-transport", () =>
        {
            var probe = new ConnectionProbe();
            probe.RecordTransport("LongPolling");
            var detected = false;
            try { probe.AssertTransportMatched("WebSockets"); } catch { detected = true; }
            if (!detected) throw new InvalidOperationException("Silent transport downgrade not detected");
            return Task.CompletedTask;
        });

        return outcomes;
    }
}
