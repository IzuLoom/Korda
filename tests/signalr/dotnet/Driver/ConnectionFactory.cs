using System.Buffers;
using System.Collections.Concurrent;
using System.Net;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Connections;
using Microsoft.AspNetCore.Http.Connections;
using Microsoft.AspNetCore.Http.Connections.Client;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Client;
using Microsoft.AspNetCore.SignalR.Protocol;
using Microsoft.Extensions.DependencyInjection;

namespace Korda.SignalR.Driver;

public sealed record WireFrameRecord(
    string Direction,
    string Encoding,
    string MessageType,
    string? InvocationId,
    bool HasResult,
    bool ResultIsNull,
    string? Error,
    int FrameLength,
    string? RawText
);

public sealed class ConnectionProbe
{
    public int NegotiateCount => _negotiateCount;
    private int _negotiateCount;

    public bool AdvertisedTextOnlySse { get; private set; }
    public bool LastUseStatefulReconnect { get; private set; }
    public int LastNegotiateVersion { get; private set; }
    public int? LastTokenLifetimeSeconds { get; private set; }
    public string? ObservedTransport { get; private set; }
    private readonly ConcurrentQueue<HandshakeRequestMessage> _handshakes = new();
    public int HandshakeCount => _handshakes.Count;
    public int ObservedHubVersion => _handshakes.TryPeek(out var first)
        ? first.Version : throw new InvalidOperationException("Missing Hub handshake");
    public int InboundSequenceCount => _inboundSequenceCount;
    private int _inboundSequenceCount;
    public int OutboundSequenceCount => _outboundSequenceCount;
    private int _outboundSequenceCount;
    public int InboundAckCount => _inboundAckCount;
    private int _inboundAckCount;
    public int OutboundAckCount => _outboundAckCount;
    private int _outboundAckCount;
    public int WebSocketFactoryCalls => _wsFactoryCalls;
    private int _wsFactoryCalls;

    public ConcurrentQueue<HttpStatusCode> RefreshStatuses { get; } = new();
    public ConcurrentQueue<WireFrameRecord> Frames { get; } = new();

    // SR-I10 can pause one successful GET before the client starts its next poll.
    internal Func<CancellationToken, Task>? BeforeNextPoll;

    internal void RecordNegotiate(string responseBody)
    {
        Interlocked.Increment(ref _negotiateCount);
        try
        {
            using var doc = JsonDocument.Parse(responseBody);
            var root = doc.RootElement;
            if (root.TryGetProperty("negotiateVersion", out var v) && v.TryGetInt32(out var iv))
            {
                LastNegotiateVersion = iv;
            }
            AdvertisedTextOnlySse = root.GetProperty("availableTransports").EnumerateArray()
                .Any(t => t.GetProperty("transport").GetString() == "ServerSentEvents" &&
                          t.GetProperty("transferFormats").EnumerateArray().Select(f => f.GetString()).SequenceEqual(["Text"]));
            LastUseStatefulReconnect = root.TryGetProperty("useStatefulReconnect", out var sr) && sr.ValueKind == JsonValueKind.True;
            if (root.TryGetProperty("tokenLifetimeSeconds", out var ttl) && ttl.TryGetInt32(out var ttlSec))
            {
                LastTokenLifetimeSeconds = ttlSec;
            }
        }
        catch
        {
            // Malformed negotiate JSON handled by SignalR client
        }
    }

    internal void RecordTransport(string transport)
    {
        ObservedTransport = transport;
    }

    internal void RecordWsAttempt()
    {
        Interlocked.Increment(ref _wsFactoryCalls);
    }

    /// <summary>Decode the initial outbound record on each new logical connection, before ordinary traffic.</summary>
    internal void RecordHandshake(ReadOnlyMemory<byte> bytes)
    {
        var input = new ReadOnlySequence<byte>(bytes);
        if (!HandshakeProtocol.TryParseRequestMessage(ref input, out var request) || !input.IsEmpty)
            throw new InvalidOperationException("Expected a single complete Hub handshake in the first flush");
        _handshakes.Enqueue(request);
    }

