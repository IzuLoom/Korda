using System.Collections.Concurrent;
using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.SignalR;

namespace Korda.SignalR.Driver;

public sealed record ObservationRecord(
    [property: JsonPropertyName("runId")] string RunId,
    [property: JsonPropertyName("attempt")] string Attempt,
    [property: JsonPropertyName("case")] string Case,
    [property: JsonPropertyName("variant")] string Variant,
    [property: JsonPropertyName("source")] string Source,
    [property: JsonPropertyName("step")] string Step,
    [property: JsonPropertyName("processRole")] string ProcessRole,
    [property: JsonPropertyName("profile")] string Profile,
    [property: JsonPropertyName("transport")] string? Transport,
    [property: JsonPropertyName("encoding")] string? Encoding,
    [property: JsonPropertyName("hubVersion")] int? HubVersion,
    [property: JsonPropertyName("direction")] string? Direction,
    [property: JsonPropertyName("connectionAlias")] string? ConnectionAlias,
    [property: JsonPropertyName("invocationAlias")] string? InvocationAlias,
    [property: JsonPropertyName("event")] string Event,
    [property: JsonPropertyName("ordinal")] int? Ordinal,
    [property: JsonPropertyName("payloadDigest")] string? PayloadDigest,
    [property: JsonPropertyName("frameLength")] int? FrameLength,
    [property: JsonPropertyName("splitOffset")] int? SplitOffset,
    [property: JsonPropertyName("faultPhase")] string? FaultPhase,
    [property: JsonPropertyName("outcome")] string Outcome,
    [property: JsonPropertyName("errorClass")] string? ErrorClass,
    [property: JsonPropertyName("dispatchCount")] int? DispatchCount,
    [property: JsonPropertyName("cancelled")] bool? Cancelled,
    [property: JsonPropertyName("resourceDelta")] int? ResourceDelta,
    [property: JsonPropertyName("elapsedNanos")] long ElapsedNanos
);

public sealed record CaseOutcome(
    string CaseId,
    string Variant,
    string Transport,
    string Encoding,
    bool Passed,
    bool NegativeControl,
    string? Error,
    long ElapsedMs
);

public static partial class SecretRedactor
{
    [GeneratedRegex(@"([?&](?:access_token|id|token|code)=)[^&\s""'`]+", RegexOptions.IgnoreCase)]
    private static partial Regex QuerySecretRegex();

    [GeneratedRegex(@"(Bearer\s+)[A-Za-z0-9._~+/=-]+", RegexOptions.IgnoreCase)]
    private static partial Regex BearerRegex();

    [GeneratedRegex(@"(X-(?:Lab|Relay)-Control-Token\s*:\s*)[^\r\n]+", RegexOptions.IgnoreCase)]
    private static partial Regex ControlHeaderRegex();

    public static string Redact(string? input)
    {
        if (string.IsNullOrEmpty(input))
        {
            return "";
        }
        var s = QuerySecretRegex().Replace(input, "$1<redacted>");
        s = BearerRegex().Replace(s, "$1<redacted>");
        s = ControlHeaderRegex().Replace(s, "$1<redacted>");
        return s;
    }

    public static string ClassifyError(Exception? ex)
    {
        if (ex is null)
        {
            return "UnknownError";
        }
        if (ex is HubException)
        {
            return "HubException";
        }
        if (ex is OperationCanceledException or TimeoutException)
        {
            return ex is TimeoutException ? "TimeoutException" : "OperationCanceledException";
        }
        if (ex is HttpRequestException hre)
        {
            if (hre.StatusCode is { } code)
            {
                return $"Http{(int)code}{code}";
            }
            return "HttpRequestException";
        }
        return ex.GetType().Name;
    }
}

public static class PayloadDigests
{
    public static string Sha256Hex(byte[] bytes)
        => Convert.ToHexStringLower(SHA256.HashData(bytes));

    public static string Sha256Hex(string utf8)
        => Sha256Hex(Encoding.UTF8.GetBytes(utf8));

    public static string DigestValue(object? value)
    {
        if (value is byte[] raw)
        {
            return Sha256Hex(raw);
        }
        var json = JsonSerializer.Serialize(value);
        using var doc = JsonDocument.Parse(json);
        var canonical = Canonicalize(doc.RootElement);
        return Sha256Hex(canonical);
    }

    private static string Canonicalize(JsonElement el)
    {
        switch (el.ValueKind)
        {
            case JsonValueKind.Object:
                var props = el.EnumerateObject()
                    .OrderBy(p => p.Name, StringComparer.Ordinal)
                    .Select(p => $"{JsonSerializer.Serialize(p.Name)}:{Canonicalize(p.Value)}");
                return "{" + string.Join(",", props) + "}";
            case JsonValueKind.Array:
                return "[" + string.Join(",", el.EnumerateArray().Select(Canonicalize)) + "]";
            default:
                return el.GetRawText();
        }
    }
}

