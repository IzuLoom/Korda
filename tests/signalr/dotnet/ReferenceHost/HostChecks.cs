using System.Net;
using System.Net.Http.Headers;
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
}