    /// <summary>Require all observed starts, including a stop/start cycle, to match the requested codec and version.</summary>
    public void AssertHandshake(string encoding, int version)
    {
        if (_handshakes.IsEmpty)
            throw new InvalidOperationException("Missing Hub handshake");
        foreach (var request in _handshakes)
        {
            if (request.Protocol != encoding || request.Version != version)
                throw new InvalidOperationException(
                    $"Handshake mismatch: expected {encoding} v{version}, got {request.Protocol} v{request.Version}");
        }
    }

    internal void RecordFrame(WireFrameRecord frame, HubMessage message)
    {
        Frames.Enqueue(frame);
        if (message is SequenceMessage)
        {
            if (frame.Direction == "server_to_client") Interlocked.Increment(ref _inboundSequenceCount);
            else Interlocked.Increment(ref _outboundSequenceCount);
        }
        else if (message is AckMessage)
        {
            if (frame.Direction == "server_to_client") Interlocked.Increment(ref _inboundAckCount);
            else Interlocked.Increment(ref _outboundAckCount);
        }
    }

    public void AssertTransportMatched(string expectedTransport)
    {
        if (expectedTransport == "Auto")
        {
            return;
        }
        var norm = expectedTransport == "DirectWebSockets" ? "WebSockets" : expectedTransport;
        if (string.IsNullOrEmpty(ObservedTransport))
        {
            throw new InvalidOperationException($"Expected active transport '{norm}', but no transport activation was observed");
        }
        if (!string.Equals(ObservedTransport, norm, StringComparison.Ordinal))
        {
            throw new InvalidOperationException($"Transport mismatch: expected '{norm}', observed '{ObservedTransport}'");
        }
    }
}

internal sealed class ObservingHttpHandler : DelegatingHandler
{
    private readonly ConnectionProbe _probe;

    public ObservingHttpHandler(HttpMessageHandler innerHandler, ConnectionProbe probe)
        : base(innerHandler)
    {
        _probe = probe;
    }

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var path = request.RequestUri?.AbsolutePath ?? "";
        var accept = request.Headers.Accept.ToString();
        if (request.Method == HttpMethod.Get)
        {
            if (accept.Contains("text/event-stream", StringComparison.OrdinalIgnoreCase))
            {
                _probe.RecordTransport("ServerSentEvents");
            }
            else if (!path.EndsWith("/negotiate", StringComparison.Ordinal))
            {
                _probe.RecordTransport("LongPolling");
            }
        }
        else if (request.Method == HttpMethod.Delete)
        {
            _probe.RecordTransport("LongPolling");
        }

        var response = await base.SendAsync(request, cancellationToken);

        if (request.Method == HttpMethod.Get && response.StatusCode == HttpStatusCode.OK &&
            Interlocked.Exchange(ref _probe.BeforeNextPoll, null) is { } pause)
        {
            try { await pause(cancellationToken); }
            catch { response.Dispose(); throw; }
        }

        if (request.Method == HttpMethod.Post && path.EndsWith("/negotiate", StringComparison.Ordinal))
        {
            if (response.IsSuccessStatusCode)
            {
                var body = await response.Content.ReadAsStringAsync(cancellationToken);
                _probe.RecordNegotiate(body);
            }
        }
        else if (request.Method == HttpMethod.Post && path.EndsWith("/refresh", StringComparison.Ordinal))
        {
            _probe.RefreshStatuses.Enqueue(response.StatusCode);
        }

        return response;
    }
}

internal sealed class ObservingHubProtocol : IHubProtocol
{
    private readonly IHubProtocol _inner;
    private readonly ConnectionProbe _probe;
    private readonly string _encoding;

    public ObservingHubProtocol(IHubProtocol inner, ConnectionProbe probe, string encoding)
    {
        _inner = inner;
        _probe = probe;
        _encoding = encoding;
    }

    public string Name => _inner.Name;
    public int Version => _inner.Version;
    public TransferFormat TransferFormat => _inner.TransferFormat;

    public bool IsVersionSupported(int version) => _inner.IsVersionSupported(version);

