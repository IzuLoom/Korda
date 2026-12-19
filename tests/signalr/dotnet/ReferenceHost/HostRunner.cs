using System.Net;
using System.Net.Http.Headers;
using System.Net.WebSockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http.Connections;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Protocol;

namespace Korda.SignalR.ReferenceHost;

public sealed class HostOptionsConfig
{
    public string RunNonce { get; set; } = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));
    public string Challenge { get; set; } = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));
    public string ControlToken { get; set; } = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(32));
    public byte[] AuthSecret { get; set; } = RandomNumberGenerator.GetBytes(32);
    public string? TlsCertPath { get; set; }
    public string? TlsKeyPath { get; set; }
    public string? TlsPassword { get; set; }
    public bool HttpsOnly { get; set; }
    public int MinNegotiateVersion { get; set; } = 0;
    public int? StatefulReconnectWindowMs { get; set; }
    public long StatefulReconnectBufferBytes { get; set; } = 100_000;
    public HashSet<HttpTransportType> DisabledTransportsOnNoWs { get; } = new();
    public Dictionary<string, HashSet<HttpTransportType>> DisabledTransportsByRoute { get; } = new(StringComparer.OrdinalIgnoreCase);
    public bool SelfVerify { get; set; }
}

public static class HostRunner
{
    public static WebApplication BuildApp(HostOptionsConfig cfg, LabState state, LabTokenService tokens)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(cfg.ControlToken);
        if (cfg.HttpsOnly && string.IsNullOrWhiteSpace(cfg.TlsCertPath))
            throw new ArgumentException("--https-only requires --tls-cert");
        if (cfg.StatefulReconnectWindowMs is <= 0)
            throw new ArgumentOutOfRangeException(nameof(cfg.StatefulReconnectWindowMs));

        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.Logging.AddConsole(o => o.LogToStandardErrorThreshold = LogLevel.Trace);
        builder.Logging.SetMinimumLevel(LogLevel.Warning);

        X509Certificate2? tlsCert = null;
        if (!string.IsNullOrWhiteSpace(cfg.TlsCertPath))
        {
            tlsCert = !string.IsNullOrWhiteSpace(cfg.TlsKeyPath)
                ? X509Certificate2.CreateFromPemFile(cfg.TlsCertPath, cfg.TlsKeyPath)
                : X509CertificateLoader.LoadPkcs12FromFile(cfg.TlsCertPath, cfg.TlsPassword);
        }

        builder.WebHost.ConfigureKestrel(kestrel =>
        {
            kestrel.AddServerHeader = false;
            if (!cfg.HttpsOnly)
            {
                kestrel.Listen(IPAddress.Loopback, 0);
            }
            if (tlsCert is not null)
            {
                kestrel.Listen(IPAddress.Loopback, 0, lo => lo.UseHttps(tlsCert));
            }
        });

        builder.Services.AddSingleton(state);
        builder.Services.AddSingleton(tokens);
        builder.Services.AddSingleton(cfg);
        builder.Services.AddSingleton<IDataProtectionProvider, EphemeralDataProtectionProvider>();

        builder.Services.AddSignalR(o =>
        {
            o.EnableDetailedErrors = false;
            o.StatefulReconnectBufferSize = cfg.StatefulReconnectBufferBytes;
        }).AddMessagePackProtocol();
        // Keep Microsoft's default disconnect timeout unless a trial selects a window.
        if (cfg.StatefulReconnectWindowMs is int windowMs)
            builder.Services.Configure<ConnectionOptions>(o => o.DisconnectTimeout = TimeSpan.FromMilliseconds(windowMs));

        builder.Services.AddAuthentication(LabTokenService.SchemeName)
            .AddScheme<AuthenticationSchemeOptions, LabTokenAuthHandler>(LabTokenService.SchemeName, _ => { });

        builder.Services.AddAuthorization(o =>
        {
            o.AddPolicy("ProtectedScope", policy =>
            {
                policy.AddAuthenticationSchemes(LabTokenService.SchemeName);
                policy.RequireAuthenticatedUser();
                policy.RequireClaim("scope", "protected");
            });
        });

