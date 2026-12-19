using System.Collections.Concurrent;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using Microsoft.AspNetCore.Authentication;
using Microsoft.Extensions.Options;

namespace Korda.SignalR.ReferenceHost;

public sealed record LabTokenPayload(
    string Sub,
    string Tenant,
    string[] Scopes,
    long? ExpUnixSeconds,
    string TokenId);

/// <summary>
/// Ephemeral HMAC-SHA256 token authority for ReferenceHost.
/// Never logs raw tokens or query strings.
/// </summary>
public sealed class LabTokenService
{
    public const string SchemeName = "LabToken";

    public static bool IsSubject(string subject) => subject is "userA" or "userB" or "userC";

    // The dispatcher and SignalR's default user router both read NameIdentifier.
    // The private issuer only admits the two fixture tenants.
    public static string OwnerKey(string tenant, string subject) => $"{tenant}:{subject}";

    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
    };

    private readonly byte[] _key;
    private readonly ConcurrentDictionary<string, byte> _revokedTokenIds = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, byte> _revokedSubjects = new(StringComparer.Ordinal);

    public LabTokenService(byte[] secretKey)
    {
        if (secretKey.Length < 16)
            throw new ArgumentException("Auth secret key must be at least 16 bytes");
        _key = (byte[])secretKey.Clone();
    }

    public (string Token, LabTokenPayload Payload) Mint(
        string sub,
        string tenant,
        string[] scopes,
        long? lifetimeSeconds,
        long? explicitExpUnixSeconds = null,
        string? tokenId = null)
    {
        long? exp = explicitExpUnixSeconds;
        if (exp is null && lifetimeSeconds is not null)
        {
            var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            // Support oversized lifetimes (e.g. > int.MaxValue) without overflow up to DateTimeOffset.MaxValue
            var maxUnix = DateTimeOffset.MaxValue.ToUnixTimeSeconds() - 60;
            var candidate = now + lifetimeSeconds.Value;
            exp = Math.Min(candidate, maxUnix);
        }

        var payload = new LabTokenPayload(
            string.IsNullOrWhiteSpace(sub) ? "userA" : sub,
            string.IsNullOrWhiteSpace(tenant) ? "tenant1" : tenant,
            scopes ?? [],
            exp,
            string.IsNullOrWhiteSpace(tokenId) ? Guid.NewGuid().ToString("N") : tokenId);

        var payloadJson = JsonSerializer.SerializeToUtf8Bytes(payload, JsonOpts);
        var payloadB64 = Base64UrlEncode(payloadJson);
        var sig = HMACSHA256.HashData(_key, Encoding.ASCII.GetBytes(payloadB64));
        var token = $"{payloadB64}.{Base64UrlEncode(sig)}";
        return (token, payload);
    }

    public void RevokeToken(string tokenId) => _revokedTokenIds[tokenId] = 1;

    public void RevokeSubject(string sub, string tenant) => _revokedSubjects[OwnerKey(tenant, sub)] = 1;

    public void ClearRevocations()
    {
        _revokedTokenIds.Clear();
        _revokedSubjects.Clear();
    }

    public bool TryValidate(string token, out LabTokenPayload? payload, out string? failureReason)
    {
        payload = null;
        failureReason = null;

        if (string.IsNullOrWhiteSpace(token))
        {
            failureReason = "empty_token";
            return false;
        }
        var dot = token.IndexOf('.');
        if (dot <= 0 || dot == token.Length - 1 || token.IndexOf('.', dot + 1) >= 0)
        {
            failureReason = "malformed_token";
            return false;
        }
        var payloadB64 = token[..dot];
        var sigB64 = token[(dot + 1)..];
        byte[] providedSig;
        byte[] payloadBytes;
        try
        {
            providedSig = Base64UrlDecode(sigB64);
            payloadBytes = Base64UrlDecode(payloadB64);
        }
        catch
        {
            failureReason = "invalid_encoding";
            return false;
        }

        var expectedSig = HMACSHA256.HashData(_key, Encoding.ASCII.GetBytes(payloadB64));
        if (!CryptographicOperations.FixedTimeEquals(expectedSig, providedSig))
        {
            failureReason = "invalid_signature";
            return false;
        }

        try
        {
            payload = JsonSerializer.Deserialize<LabTokenPayload>(payloadBytes, JsonOpts);
        }
        catch
        {
            failureReason = "invalid_payload";
            return false;
        }

        if (payload is null || !IsSubject(payload.Sub) || payload.Tenant is not ("tenant1" or "tenant2"))
        {
            failureReason = "invalid_fixture_identity";
            return false;
        }

        if (_revokedTokenIds.ContainsKey(payload.TokenId) || _revokedSubjects.ContainsKey(OwnerKey(payload.Tenant, payload.Sub)))
        {
            failureReason = "token_revoked";
            return false;
        }

        if (payload.ExpUnixSeconds is long exp)
        {
            var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (exp <= now)
            {
                failureReason = "token_expired";
                return false;
            }
        }

        return true;
    }

    private static string Base64UrlEncode(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static byte[] Base64UrlDecode(string s)
    {
        var padded = s.Replace('-', '+').Replace('_', '/');
        switch (padded.Length % 4)
        {
            case 2: padded += "=="; break;
            case 3: padded += "="; break;
        }
        return Convert.FromBase64String(padded);
    }
}

public sealed class LabTokenAuthHandler : AuthenticationHandler<AuthenticationSchemeOptions>
{
    private readonly LabTokenService _tokens;

    public LabTokenAuthHandler(
        IOptionsMonitor<AuthenticationSchemeOptions> options,
        ILoggerFactory logger,
        UrlEncoder encoder,
        LabTokenService tokens)
        : base(options, logger, encoder)
    {
        _tokens = tokens;
    }

    protected override Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        string? rawToken = null;
        if (Request.Headers.TryGetValue("Authorization", out var authValues))
        {
            var header = authValues.FirstOrDefault();
            if (!string.IsNullOrEmpty(header) && header.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
            {
                rawToken = header["Bearer ".Length..].Trim();
            }
        }
        if (string.IsNullOrEmpty(rawToken) && Request.Query.TryGetValue("access_token", out var queryToken))
        {
            rawToken = queryToken.FirstOrDefault();
        }

        if (string.IsNullOrEmpty(rawToken))
        {
            return Task.FromResult(AuthenticateResult.NoResult());
        }

        if (!_tokens.TryValidate(rawToken, out var payload, out var reason) || payload is null)
        {
            return Task.FromResult(AuthenticateResult.Fail(reason ?? "invalid_token"));
        }

        var claims = new List<Claim>
        {
            new(ClaimTypes.NameIdentifier, LabTokenService.OwnerKey(payload.Tenant, payload.Sub)),
            new(ClaimTypes.Name, payload.Sub),
            new("tenant", payload.Tenant),
            new("jti", payload.TokenId),
        };
        foreach (var scope in payload.Scopes)
        {
            claims.Add(new Claim("scope", scope));
        }

        var identity = new ClaimsIdentity(claims, Scheme.Name);
        var principal = new ClaimsPrincipal(identity);
        var props = new AuthenticationProperties();
        if (payload.ExpUnixSeconds is long exp)
        {
            props.ExpiresUtc = DateTimeOffset.FromUnixTimeSeconds(exp);
        }

        var ticket = new AuthenticationTicket(principal, props, Scheme.Name);
        return Task.FromResult(AuthenticateResult.Success(ticket));
    }
}