    public bool TryParseMessage(
        ref ReadOnlySequence<byte> input,
        IInvocationBinder binder,
        [System.Diagnostics.CodeAnalysis.NotNullWhen(true)] out HubMessage? message)
    {
        var before = input;
        var ok = _inner.TryParseMessage(ref input, binder, out message);
        if (ok && message is not null)
        {
            var consumed = (int)(before.Length - input.Length);
            string? rawText = null;
            if (_encoding == "json" && consumed > 0 && consumed <= 65536)
            {
                rawText = Encoding.UTF8.GetString(before.Slice(0, consumed).ToArray());
            }
            var (invId, hasResult, isNull, err) = ExtractMeta(message);
            _probe.RecordFrame(new WireFrameRecord(
                "server_to_client",
                _encoding,
                message.GetType().Name,
                invId,
                hasResult,
                isNull,
                err,
                consumed,
                rawText), message);
        }
        return ok;
    }

    public void WriteMessage(HubMessage message, IBufferWriter<byte> output)
    {
        var bytes = _inner.GetMessageBytes(message);
        output.Write(bytes.Span);
        string? rawText = _encoding == "json" && bytes.Length <= 65536
            ? Encoding.UTF8.GetString(bytes.Span)
            : null;
        var (invId, hasResult, isNull, err) = ExtractMeta(message);
        _probe.RecordFrame(new WireFrameRecord(
            "client_to_server",
            _encoding,
            message.GetType().Name,
            invId,
            hasResult,
            isNull,
            err,
            bytes.Length,
            rawText), message);
    }

    public ReadOnlyMemory<byte> GetMessageBytes(HubMessage message)
    {
        var bytes = _inner.GetMessageBytes(message);
        string? rawText = _encoding == "json" && bytes.Length <= 65536
            ? Encoding.UTF8.GetString(bytes.Span)
            : null;
        var (invId, hasResult, isNull, err) = ExtractMeta(message);
        _probe.RecordFrame(new WireFrameRecord(
            "client_to_server",
            _encoding,
            message.GetType().Name,
            invId,
            hasResult,
            isNull,
            err,
            bytes.Length,
            rawText), message);
        return bytes;
    }

    private static (string? InvId, bool HasResult, bool ResultIsNull, string? Error) ExtractMeta(HubMessage msg)
    {
        return msg switch
        {
            CompletionMessage c => (c.InvocationId, c.HasResult, c.HasResult && c.Result is null, c.Error),
            HubInvocationMessage h => (h.InvocationId, false, false, null),
            CloseMessage cl => (null, false, false, cl.Error),
            _ => (null, false, false, null),
        };
    }
}

public sealed record ConnectionBuildOptions(
    string Url,
    string Transport,
    string Encoding,
    Func<Task<string?>>? AccessTokenProvider = null,
    X509Certificate2? PrivateCa = null,
    TimeSpan[]? AutomaticReconnectDelays = null,
    bool StatefulReconnect = false,
    bool EnableAuthRefresh = false,
    bool AutoAuthRefresh = false,
    TimeSpan? RefreshBeforeExpiration = null,
    bool SkipNegotiationOverride = false
);