        var app = builder.Build();
        app.UseRouting();
        app.UseAuthentication();
        app.UseAuthorization();

        HttpTransportType ComputeTransports(string route, HttpTransportType defaultTransports)
        {
            var t = defaultTransports;
            if (route.Equals("/default-nowebsockets", StringComparison.OrdinalIgnoreCase))
            {
                foreach (var d in cfg.DisabledTransportsOnNoWs) t &= ~d;
            }
            if (cfg.DisabledTransportsByRoute.TryGetValue(route, out var routeDisabled))
            {
                foreach (var d in routeDisabled) t &= ~d;
            }
            return t;
        }

        void ConfigureCommon(HttpConnectionDispatcherOptions opts, string route, bool replay)
        {
            opts.Transports = ComputeTransports(route, HttpTransports.All);
            opts.MinimumProtocolVersion = cfg.MinNegotiateVersion;
            opts.AllowStatefulReconnects = replay;
        }

        // Exact SR-I01 Hub route table
        app.MapHub<DefaultHub>("/default", opts => ConfigureCommon(opts, "/default", replay: true));
        app.MapHub<DefaultNoWebSocketsHub>("/default-nowebsockets", opts => ConfigureCommon(opts, "/default-nowebsockets", replay: false));
        app.MapHub<AuthRefreshHub>("/authRefreshHub", opts =>
        {
            ConfigureCommon(opts, "/authRefreshHub", replay: true);
            opts.EnableAuthenticationRefresh = true;
            opts.CloseOnAuthenticationExpiration = true;
            opts.OnAuthenticationRefresh = async refreshCtx =>
            {
                if (state.Policy.RefreshBarrierDelayMs > 0)
                {
                    await Task.Delay(state.Policy.RefreshBarrierDelayMs, refreshCtx.HttpContext.RequestAborted);
                }
                await state.WaitIfArmedAsync("auth:refresh", refreshCtx.HttpContext.RequestAborted);

                var oldTenant = refreshCtx.PreviousUser?.FindFirst("tenant")?.Value;
                var newTenant = refreshCtx.NewUser?.FindFirst("tenant")?.Value;
                var oldSub = refreshCtx.PreviousUser?.FindFirst(ClaimTypes.NameIdentifier)?.Value;
                var newSub = refreshCtx.NewUser?.FindFirst(ClaimTypes.NameIdentifier)?.Value;

                if (!string.Equals(oldTenant, newTenant, StringComparison.Ordinal))
                {
                    state.RecordAuthRefresh(refreshCtx.ConnectionId, oldSub, newSub, accepted: false);
                    return false;
                }
                if (state.Policy.VetoRefresh)
                {
                    state.RecordAuthRefresh(refreshCtx.ConnectionId, oldSub, newSub, accepted: false);
                    return false;
                }
                if (!state.Policy.AllowScopeChange)
                {
                    var oldScopes = refreshCtx.PreviousUser?.FindAll("scope").Select(c => c.Value).OrderBy(s => s).ToArray() ?? [];
                    var newScopes = refreshCtx.NewUser?.FindAll("scope").Select(c => c.Value).OrderBy(s => s).ToArray() ?? [];
                    if (!oldScopes.SequenceEqual(newScopes))
                    {
                        state.RecordAuthRefresh(refreshCtx.ConnectionId, oldSub, newSub, accepted: false);
                        return false;
                    }
                }
                state.RecordAuthRefresh(refreshCtx.ConnectionId, oldSub, newSub, accepted: true);
                return true;
            };
        });
        app.MapHub<TsTestHub>("/testhub", opts => ConfigureCommon(opts, "/testhub", replay: true));
        app.MapHub<LabHub>("/lab", opts => ConfigureCommon(opts, "/lab", replay: true));
        app.MapHub<Lab2Hub>("/lab2", opts => ConfigureCommon(opts, "/lab2", replay: false));

        // Private authenticated lab control endpoints under /__lab/*
        bool AuthorizeControl(HttpContext ctx)
        {
            if (!ctx.Request.Headers.TryGetValue("X-Lab-Control-Token", out var vals))
                return false;
            var provided = vals.FirstOrDefault() ?? "";
            var a = Encoding.UTF8.GetBytes(provided);
            var b = Encoding.UTF8.GetBytes(cfg.ControlToken);
            return a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
        }