public sealed class AliasRegistry
{
    private readonly ConcurrentDictionary<string, string> _connections = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, string> _invocations = new(StringComparer.Ordinal);
    private int _nextConn;
    private int _nextInv;

    public string? ConnectionAlias(string? connectionId)
    {
        if (string.IsNullOrEmpty(connectionId))
        {
            return null;
        }
        return _connections.GetOrAdd(connectionId, _ => $"c{Interlocked.Increment(ref _nextConn)}");
    }

    public string? InvocationAlias(string? direction, string? invocationId)
    {
        if (string.IsNullOrEmpty(invocationId))
        {
            return null;
        }
        var dir = direction ?? "client_to_server";
        var prefix = dir == "server_to_client" ? "s" : "i";
        return _invocations.GetOrAdd($"{dir}:{invocationId}", _ => $"{prefix}{Interlocked.Increment(ref _nextInv)}");
    }
}

public sealed class ObservationWriter : IDisposable
{
    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.Never,
        WriteIndented = false,
    };

    private readonly object _lock = new();
    private readonly StreamWriter? _fileWriter;
    private readonly IncrementalHash _hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
    private readonly long _startTimestamp = Stopwatch.GetTimestamp();
    private readonly string _runId;
    private readonly string _attempt;
    private readonly string _profile;
    private readonly string _processRole;
    private int _count;

    public ObservationWriter(string? outputPath, string runId, string attempt, string profile, string processRole = "dotnet-driver")
    {
        _runId = runId;
        _attempt = attempt;
        _profile = profile;
        _processRole = processRole;
        if (!string.IsNullOrWhiteSpace(outputPath))
        {
            var full = Path.GetFullPath(outputPath);
            var dir = Path.GetDirectoryName(full);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }
            _fileWriter = new StreamWriter(new FileStream(full, FileMode.Create, FileAccess.Write, FileShare.Read), new UTF8Encoding(false))
            {
                AutoFlush = true,
            };
        }
    }

    public long ElapsedNanos()
    {
        var elapsed = Stopwatch.GetElapsedTime(_startTimestamp);
        return (long)(elapsed.TotalNanoseconds);
    }

    public ObservationRecord Emit(
        string caseId,
        string variant,
        string step,
        string eventName,
        string outcome,
        string? transport = null,
        string? encoding = null,
        int? hubVersion = null,
        string? direction = "client_to_server",
        string? connectionAlias = null,
        string? invocationAlias = null,
        int? ordinal = null,
        object? payload = null,
        string? payloadDigestOverride = null,
        int? frameLength = null,
        int? splitOffset = null,
        string? faultPhase = null,
        string? errorClass = null,
        int? dispatchCount = null,
        bool? cancelled = null,
        int? resourceDelta = null,
        string? source = null)
    {
        var digest = payloadDigestOverride ?? (payload is not null ? PayloadDigests.DigestValue(payload) : null);
        var rec = new ObservationRecord(
            RunId: _runId,
            Attempt: _attempt,
            Case: caseId,
            Variant: variant,
            Source: source ?? "dotnet-driver",
            Step: step,
            ProcessRole: _processRole,
            Profile: _profile,
            Transport: transport,
            Encoding: encoding,
            HubVersion: hubVersion,
            Direction: direction,
            ConnectionAlias: connectionAlias,
            InvocationAlias: invocationAlias,
            Event: eventName,
            Ordinal: ordinal,
            PayloadDigest: digest,
            FrameLength: frameLength,
            SplitOffset: splitOffset,
            FaultPhase: faultPhase,
            Outcome: outcome,
            ErrorClass: errorClass,
            DispatchCount: dispatchCount,
            Cancelled: cancelled,
            ResourceDelta: resourceDelta,
            ElapsedNanos: ElapsedNanos()
        );

        var line = JsonSerializer.Serialize(rec, JsonOpts) + "\n";
        var bytes = Encoding.UTF8.GetBytes(line);
        lock (_lock)
        {
            _hash.AppendData(bytes);
            _count++;
            if (_fileWriter is not null)
            {
                _fileWriter.Write(line);
            }
            else
            {
                Console.Out.Write(line);
            }
        }
        return rec;
    }

    public int RecordCount
    {
        get { lock (_lock) return _count; }
    }

    public string CloseAndDigest()
    {
        lock (_lock)
        {
            _fileWriter?.Flush();
            _fileWriter?.Dispose();
            return Convert.ToHexStringLower(_hash.GetCurrentHash());
        }
    }

    public void Dispose()
    {
        _fileWriter?.Dispose();
        _hash.Dispose();
    }
}