public static class ConnectionFactory
{
    public static (HubConnection Connection, ConnectionProbe Probe) Build(ConnectionBuildOptions opts)
    {
        var probe = new ConnectionProbe();
        var (transportType, skipNegotiation) = MapTransport(opts.Transport);
        if (opts.SkipNegotiationOverride)
        {
            skipNegotiation = true;
        }

        var builder = new HubConnectionBuilder()
            .WithUrl(opts.Url, httpOpts =>
            {
                if (transportType.HasValue)
                {
                    httpOpts.Transports = transportType.Value;
                }
                if (skipNegotiation)
                {
                    httpOpts.SkipNegotiation = true;
                }
                if (opts.AccessTokenProvider is not null)
                {
                    httpOpts.AccessTokenProvider = opts.AccessTokenProvider;
                }
                httpOpts.HttpMessageHandlerFactory = inner =>
                {
                    if (inner is HttpClientHandler hch && opts.PrivateCa is not null)
                    {
                        hch.ServerCertificateCustomValidationCallback = (_, cert, chain, errors) =>
                            TlsFactory.ValidateCertificate(cert, chain, errors, opts.PrivateCa);
                    }
                    return new ObservingHttpHandler(inner, probe);
                };
                httpOpts.WebSocketConfiguration = wsOpts =>
                {
                    probe.RecordWsAttempt();
                    if (opts.PrivateCa is not null)
                    {
                        wsOpts.RemoteCertificateValidationCallback = (_, cert, chain, errors) =>
                            TlsFactory.ValidateCertificate(cert, chain, errors, opts.PrivateCa);
                    }
                };
                httpOpts.WebSocketFactory = async (context, ct) =>
                {
                    probe.RecordWsAttempt();
                    var ws = new System.Net.WebSockets.ClientWebSocket();
                    ws.Options.HttpVersion = HttpVersion.Version11;
                    ws.Options.HttpVersionPolicy = HttpVersionPolicy.RequestVersionExact;
                    if (opts.PrivateCa is not null)
                    {
                        ws.Options.RemoteCertificateValidationCallback = (_, cert, chain, errors) =>
                            TlsFactory.ValidateCertificate(cert, chain, errors, opts.PrivateCa);
                    }
                    if (context.Options.Headers is not null)
                    {
                        foreach (var kv in context.Options.Headers)
                        {
                            ws.Options.SetRequestHeader(kv.Key, kv.Value);
                        }
                    }
                    var tokenProvider = context.Options.AccessTokenProvider ?? opts.AccessTokenProvider;
                    if (tokenProvider is not null)
                    {
                        var tok = await tokenProvider();
                        if (!string.IsNullOrEmpty(tok))
                        {
                            ws.Options.SetRequestHeader("Authorization", $"Bearer {tok}");
                        }
                    }
                    await ws.ConnectAsync(context.Uri, ct);
                    probe.RecordTransport("WebSockets");
                    return ws;
                };
            });

        // HubConnection emits the handshake independently of IHubProtocol, before the first Hub message.
        builder.Services.AddSingleton<HttpConnectionFactory>();
        builder.Services.AddSingleton<IConnectionFactory>(services =>
            new HandshakeConnectionFactory(services.GetRequiredService<HttpConnectionFactory>(), probe));

        if (opts.Encoding == "messagepack")
        {
            builder.AddMessagePackProtocol();
            builder.Services.AddSingleton<IHubProtocol>(sp =>
                new ObservingHubProtocol(new MessagePackHubProtocol(), probe, "messagepack"));
        }
        else
        {
            builder.AddJsonProtocol();
            builder.Services.AddSingleton<IHubProtocol>(sp =>
                new ObservingHubProtocol(new JsonHubProtocol(), probe, "json"));
        }

        if (opts.AutomaticReconnectDelays is not null)
        {
            builder.WithAutomaticReconnect(opts.AutomaticReconnectDelays);
        }

        if (opts.StatefulReconnect)
        {
            builder.WithStatefulReconnect();
        }

        if (opts.EnableAuthRefresh)
        {
            builder.WithAuthenticationRefresh(refreshOpts =>
            {
                refreshOpts.EnableAutoRefresh = opts.AutoAuthRefresh;
                if (opts.RefreshBeforeExpiration.HasValue)
                {
                    refreshOpts.RefreshBeforeExpiration = opts.RefreshBeforeExpiration.Value;
                }
            });
        }

        return (builder.Build(), probe);
    }

    private static (HttpTransportType? Transport, bool SkipNegotiation) MapTransport(string mode)
    {
        return mode switch
        {
            "WebSockets" => (HttpTransportType.WebSockets, false),
            "ServerSentEvents" => (HttpTransportType.ServerSentEvents, false),
            "LongPolling" => (HttpTransportType.LongPolling, false),
            "DirectWebSockets" => (HttpTransportType.WebSockets, true),
            "Auto" => (null, false),
            _ => throw new ArgumentException($"Unsupported transport mode: {mode}"),
        };
    }
}
