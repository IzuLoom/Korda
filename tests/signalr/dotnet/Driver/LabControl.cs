using System.Net.Http.Json;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Korda.SignalR.Driver;

public sealed record TokenMintResponse(
    [property: JsonPropertyName("token")] string Token,
    [property: JsonPropertyName("sub")] string? Sub,
    [property: JsonPropertyName("tenant")] string? Tenant,
    [property: JsonPropertyName("exp")] long? Exp,
    [property: JsonPropertyName("tokenId")] string? TokenId
);

public sealed record LabObservationsSnapshot(
    Dictionary<string, int>? Counted,
    int ActiveConnectionCount,
    int AuthRefreshes
);

public sealed record RelayVerifyResponse(
    bool Ok,
    JsonElement RawBody
);

public static class SecretFiles
{
    public static string? ReadTrimmed(string? path)
    {
        if (string.IsNullOrWhiteSpace(path))
        {
            return null;
        }
        var value = File.ReadAllText(path, Encoding.UTF8).Trim();
        if (string.IsNullOrEmpty(value))
        {
            throw new InvalidOperationException($"Secret file is empty: {path}");
        }
        return value;
    }
}

public sealed class ReferenceHostControl : IDisposable
{
    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNameCaseInsensitive = true,
    };

    private readonly HttpClient _http;
    private readonly string _baseUrl;
    private readonly string? _controlToken;

    public ReferenceHostControl(string baseUrl, string? controlToken, X509Certificate2? privateCa)
    {
        _baseUrl = baseUrl.TrimEnd('/');
        _controlToken = controlToken;
        _http = TlsFactory.CreateHttpClient(privateCa, TimeSpan.FromSeconds(30));
    }

    private HttpRequestMessage CreateRequest(HttpMethod method, string route, object? body = null)
    {
        var req = new HttpRequestMessage(method, _baseUrl + route);
        if (!string.IsNullOrEmpty(_controlToken))
        {
            req.Headers.Add("X-Lab-Control-Token", _controlToken);
        }
        if (body is not null)
        {
            req.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
        }
        return req;
    }

    public async Task<HostChallengeInfo> GetChallengeAsync(CancellationToken ct)
    {
        using var req = CreateRequest(HttpMethod.Get, "/__lab/challenge");
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        var runNonce = root.GetProperty("runNonce").GetString() ?? "";
        var pid = root.GetProperty("pid").GetInt64();
        var role = root.GetProperty("role").GetString() ?? "";
        var profile = root.GetProperty("profile").GetString() ?? "";
        var uri = root.GetProperty("uri").GetString() ?? "";
        var challenge = root.GetProperty("challenge").GetString() ?? "";
        var runtimeVersions = ReadStringMap(root, "runtimeVersions");
        var libraryHashes = ReadStringMap(root, "libraryHashes");
        return new HostChallengeInfo(runNonce, pid, role, profile, uri, challenge, runtimeVersions, libraryHashes,
            root.TryGetProperty("httpUri", out var http) ? http.GetString() : null,
            root.TryGetProperty("httpsUri", out var https) ? https.GetString() : null);
    }

    private static Dictionary<string, string> ReadStringMap(JsonElement root, string prop)
    {
        var map = new Dictionary<string, string>(StringComparer.Ordinal);
        if (root.TryGetProperty(prop, out var el) && el.ValueKind == JsonValueKind.Object)
        {
            foreach (var p in el.EnumerateObject())
            {
                map[p.Name] = p.Value.GetString() ?? p.Value.GetRawText();
            }
        }
        return map;
    }

    public async Task<TokenMintResponse> MintTokenAsync(
        string sub,
        string tenant = "tenant1",
        string[]? scopes = null,
        int? lifetimeSeconds = 300,
        CancellationToken ct = default)
    {
        var payload = new Dictionary<string, object?>
        {
            ["sub"] = sub,
            ["tenant"] = tenant,
            ["scopes"] = scopes ?? ["protected", "chat"],
        };
        if (lifetimeSeconds.HasValue)
        {
            payload["lifetimeSeconds"] = lifetimeSeconds.Value;
        }
        using var req = CreateRequest(HttpMethod.Post, "/__lab/tokens", payload);
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var parsed = await resp.Content.ReadFromJsonAsync<TokenMintResponse>(JsonOpts, ct)
            ?? throw new InvalidOperationException("POST /__lab/tokens returned null");
        if (string.IsNullOrEmpty(parsed.Token))
        {
            throw new InvalidOperationException("POST /__lab/tokens returned empty token");
        }
        return parsed;
    }

    public async Task SetPolicyAsync(Dictionary<string, object?> policy, CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__lab/policy", policy);
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
    }

    public async Task BarrierAsync(string action, string? name = null, int? count = null, int? timeoutMs = null, CancellationToken ct = default)
    {
        var payload = new Dictionary<string, object?> { ["action"] = action };
        if (name is not null) payload["name"] = name;
        if (count.HasValue) payload["count"] = count.Value;
        if (timeoutMs.HasValue) payload["timeoutMs"] = timeoutMs.Value;
        using var req = CreateRequest(HttpMethod.Post, "/__lab/barrier", payload);
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var result = await resp.Content.ReadFromJsonAsync<JsonElement>(ct);
        if (!result.GetProperty("ok").GetBoolean() || result.GetProperty("action").GetString() != action ||
            (name is not null && result.GetProperty("name").GetString() != name) ||
            (action == "wait" && !result.GetProperty("arrived").GetBoolean()))
            throw new InvalidOperationException($"Host barrier {action} was not acknowledged");
    }

    public async Task<LabObservationsSnapshot> GetObservationsAsync(CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Get, "/__lab/observations");
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        var counted = new Dictionary<string, int>(StringComparer.Ordinal);
        if (root.TryGetProperty("counted", out var countedEl) && countedEl.ValueKind == JsonValueKind.Object)
        {
            foreach (var p in countedEl.EnumerateObject())
            {
                if (p.Value.TryGetInt32(out var c)) counted[p.Name] = c;
            }
        }
        var activeCount = 0;
        if (root.TryGetProperty("activeConnections", out var activeEl))
        {
            activeCount = activeEl.ValueKind switch
            {
                JsonValueKind.Number => activeEl.GetInt32(),
                JsonValueKind.Object => activeEl.EnumerateObject().Count(),
                JsonValueKind.Array => activeEl.GetArrayLength(),
                _ => 0,
            };
        }
        var authRefreshes = 0;
        if (root.TryGetProperty("authRefreshes", out var arEl) && arEl.ValueKind == JsonValueKind.Number)
        {
            authRefreshes = arEl.GetInt32();
        }
        return new LabObservationsSnapshot(counted, activeCount, authRefreshes);
    }

    public async Task ResetObservationsAsync(CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__lab/observations/reset", new { });
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
    }

    public void Dispose() => _http.Dispose();
}

