using System.Net;
using System.Net.Http.Headers;
using System.Net.WebSockets;
using System.Runtime.CompilerServices;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.AspNetCore.Http.Connections;
using Microsoft.Extensions.Options;

namespace Korda.SignalR.ReferenceHost;

/// <summary>Regression controls run by --self-verify before publishing a reference result.</summary>
internal static class HostChecks
{
    internal static async Task VerifyConfigurationAsync()
    {
        await ExpectRejectedAsync(new() { HttpsOnly = true });
        await ExpectRejectedAsync(new() { ControlToken = " " });
        await ExpectRejectedAsync(new() { StatefulReconnectWindowMs = 0 });
        var cfg = new HostOptionsConfig { StatefulReconnectWindowMs = 1234 };
        await using var app = HostRunner.BuildApp(cfg, new LabState(), new LabTokenService(cfg.AuthSecret));
        var options = app.Services.GetRequiredService<IOptions<ConnectionOptions>>().Value;
        if (options.DisconnectTimeout != TimeSpan.FromMilliseconds(1234))
            throw new InvalidOperationException("Reconnect window did not reach Kestrel");
    }

    private static async Task ExpectRejectedAsync(HostOptionsConfig cfg)
    {
        try
        {
            await using var app = HostRunner.BuildApp(cfg, new LabState(), new LabTokenService(cfg.AuthSecret));
        }
        catch (ArgumentException)
        {
            return;
        }
        throw new InvalidOperationException("Invalid host configuration was accepted");
    }

    internal static async Task VerifyBarriersAsync()
    {
        var state = new LabState();
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        if (await state.WaitForBarrierHitAsync("missing", 0, deadline.Token) ||
            state.TryGetBarrier("missing", out _) || state.ReleaseBarrier("missing", 1))
            throw new InvalidOperationException("Waiting for a missing barrier armed it");

        state.ArmBarrier("gate");
        var hits = Enumerable.Range(0, 101).Select(_ => state.WaitIfArmedAsync("gate", deadline.Token)).ToArray();
        if (hits.Any(t => t.IsCompleted) || !await state.WaitForBarrierHitAsync("gate", 0, deadline.Token))
            throw new InvalidOperationException("Gate did not hold all callers");
        state.ResetBarriers();
        await Task.WhenAll(hits).WaitAsync(deadline.Token);

        state.ArmBarrier("gate");
        var wait = state.WaitForBarrierHitAsync("gate", 15_000, deadline.Token);
        state.ResetBarriers();
        if (await wait || state.TryGetBarrier("gate", out _))
            throw new InvalidOperationException("Reset reported a stale arrival");
    }

    internal static async Task VerifyControlsAsync(HttpClient http)
    {
        foreach (var action in new[] { "wait", "release" })
        {
            using var response = await http.PostAsJsonAsync("/__lab/barrier", new { action, name = "unarmed", timeoutMs = 0 });
            if (response.StatusCode != HttpStatusCode.Conflict ||
                (await response.Content.ReadFromJsonAsync<JsonObject>())?["ok"]?.GetValue<bool>() != false)
                throw new InvalidOperationException($"Missed barrier {action} must fail closed");
        }
    }

    internal static async Task VerifyTenantAsync(HttpClient http, LabTokenService tokens, string connectionToken)
    {
        var (other, _) = tokens.Mint("userA", "tenant2", ["protected"], lifetimeSeconds: 3600);
        using var req = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/refresh");
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", other);
        req.Headers.Add("X-SignalR-Connection-Token", connectionToken);
        using var response = await http.SendAsync(req);
        if (response.StatusCode != HttpStatusCode.Forbidden ||
            (await response.Content.ReadFromJsonAsync<JsonObject>())?["error"]?.GetValue<string>() != "user_changed")
            throw new InvalidOperationException("Cross-tenant subject must be rejected as an owner change");
    }

