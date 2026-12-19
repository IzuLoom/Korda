using System.Runtime.CompilerServices;
using System.Text;
using System.Text.Json.Serialization;
using System.Threading.Channels;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http.Connections.Features;
using Microsoft.AspNetCore.SignalR;

namespace Korda.SignalR.ReferenceHost;

public sealed class TsCustomObject
{
    [JsonPropertyName("Name")]
    public string? Name { get; set; }

    [JsonPropertyName("Value")]
    public int Value { get; set; }
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class DefaultHub : Hub
{
    private readonly LabState _state;

    public DefaultHub(LabState state) => _state = state;

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/default", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/default", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string HelloWorld()
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "HelloWorld");
        return "Hello World!";
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    public string GetCallerConnectionId() => Context.ConnectionId;

    public Task CallEcho(string? message)
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "CallEcho");
        return Clients.Client(Context.ConnectionId).SendAsync("Echo", message);
    }

    public Task CallHandlerThatDoesntExist()
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "CallHandlerThatDoesntExist");
        return Clients.Client(Context.ConnectionId).SendAsync("NoClientHandler");
    }

    public string InvokeException()
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "InvokeException");
        throw new InvalidOperationException("internal-unexposed-failure");
    }

    public string SafeFailure()
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "SafeFailure");
        throw new HubException("test-denied");
    }

    public void Abort()
    {
        _state.RecordEvent("hub_call", "/default", Context.ConnectionId, Context.UserIdentifier, "Abort");
        Context.Abort();
    }

    public async IAsyncEnumerable<int> Stream(int count, [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, $"Stream:{count}");
        try
        {
            for (var i = 0; i < count; i++)
            {
                cancellationToken.ThrowIfCancellationRequested();
                yield return i;
                await Task.Delay(5, cancellationToken);
            }
            _state.RecordEvent("stream_complete", "/default", Context.ConnectionId, Context.UserIdentifier, $"Stream:{count}");
        }
        finally
        {
            if (cancellationToken.IsCancellationRequested)
            {
                _state.RecordEvent("stream_canceled", "/default", Context.ConnectionId, Context.UserIdentifier, $"Stream:{count}");
            }
        }
    }

    public ChannelReader<int> StreamException()
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamException");
        throw new InvalidOperationException("internal-stream-exception");
    }

    public ChannelReader<string> StreamBroken()
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamBroken");
        return null!;
    }

    public ChannelReader<string> StreamEcho(ChannelReader<string> source)
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamEcho");
        var output = Channel.CreateUnbounded<string>();
        var connId = Context.ConnectionId;
        var user = Context.UserIdentifier;
        _ = Task.Run(async () =>
        {
            try
            {
                while (await source.WaitToReadAsync())
                {
                    while (source.TryRead(out var item))
                    {
                        await output.Writer.WriteAsync(item);
                    }
                }
                output.Writer.TryComplete();
                _state.RecordEvent("stream_complete", "/default", connId, user, "StreamEcho");
            }
            catch (Exception ex)
            {
                output.Writer.TryComplete(ex);
                _state.RecordEvent("stream_error", "/default", connId, user, $"StreamEcho:{ex.GetType().Name}");
            }
        });
        return output.Reader;
    }

    public ChannelReader<int> StreamEchoInt(ChannelReader<int> source)
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamEchoInt");
        var output = Channel.CreateUnbounded<int>();
        var connId = Context.ConnectionId;
        var user = Context.UserIdentifier;
        _ = Task.Run(async () =>
        {
            try
            {
                while (await source.WaitToReadAsync())
                {
                    while (source.TryRead(out var item))
                    {
                        await output.Writer.WriteAsync(item);
                    }
                }
                output.Writer.TryComplete();
                _state.RecordEvent("stream_complete", "/default", connId, user, "StreamEchoInt");
            }
            catch (Exception ex)
            {
                output.Writer.TryComplete(ex);
                _state.RecordEvent("stream_error", "/default", connId, user, $"StreamEchoInt:{ex.GetType().Name}");
            }
        });
        return output.Reader;
    }

    public async IAsyncEnumerable<int> StreamIAsyncConsumer(
        IAsyncEnumerable<int> source,
        [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        _state.RecordEvent("stream_start", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamIAsyncConsumer");
        await foreach (var item in source.WithCancellation(cancellationToken))
        {
            yield return item;
        }
        _state.RecordEvent("stream_complete", "/default", Context.ConnectionId, Context.UserIdentifier, "StreamIAsyncConsumer");
    }

    public string GetActiveTransportName() =>
        Context.Features.Get<IHttpTransportFeature>()?.TransportType.ToString() ?? "Unknown";
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class DefaultNoWebSocketsHub : Hub
{
    private readonly LabState _state;

    public DefaultNoWebSocketsHub(LabState state) => _state = state;

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/default-nowebsockets", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/default-nowebsockets", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/default-nowebsockets", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    public string GetCallerConnectionId() => Context.ConnectionId;

    public string GetActiveTransportName() =>
        Context.Features.Get<IHttpTransportFeature>()?.TransportType.ToString() ?? "Unknown";
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class AuthRefreshHub : Hub
{
    private readonly LabState _state;

    public AuthRefreshHub(LabState state) => _state = state;

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/authRefreshHub", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/authRefreshHub", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/authRefreshHub", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    [Authorize(Policy = "ProtectedScope")]
    public string ScopeProtected()
    {
        _state.RecordEvent("hub_call", "/authRefreshHub", Context.ConnectionId, Context.UserIdentifier, "ScopeProtected");
        return "ok";
    }

    public Task SendToUser(string userId, string message)
    {
        if (!LabTokenService.IsSubject(userId)) throw new HubException("test-denied");

        _state.RecordEvent("hub_call", "/authRefreshHub", Context.ConnectionId, Context.UserIdentifier, $"SendToUser:{userId}");
        return Clients.User(Context.TenantKey(userId)).SendAsync("Receive", message);
    }
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class TsTestHub : Hub
{
    private readonly IHubContext<TsTestHub> _hubContext;
    private readonly LabState _state;

    public TsTestHub(IHubContext<TsTestHub> hubContext, LabState state)
    {
        _hubContext = hubContext;
        _state = state;
    }

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/testhub", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/testhub", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/testhub", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    public string GetCallerConnectionId() => Context.ConnectionId;

    public Task InvokeWithString(string message)
    {
        _state.RecordEvent("hub_call", "/testhub", Context.ConnectionId, Context.UserIdentifier, "InvokeWithString");
        return Clients.Client(Context.ConnectionId).SendAsync("Message", message);
    }

    public Task SendCustomObject(TsCustomObject customObject)
    {
        _state.RecordEvent("hub_call", "/testhub", Context.ConnectionId, Context.UserIdentifier, "SendCustomObject");
        return Clients.Client(Context.ConnectionId).SendAsync("CustomObject", customObject);
    }

    public void ThrowException(string message)
    {
        _state.RecordEvent("hub_call", "/testhub", Context.ConnectionId, Context.UserIdentifier, "ThrowException");
        throw new InvalidOperationException(message);
    }

    public ChannelReader<string> StreamThrowException(string message)
    {
        _state.RecordEvent("stream_start", "/testhub", Context.ConnectionId, Context.UserIdentifier, "StreamThrowException");
        throw new InvalidOperationException(message);
    }

    public ChannelReader<string> Stream()
    {
        _state.RecordEvent("stream_start", "/testhub", Context.ConnectionId, Context.UserIdentifier, "Stream");
        var ch = Channel.CreateUnbounded<string>();
        ch.Writer.TryWrite("a");
        ch.Writer.TryWrite("b");
        ch.Writer.TryWrite("c");
        ch.Writer.TryComplete();
        return ch.Reader;
    }

    public ChannelReader<int> EmptyStream()
    {
        _state.RecordEvent("stream_start", "/testhub", Context.ConnectionId, Context.UserIdentifier, "EmptyStream");
        var ch = Channel.CreateUnbounded<int>();
        ch.Writer.TryComplete();
        return ch.Reader;
    }

    public ChannelReader<string> InfiniteStream(CancellationToken cancellationToken)
    {
        _state.RecordEvent("stream_start", "/testhub", Context.ConnectionId, Context.UserIdentifier, "InfiniteStream");
        var ch = Channel.CreateUnbounded<string>();
        var connId = Context.ConnectionId;
        var user = Context.UserIdentifier;
        cancellationToken.Register(() =>
        {
            _state.RecordEvent("stream_canceled", "/testhub", connId, user, "InfiniteStream");
            _ = _hubContext.Clients.Client(connId).SendAsync("StreamCanceled");
            ch.Writer.TryComplete();
        });
        return ch.Reader;
    }

    public async Task<string> StreamingConcat(IAsyncEnumerable<string> stream, CancellationToken cancellationToken)
    {
        _state.RecordEvent("stream_start", "/testhub", Context.ConnectionId, Context.UserIdentifier, "StreamingConcat");
        var sb = new StringBuilder();
        await foreach (var item in stream.WithCancellation(cancellationToken))
        {
            sb.Append(item);
        }
        _state.RecordEvent("stream_complete", "/testhub", Context.ConnectionId, Context.UserIdentifier, "StreamingConcat");
        return sb.ToString();
    }

    public string GetActiveTransportName() =>
        Context.Features.Get<IHttpTransportFeature>()?.TransportType.ToString() ?? "Unknown";
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class LabHub : Hub
{
    private readonly LabState _state;

    public LabHub(LabState state) => _state = state;

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/lab", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/lab", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/lab", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    public string GetCallerConnectionId() => Context.ConnectionId;

    public void Abort()
    {
        _state.RecordEvent("hub_call", "/lab", Context.ConnectionId, Context.UserIdentifier, "Abort");
        Context.Abort();
    }

    public async Task<int> Counted(string key)
    {
        var count = _state.IncrementCounted(key);
        _state.RecordEvent("counted_entry", "/lab", Context.ConnectionId, Context.UserIdentifier, $"{key}={count}");
        await _state.WaitIfArmedAsync($"counted:{key}", Context.ConnectionAborted);
        return count;
    }

    public async IAsyncEnumerable<int> Gate(int count, [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        _state.RecordEvent("gate_start", "/lab", Context.ConnectionId, Context.UserIdentifier, $"Gate:{count}");
        try
        {
            for (var i = 0; i < count; i++)
            {
                cancellationToken.ThrowIfCancellationRequested();
                await _state.WaitIfArmedAsync($"gate:{i}", cancellationToken);
                await _state.WaitIfArmedAsync("gate:all", cancellationToken);
                _state.RecordEvent("gate_item", "/lab", Context.ConnectionId, Context.UserIdentifier, $"{i}");
                yield return i;
            }
            _state.RecordEvent("gate_complete", "/lab", Context.ConnectionId, Context.UserIdentifier, $"Gate:{count}");
        }
        finally
        {
            if (cancellationToken.IsCancellationRequested)
            {
                _state.RecordEvent("gate_canceled", "/lab", Context.ConnectionId, Context.UserIdentifier, $"Gate:{count}");
            }
            _state.RecordEvent("gate_disposed", "/lab", Context.ConnectionId, Context.UserIdentifier, $"Gate:{count}");
        }
    }

    public async Task<int> AskClient(int n)
    {
        _state.RecordEvent("ask_client_start", "/lab", Context.ConnectionId, Context.UserIdentifier, $"AskClient:{n}");
        using var timeoutCts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(timeoutCts.Token, Context.ConnectionAborted);
        var result = await Clients.Caller.InvokeAsync<int>("Calculate", n, linked.Token);
        _state.RecordEvent("ask_client_complete", "/lab", Context.ConnectionId, Context.UserIdentifier, $"AskClient:{n}->{result}");
        return result;
    }

    public async Task Join(string group)
    {
        await Groups.AddToGroupAsync(Context.ConnectionId, Context.TenantKey(group));
        _state.RecordEvent("group_join", "/lab", Context.ConnectionId, Context.UserIdentifier, group);
    }

    public async Task Leave(string group)
    {
        await Groups.RemoveFromGroupAsync(Context.ConnectionId, Context.TenantKey(group));
        _state.RecordEvent("group_leave", "/lab", Context.ConnectionId, Context.UserIdentifier, group);
    }

    public async Task Publish(string group, string value)
    {
        _state.RecordEvent("group_publish", "/lab", Context.ConnectionId, Context.UserIdentifier, $"{group}:{value}");
        await Clients.Group(Context.TenantKey(group)).SendAsync("GroupValue", value);
    }
}

[Authorize(AuthenticationSchemes = LabTokenService.SchemeName)]
public sealed class Lab2Hub : Hub
{
    private readonly LabState _state;

    public Lab2Hub(LabState state) => _state = state;

    public override Task OnConnectedAsync()
    {
        _state.RecordConnectionOpened("/lab2", Context.ConnectionId, Context.UserIdentifier);
        return base.OnConnectedAsync();
    }

    public override Task OnDisconnectedAsync(Exception? exception)
    {
        _state.RecordConnectionClosed("/lab2", Context.ConnectionId, Context.UserIdentifier, exception?.GetType().Name);
        return base.OnDisconnectedAsync(exception);
    }

    public string? Echo(string? message)
    {
        _state.RecordEvent("hub_call", "/lab2", Context.ConnectionId, Context.UserIdentifier, "Echo");
        return message;
    }

    public async Task Join(string group)
    {
        await Groups.AddToGroupAsync(Context.ConnectionId, Context.TenantKey(group));
        _state.RecordEvent("group_join", "/lab2", Context.ConnectionId, Context.UserIdentifier, group);
    }

    public async Task Leave(string group)
    {
        await Groups.RemoveFromGroupAsync(Context.ConnectionId, Context.TenantKey(group));
        _state.RecordEvent("group_leave", "/lab2", Context.ConnectionId, Context.UserIdentifier, group);
    }

    public async Task Publish(string group, string value)
    {
        _state.RecordEvent("group_publish", "/lab2", Context.ConnectionId, Context.UserIdentifier, $"{group}:{value}");
        await Clients.Group(Context.TenantKey(group)).SendAsync("GroupValue", value);
    }
}

internal static class FixtureRouting
{
    // Hub lifetime managers partition groups by Hub type. A group still needs the
    // same tenant boundary as a user within that Hub.
    internal static string TenantKey(this HubCallerContext context, string destination)
    {
        var tenant = context.User?.FindFirst("tenant")?.Value ?? throw new HubException("test-denied");
        return LabTokenService.OwnerKey(tenant, destination);
    }
}