public sealed class RelayControl : IDisposable
{
    private readonly HttpClient _http;
    private readonly string _baseUrl;
    private readonly string? _controlToken;

    public RelayControl(string baseUrl, string? controlToken, X509Certificate2? privateCa)
    {
        _baseUrl = baseUrl.TrimEnd('/');
        _controlToken = controlToken;
        _http = TlsFactory.CreateHttpClient(privateCa, TimeSpan.FromSeconds(30));
    }

    private HttpRequestMessage CreateRequest(HttpMethod method, string route, object? body = null)
    {
        var req = new HttpRequestMessage(method, _baseUrl + route);
        if (!string.IsNullOrEmpty(_controlToken))
        {
            req.Headers.Add("X-Relay-Control-Token", _controlToken);
        }
        if (body is not null)
        {
            req.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
        }
        return req;
    }

    /// <summary>Require the chosen relay to serve the data URL before trusting its upstream address.</summary>
    public async Task<Uri> VerifyEndpointAsync(Uri endpoint, CancellationToken ct)
    {
        using var req = CreateRequest(HttpMethod.Get, "/__relay/status");
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var status = await resp.Content.ReadFromJsonAsync<JsonElement>(ct);
        if (!status.GetProperty("ok").GetBoolean() ||
            IntegrityVerifier.ValidateLoopbackUri(status.GetProperty("relayUri").GetString()!) != endpoint ||
            IntegrityVerifier.ValidateLoopbackUri(status.GetProperty("controlUri").GetString()!) != new Uri(_baseUrl))
            throw new InvalidOperationException("Relay endpoint mismatch");
        return IntegrityVerifier.ValidateLoopbackUri(status.GetProperty("upstreamUri").GetString()!);
    }

    public async Task ResetAsync(CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__relay/reset", new { });
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
    }

    public async Task<string> AddRuleAsync(Dictionary<string, object?> rule, CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__relay/rules", rule);
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.TryGetProperty("id", out var idEl) ? (idEl.GetString() ?? "") : "";
    }

    public async Task WaitBarrierAsync(string barrierName, int timeoutMs = 15000, CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__relay/barriers/wait", new { barrierName, timeoutMs });
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var result = await resp.Content.ReadFromJsonAsync<JsonElement>(ct);
        if (!result.GetProperty("ok").GetBoolean() || !result.GetProperty("reached").GetBoolean() ||
            result.GetProperty("barrierName").GetString() != barrierName || result.GetProperty("count").GetInt32() < 1)
            throw new InvalidOperationException("Relay barrier was not reached");
    }

    public async Task ReleaseBarrierAsync(string barrierName, string action = "forward", CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__relay/barriers/release", new { barrierName, action });
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var result = await resp.Content.ReadFromJsonAsync<JsonElement>(ct);
        if (!result.GetProperty("ok").GetBoolean() || result.GetProperty("barrierName").GetString() != barrierName ||
            result.GetProperty("releasedCount").GetInt32() < 1)
            throw new InvalidOperationException("Relay barrier was not released");
    }

    public async Task<int> CutConnectionsAsync(string mode = "reset", string direction = "both", int? epoch = null, int? wsEpoch = null, CancellationToken ct = default)
    {
        var payload = new Dictionary<string, object?>
        {
            ["mode"] = mode,
            ["direction"] = direction,
        };
        if (epoch.HasValue) payload["epoch"] = epoch.Value;
        if (wsEpoch.HasValue) payload["wsEpoch"] = wsEpoch.Value;
        using var req = CreateRequest(HttpMethod.Post, "/__relay/connections/cut", payload);
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.TryGetProperty("affectedCount", out var c) ? c.GetInt32() : 0;
    }

    public async Task<RelayVerifyResponse> VerifyRulesAsync(CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Post, "/__relay/verify", new { });
        using var resp = await _http.SendAsync(req, ct);
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(string.IsNullOrWhiteSpace(json) ? "{}" : json);
        var clone = doc.RootElement.Clone();
        var ok = clone.GetProperty("ok").GetBoolean();
        if ((int)resp.StatusCode != (ok ? 200 : 409))
            throw new InvalidOperationException("Unexpected relay verification response");
        return new RelayVerifyResponse(ok, clone);
    }

    public async Task<JsonElement> GetEventsAsync(CancellationToken ct = default)
    {
        using var req = CreateRequest(HttpMethod.Get, "/__relay/events");
        using var resp = await _http.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadAsStringAsync(ct);
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.Clone();
    }

    public void Dispose() => _http.Dispose();
}