    /// <summary>Check the actual recipients before an ordered Echo on the other tenant's connection.</summary>
    internal static async Task VerifyRoutingAsync(string uri, LabTokenService tokens)
    {
        foreach (var route in new[] { "/authRefreshHub", "/lab", "/lab2" })
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            var ct = timeout.Token;
            using var local = new ClientWebSocket();
            using var foreign = new ClientWebSocket();
            await using var localFrames = ReadFramesAsync(local, ct).GetAsyncEnumerator();
            await using var foreignFrames = ReadFramesAsync(foreign, ct).GetAsyncEnumerator();
            var address = new UriBuilder(uri) { Scheme = uri.StartsWith("https:", StringComparison.Ordinal) ? "wss" : "ws", Path = route }.Uri;
            var group = route != "/authRefreshHub";
            async Task StartAsync(ClientWebSocket socket, IAsyncEnumerator<JsonObject> frames, string tenant)
            {
                var (token, _) = tokens.Mint("userA", tenant, ["protected"], 3600);
                socket.Options.SetRequestHeader("Authorization", $"Bearer {token}");
                await socket.ConnectAsync(address, ct);
                await SendAsync(socket, new { protocol = "json", version = 1 }, ct);
                if (!await frames.MoveNextAsync() || frames.Current.Count != 0)
                    throw new InvalidOperationException($"Handshake failed on {route}");
                if (group)
                {
                    await SendAsync(socket, new { type = 1, invocationId = "join", target = "Join", arguments = new[] { "red" } }, ct);
                    await RequireCompletionAsync(frames, "join");
                }
            }
            await StartAsync(local, localFrames, "tenant1");
            await StartAsync(foreign, foreignFrames, "tenant2");
            await SendAsync(local, new
            {
                type = 1, invocationId = "send", target = group ? "Publish" : "SendToUser",
                arguments = new[] { group ? "red" : "userA", "local" }
            }, ct);
            if (!await localFrames.MoveNextAsync() || localFrames.Current["type"]?.GetValue<int>() != 1 ||
                localFrames.Current["target"]?.GetValue<string>() != (group ? "GroupValue" : "Receive") ||
                localFrames.Current["arguments"]?[0]?.GetValue<string>() != "local")
                throw new InvalidOperationException($"Missing push on {route}");
            await RequireCompletionAsync(localFrames, "send");
            await SendAsync(foreign, new { type = 1, invocationId = "check", target = "Echo", arguments = new[] { "other" } }, ct);
            await RequireCompletionAsync(foreignFrames, "check");
            if (foreignFrames.Current["result"]?.GetValue<string>() != "other")
                throw new InvalidOperationException($"Missing ordered Echo on {route}");
            await local.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", ct);
            await foreign.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", ct);
        }
    }

    private static async Task RequireCompletionAsync(IAsyncEnumerator<JsonObject> frames, string id)
    {
        if (!await frames.MoveNextAsync() || frames.Current["type"]?.GetValue<int>() != 3 ||
            frames.Current["invocationId"]?.GetValue<string>() != id || frames.Current.ContainsKey("error"))
            throw new InvalidOperationException($"Unexpected push or failed completion at tenant routing step {id}");
    }

    private static Task SendAsync(ClientWebSocket socket, object payload, CancellationToken ct) =>
        socket.SendAsync(new ArraySegment<byte>([.. JsonSerializer.SerializeToUtf8Bytes(payload), 0x1e]),
            WebSocketMessageType.Text, true, ct);

    private static async IAsyncEnumerable<JsonObject> ReadFramesAsync(ClientWebSocket socket,
        [EnumeratorCancellation] CancellationToken ct)
    {
        var buffer = new byte[4096];
        var buffered = 0;
        while (true)
        {
            if (buffered == buffer.Length) throw new InvalidOperationException("Oversized fixture response");
            var received = await socket.ReceiveAsync(buffer.AsMemory(buffered), ct);
            if (received.MessageType != WebSocketMessageType.Text)
                throw new InvalidOperationException("Expected JSON on the fixture socket");
            buffered += received.Count;
            int end;
            while ((end = Array.IndexOf(buffer, (byte)0x1e, 0, buffered)) >= 0)
            {
                yield return JsonNode.Parse(buffer.AsSpan(0, end))!.AsObject();
                buffered -= end + 1;
                Array.Copy(buffer, end + 1, buffer, 0, buffered);
            }
        }
    }
}