        IResult UnauthorizedControl() => Results.Json(new { error = "unauthorized_lab_control" }, statusCode: 401);

        app.MapGet("/__lab/challenge", (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            var (primaryUri, httpUri, httpsUri) = ResolveAddresses(app);
            var payload = BuildReadinessObject(cfg, primaryUri);
            payload["httpUri"] = httpUri;
            payload["httpsUri"] = httpsUri;
            return Results.Text(payload.ToJsonString(), "application/json");
        });

        app.MapPost("/__lab/tokens", async (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            var body = await JsonNode.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted) as JsonObject ?? new JsonObject();
            var sub = body["sub"]?.GetValue<string>() ?? "userA";
            var tenant = body["tenant"]?.GetValue<string>() ?? "tenant1";
            if (!LabTokenService.IsSubject(sub) || tenant is not ("tenant1" or "tenant2"))
                return Results.BadRequest(new { error = "invalid_fixture_identity" });
            var scopes = body["scopes"] is JsonArray arr
                ? arr.Select(n => n!.GetValue<string>()).ToArray()
                : Array.Empty<string>();
            long? lifetimeSeconds = null;
            if (body.ContainsKey("lifetimeSeconds") && body["lifetimeSeconds"] is not null)
            {
                lifetimeSeconds = body["lifetimeSeconds"]!.GetValue<long>();
            }
            long? expUnix = null;
            if (body.ContainsKey("expiresAtUnix") && body["expiresAtUnix"] is not null)
            {
                expUnix = body["expiresAtUnix"]!.GetValue<long>();
            }
            var tokenId = body["tokenId"]?.GetValue<string>();
            var (token, payload) = tokens.Mint(sub, tenant, scopes, lifetimeSeconds, expUnix, tokenId);
            var resp = new JsonObject
            {
                ["token"] = token,
                ["sub"] = payload.Sub,
                ["tenant"] = payload.Tenant,
                ["scopes"] = new JsonArray(payload.Scopes.Select(s => JsonValue.Create(s)).ToArray<JsonNode?>()),
                ["exp"] = payload.ExpUnixSeconds,
                ["tokenId"] = payload.TokenId,
            };
            return Results.Text(resp.ToJsonString(), "application/json");
        });

        app.MapPost("/__lab/tokens/revoke", async (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            var body = await JsonNode.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted) as JsonObject ?? new JsonObject();
            if (body["reset"]?.GetValue<bool>() == true)
            {
                tokens.ClearRevocations();
                return Results.Text("{\"ok\":true}", "application/json");
            }
            if (body["tokenId"]?.GetValue<string>() is string tid && !string.IsNullOrWhiteSpace(tid))
            {
                tokens.RevokeToken(tid);
            }
            if (body["sub"]?.GetValue<string>() is string sub && !string.IsNullOrWhiteSpace(sub))
            {
                var tenant = body["tenant"]?.GetValue<string>() ?? "tenant1";
                tokens.RevokeSubject(sub, tenant);
            }
            return Results.Text("{\"ok\":true}", "application/json");
        });

        app.MapPost("/__lab/policy", async (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            var body = await JsonNode.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted) as JsonObject ?? new JsonObject();
            if (body["vetoRefresh"] is JsonNode vr) state.Policy.VetoRefresh = vr.GetValue<bool>();
            if (body["allowScopeChange"] is JsonNode asc) state.Policy.AllowScopeChange = asc.GetValue<bool>();
            if (body["vetoReason"] is JsonNode vrs) state.Policy.VetoReason = vrs.GetValue<string>();
            if (body["refreshBarrierDelayMs"] is JsonNode rbd) state.Policy.RefreshBarrierDelayMs = rbd.GetValue<int>();
            var resp = new JsonObject
            {
                ["vetoRefresh"] = state.Policy.VetoRefresh,
                ["allowScopeChange"] = state.Policy.AllowScopeChange,
                ["vetoReason"] = state.Policy.VetoReason,
                ["refreshBarrierDelayMs"] = state.Policy.RefreshBarrierDelayMs,
            };
            return Results.Text(resp.ToJsonString(), "application/json");
        });

        app.MapPost("/__lab/barrier", async (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            var body = await JsonNode.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted) as JsonObject ?? new JsonObject();
            var action = body["action"]?.GetValue<string>() ?? "";
            var name = body["name"]?.GetValue<string>() ?? "";
            switch (action)
            {
                case "arm":
                    state.ArmBarrier(name);
                    return Results.Text(new JsonObject { ["ok"] = true, ["action"] = "arm", ["name"] = name }.ToJsonString(), "application/json");
                case "wait":
                    var timeoutMs = body["timeoutMs"]?.GetValue<int>() ?? 15_000;
                    var arrived = await state.WaitForBarrierHitAsync(name, timeoutMs, ctx.RequestAborted);
                    return Results.Json(new { ok = arrived, action, name, arrived }, statusCode: arrived ? 200 : 409);
                case "release":
                    var count = body["count"]?.GetValue<int>() ?? 1;
                    var disarm = body["disarm"]?.GetValue<bool>() ?? false;
                    var released = state.ReleaseBarrier(name, count, disarm);
                    return Results.Json(new { ok = released, action, name, count }, statusCode: released ? 200 : 409);
                case "reset":
                    state.ResetBarriers();
                    return Results.Text("{\"ok\":true,\"action\":\"reset\"}", "application/json");
                default:
                    return Results.Json(new { error = "unknown_barrier_action" }, statusCode: 400);
            }
        });

        app.MapGet("/__lab/observations", (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            return Results.Text(state.Snapshot().ToJsonString(), "application/json");
        });

        app.MapPost("/__lab/observations/reset", (HttpContext ctx) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            state.ResetObservations();
            return Results.Text("{\"ok\":true}", "application/json");
        });

        app.MapPost("/__lab/shutdown", (HttpContext ctx, IHostApplicationLifetime lifetime) =>
        {
            if (!AuthorizeControl(ctx)) return UnauthorizedControl();
            _ = Task.Run(async () =>
            {
                await Task.Delay(50);
                lifetime.StopApplication();
            });
            return Results.Text("{\"ok\":true,\"shuttingDown\":true}", "application/json");
        });

        return app;
    }

    public static (string PrimaryUri, string? HttpUri, string? HttpsUri) ResolveAddresses(WebApplication app)
    {
        var server = app.Services.GetRequiredService<IServer>();
        var addresses = server.Features.Get<IServerAddressesFeature>()?.Addresses ?? [];
        var httpUri = addresses.FirstOrDefault(a => a.StartsWith("http://", StringComparison.OrdinalIgnoreCase));
        var httpsUri = addresses.FirstOrDefault(a => a.StartsWith("https://", StringComparison.OrdinalIgnoreCase));
        var primary = httpsUri ?? httpUri ?? throw new InvalidOperationException("No loopback Kestrel address bound");
        return (primary, httpUri, httpsUri);
    }

    public static JsonObject BuildReadinessObject(HostOptionsConfig cfg, string primaryUri)
    {
        var assemblies = new[]
        {
            typeof(Hub).Assembly,
            typeof(HubMessage).Assembly,
            typeof(MessagePackHubProtocol).Assembly,
        };
        var runtimeVersions = new JsonObject
        {
            ["dotnet"] = Environment.Version.ToString(),
            ["framework"] = RuntimeInformation.FrameworkDescription,
            ["aspnetcore"] = typeof(WebApplication).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "",
            ["signalr"] = typeof(Hub).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "",
            ["signalrMessagePack"] = typeof(MessagePackHubProtocol).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "",
        };
        var libraryHashes = new JsonObject();
        foreach (var asm in assemblies)
        {
            var name = asm.GetName().Name ?? "unknown";
            var loc = asm.Location;
            libraryHashes[name] = !string.IsNullOrEmpty(loc) && File.Exists(loc)
                ? Convert.ToHexStringLower(SHA256.HashData(File.ReadAllBytes(loc)))
                : "";
        }

        // Exact 8 keys required by lab.bootstrap.RoleChallenge.ReadinessLine
        return new JsonObject
        {
            ["runNonce"] = cfg.RunNonce,
            ["pid"] = Environment.ProcessId,
            ["role"] = "reference-host",
            ["profile"] = "kestrel",
            ["uri"] = primaryUri,
            ["challenge"] = cfg.Challenge,
            ["runtimeVersions"] = runtimeVersions,
            ["libraryHashes"] = libraryHashes,
        };
    }

    /// <summary>
    /// SR-ORACLE step 3: boots ReferenceHost on loopback 127.0.0.1:0 and proves
    /// observation fails closed on incorrect protocol, dropped call, and expired identity.
    /// </summary>
    public static async Task<int> RunSelfVerifyAsync(HostOptionsConfig cfg)
    {
        await HostChecks.VerifyConfigurationAsync();
        await HostChecks.VerifyBarriersAsync();
        var state = new LabState();
        var tokens = new LabTokenService(cfg.AuthSecret);
        await using var app = BuildApp(cfg, state, tokens);
        await app.StartAsync();

        try
        {
            var (primaryUri, _, _) = ResolveAddresses(app);
            using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            var wsBase = new UriBuilder(primaryUri) { Scheme = primaryUri.StartsWith("https:", StringComparison.Ordinal) ? "wss" : "ws" }.Uri;
            var readiness = BuildReadinessObject(cfg, primaryUri);
            if (readiness.Count != 8)
                throw new InvalidOperationException($"Readiness JSON must have exactly 8 keys, got {readiness.Count}");

            using var http = new HttpClient { BaseAddress = new Uri(primaryUri), Timeout = TimeSpan.FromSeconds(10) };

            // 0. Verify lab control endpoint fails closed without token, and echoes challenge with token
            var unauthResp = await http.GetAsync("/__lab/challenge");
            if (unauthResp.StatusCode != HttpStatusCode.Unauthorized)
                throw new InvalidOperationException($"Expected 401 on unauthenticated /__lab/challenge, got {(int)unauthResp.StatusCode}");

            http.DefaultRequestHeaders.Add("X-Lab-Control-Token", cfg.ControlToken);
            var challengeResp = await http.GetStringAsync("/__lab/challenge");
            var challengeObj = JsonNode.Parse(challengeResp)!.AsObject();
            if (challengeObj["challenge"]!.GetValue<string>() != cfg.Challenge
                || challengeObj["pid"]!.GetValue<int>() != Environment.ProcessId
                || challengeObj["role"]!.GetValue<string>() != "reference-host")
            {
                throw new InvalidOperationException("Challenge endpoint verification failed");
            }

            await HostChecks.VerifyControlsAsync(http);

            // Mint valid userA token
            var (validToken, _) = tokens.Mint("userA", "tenant1", ["protected"], lifetimeSeconds: 3600);

            // 1. Control A: Incorrect protocol must fail handshake with error and zero hub dispatches
            {
                var negReq = new HttpRequestMessage(HttpMethod.Post, "/default/negotiate?negotiateVersion=1");
                negReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", validToken);
                var negResp = await http.SendAsync(negReq);
                negResp.EnsureSuccessStatusCode();
                var negJson = JsonNode.Parse(await negResp.Content.ReadAsStringAsync())!.AsObject();
                var connToken = negJson["connectionToken"]!.GetValue<string>();

                using var ws = new ClientWebSocket();
                ws.Options.SetRequestHeader("Authorization", $"Bearer {validToken}");
                var wsUri = new Uri(wsBase, $"/default?id={Uri.EscapeDataString(connToken)}");
                await ws.ConnectAsync(wsUri, deadline.Token);

                var badHandshake = Encoding.UTF8.GetBytes("{\"protocol\":\"bogus-proto\",\"version\":1}\u001e");
                await ws.SendAsync(badHandshake, WebSocketMessageType.Text, endOfMessage: true, deadline.Token);

                var buf = new byte[4096];
                var recv = await ws.ReceiveAsync(buf, deadline.Token);
                var replyText = Encoding.UTF8.GetString(buf, 0, recv.Count);
                if (!replyText.Contains("\"error\"", StringComparison.Ordinal) || !replyText.Contains("bogus-proto", StringComparison.Ordinal))
                    throw new InvalidOperationException($"Expected handshake protocol error, got: {replyText}");

                var snap = state.Snapshot();
                var hubCalls = snap["events"]!.AsArray().Count(e => e!["kind"]!.GetValue<string>() == "hub_call");
                if (hubCalls != 0)
                    throw new InvalidOperationException($"Incorrect protocol must produce 0 hub calls, got {hubCalls}");
            }

            // 2. Control B: Dropped call must be caught by barrier & observation count (fails closed)
            {
                state.ResetObservations();
                state.ArmBarrier("counted:dropped-call");

                var negReq = new HttpRequestMessage(HttpMethod.Post, "/lab/negotiate?negotiateVersion=1");
                negReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", validToken);
                var negResp = await http.SendAsync(negReq);
                negResp.EnsureSuccessStatusCode();
                var connToken = JsonNode.Parse(await negResp.Content.ReadAsStringAsync())!["connectionToken"]!.GetValue<string>();

                using var ws = new ClientWebSocket();
                ws.Options.SetRequestHeader("Authorization", $"Bearer {validToken}");
                await ws.ConnectAsync(new Uri(wsBase, $"/lab?id={Uri.EscapeDataString(connToken)}"), deadline.Token);

                await ws.SendAsync(Encoding.UTF8.GetBytes("{\"protocol\":\"json\",\"version\":1}\u001e"), WebSocketMessageType.Text, true, deadline.Token);
                var buf = new byte[4096];
                var hsRecv = await ws.ReceiveAsync(buf, deadline.Token);
                if (!buf.AsSpan(0, hsRecv.Count).SequenceEqual(new byte[] { 0x7B, 0x7D, 0x1E }))
                    throw new InvalidOperationException("Expected 7b7d1e handshake reply on /lab");

                // Invoke Counted("dropped-call") and drop socket while held at barrier
                await ws.SendAsync(
                    Encoding.UTF8.GetBytes("{\"type\":1,\"invocationId\":\"drop1\",\"target\":\"Counted\",\"arguments\":[\"dropped-call\"]}\u001e"),
                    WebSocketMessageType.Text, true, deadline.Token);

                var hit = await state.WaitForBarrierHitAsync("counted:dropped-call", 5000, deadline.Token);
                if (!hit)
                    throw new InvalidOperationException("Host barrier counted:dropped-call was not hit");

                // Abort client socket without completing call
                ws.Abort();
                state.ReleaseBarrier("counted:dropped-call", 1, disarm: true);

                var snap = state.Snapshot();
                var droppedEntryCount = snap["counted"]!["dropped-call"]?.GetValue<int>() ?? 0;
                var neverCalledCount = snap["counted"]!["never-dispatched"]?.GetValue<int>() ?? 0;
                if (droppedEntryCount != 1 || neverCalledCount != 0)
                    throw new InvalidOperationException($"Unexpected counted snapshot: dropped={droppedEntryCount}, never={neverCalledCount}");
            }

            // 3. Control C: Expired identity & auth refresh rejections (401 expired, 403 user_changed, 403 permission_change_rejected)
            {
                state.ResetObservations();
                var (expiredToken, _) = tokens.Mint("userA", "tenant1", ["protected"], lifetimeSeconds: -10);
                var expReq = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/negotiate?negotiateVersion=1");
                expReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", expiredToken);
                var expResp = await http.SendAsync(expReq);
                if (expResp.StatusCode != HttpStatusCode.Unauthorized)
                    throw new InvalidOperationException($"Expected 401 for expired token on /authRefreshHub, got {(int)expResp.StatusCode}");

                // Negotiate with valid userA token, then prove userB refresh fails with 403 user_changed and veto fails with 403 permission_change_rejected
                var negReq = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/negotiate?negotiateVersion=1");
                negReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", validToken);
                var negResp = await http.SendAsync(negReq);
                negResp.EnsureSuccessStatusCode();
                var negObj = JsonNode.Parse(await negResp.Content.ReadAsStringAsync())!.AsObject();
                var connToken = negObj["connectionToken"]!.GetValue<string>();
                if (negObj["tokenLifetimeSeconds"]?.GetValue<int>() is not > 0)
                    throw new InvalidOperationException("Expected positive tokenLifetimeSeconds on /authRefreshHub negotiate");

                // Open WS so connection is active
                using var ws = new ClientWebSocket();
                ws.Options.SetRequestHeader("Authorization", $"Bearer {validToken}");
                await ws.ConnectAsync(new Uri(wsBase, $"/authRefreshHub?id={Uri.EscapeDataString(connToken)}"), deadline.Token);
                await ws.SendAsync(Encoding.UTF8.GetBytes("{\"protocol\":\"json\",\"version\":1}\u001e"), WebSocketMessageType.Text, true, deadline.Token);
                var buf = new byte[1024];
                _ = await ws.ReceiveAsync(buf, deadline.Token);

                // Wrong user refresh -> 403 user_changed (ASP.NET Core 11.0.1 reads X-SignalR-Connection-Token header)
                var (userBToken, _) = tokens.Mint("userB", "tenant1", ["protected"], lifetimeSeconds: 3600);
                var refB = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/refresh");
                refB.Headers.Authorization = new AuthenticationHeaderValue("Bearer", userBToken);
                refB.Headers.Add("X-SignalR-Connection-Token", connToken);
                var refBResp = await http.SendAsync(refB);
                var refBBody = await refBResp.Content.ReadAsStringAsync();
                if (refBResp.StatusCode != HttpStatusCode.Forbidden || !refBBody.Contains("user_changed", StringComparison.Ordinal))
                    throw new InvalidOperationException($"Expected 403 user_changed, got {(int)refBResp.StatusCode}: {refBBody}");

                await HostChecks.VerifyTenantAsync(http, tokens, connToken);

                // Vetoed same-user refresh -> 403 permission_change_rejected
                state.Policy.VetoRefresh = true;
                var (userARefresh, _) = tokens.Mint("userA", "tenant1", ["protected"], lifetimeSeconds: 3600);
                var refVeto = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/refresh");
                refVeto.Headers.Authorization = new AuthenticationHeaderValue("Bearer", userARefresh);
                refVeto.Headers.Add("X-SignalR-Connection-Token", connToken);
                var refVetoResp = await http.SendAsync(refVeto);
                var refVetoBody = await refVetoResp.Content.ReadAsStringAsync();
                if (refVetoResp.StatusCode != HttpStatusCode.Forbidden || !refVetoBody.Contains("permission_change_rejected", StringComparison.Ordinal))
                    throw new InvalidOperationException($"Expected 403 permission_change_rejected, got {(int)refVetoResp.StatusCode}: {refVetoBody}");

                // Allowed refresh -> 200 with positive tokenLifetimeSeconds
                state.Policy.VetoRefresh = false;
                var refOk = new HttpRequestMessage(HttpMethod.Post, "/authRefreshHub/refresh");
                refOk.Headers.Authorization = new AuthenticationHeaderValue("Bearer", userARefresh);
                refOk.Headers.Add("X-SignalR-Connection-Token", connToken);
                var refOkResp = await http.SendAsync(refOk);
                refOkResp.EnsureSuccessStatusCode();
                var refOkObj = JsonNode.Parse(await refOkResp.Content.ReadAsStringAsync())!.AsObject();
                if (refOkObj["tokenLifetimeSeconds"]?.GetValue<int>() is not > 0)
                    throw new InvalidOperationException("Expected positive tokenLifetimeSeconds on successful refresh");

                await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "done", deadline.Token);
            }

            await HostChecks.VerifyRoutingAsync(primaryUri, tokens);
            Console.WriteLine("ReferenceHost --self-verify PASS (configuration, barriers, challenge, incorrect-protocol, dropped-call, expired-identity, user_changed, cross-tenant, permission_change_rejected, refresh-ok, tenant-routing)");
            return 0;
        }
        finally
        {
            await app.StopAsync();
        }
    }
}
