using System.Collections.Concurrent;
using System.Text.Json.Nodes;

namespace Korda.SignalR.ReferenceHost;

public sealed class LabPolicy
{
    private volatile bool _vetoRefresh;
    private volatile bool _allowScopeChange = true;
    private volatile string _vetoReason = "permission_change_rejected";
    private volatile int _refreshBarrierDelayMs;

    public bool VetoRefresh { get => _vetoRefresh; set => _vetoRefresh = value; }
    public bool AllowScopeChange { get => _allowScopeChange; set => _allowScopeChange = value; }
    public string VetoReason { get => _vetoReason; set => _vetoReason = value; }
    public int RefreshBarrierDelayMs { get => _refreshBarrierDelayMs; set => _refreshBarrierDelayMs = value; }
}

public sealed class LabBarrier
{
    private readonly SemaphoreSlim _arrived = new(0, int.MaxValue);
    private readonly SemaphoreSlim _release = new(0, int.MaxValue);
    private readonly CancellationTokenSource _retired = new();
    private int _hitCount;

    public int HitCount => Volatile.Read(ref _hitCount);

    public async Task HitAndWaitAsync(CancellationToken cancellationToken)
    {
        Interlocked.Increment(ref _hitCount);
        _arrived.Release();
        await WaitAsync(_release, Timeout.Infinite, cancellationToken);
    }

    public Task<bool> WaitForArrivalAsync(int timeoutMs, CancellationToken cancellationToken) =>
        WaitAsync(_arrived, timeoutMs, cancellationToken);

    // Reset unblocks every held handler, but must never count as an arrival.
    private async Task<bool> WaitAsync(SemaphoreSlim signal, int timeoutMs, CancellationToken cancellationToken)
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _retired.Token);
        try
        {
            return await signal.WaitAsync(timeoutMs, linked.Token);
        }
        catch (OperationCanceledException) when (_retired.IsCancellationRequested)
        {
            cancellationToken.ThrowIfCancellationRequested();
            return false;
        }
    }

    public void Release(int count) => _release.Release(count);

    public void Retire() => _retired.Cancel();
}

public sealed class LabState
{
    private const int MaxEvents = 4096;

    private readonly ConcurrentDictionary<string, int> _counted = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, LabBarrier> _barriers = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, string> _activeConnections = new(StringComparer.Ordinal);
    private readonly ConcurrentQueue<JsonObject> _events = new();
    private int _authRefreshCount;

    public LabPolicy Policy { get; } = new();

    public int IncrementCounted(string key) =>
        _counted.AddOrUpdate(key, 1, (_, current) => current + 1);

    public void RecordConnectionOpened(string route, string connectionId, string? user)
    {
        _activeConnections[connectionId] = $"{route}:{user ?? "anonymous"}";
        RecordEvent("connection_opened", route, connectionId, user, null);
    }

    public void RecordConnectionClosed(string route, string connectionId, string? user, string? error)
    {
        _activeConnections.TryRemove(connectionId, out _);
        RecordEvent("connection_closed", route, connectionId, user, error);
    }

    public void RecordAuthRefresh(string connectionId, string? oldUser, string? newUser, bool accepted)
    {
        Interlocked.Increment(ref _authRefreshCount);
        RecordEvent("auth_refresh", "/authRefreshHub", connectionId, newUser ?? oldUser, accepted ? "accepted" : "rejected");
    }

    public void RecordEvent(string kind, string route, string? connectionId, string? user, string? detail)
    {
        var ev = new JsonObject
        {
            ["timestampUtc"] = DateTimeOffset.UtcNow.ToString("O"),
            ["kind"] = kind,
            ["route"] = route,
            ["connectionId"] = connectionId,
            ["user"] = user,
            ["detail"] = detail,
        };
        _events.Enqueue(ev);
        while (_events.Count > MaxEvents)
        {
            _events.TryDequeue(out _);
        }
    }

    public LabBarrier ArmBarrier(string name) =>
        _barriers.GetOrAdd(name, _ => new LabBarrier());

    public bool TryGetBarrier(string name, out LabBarrier? barrier) =>
        _barriers.TryGetValue(name, out barrier);

    public async Task WaitIfArmedAsync(string name, CancellationToken cancellationToken)
    {
        if (_barriers.TryGetValue(name, out var barrier))
        {
            RecordEvent("barrier_hit", "/lab", null, null, name);
            await barrier.HitAndWaitAsync(cancellationToken);
            RecordEvent("barrier_released", "/lab", null, null, name);
        }
    }

    public async Task<bool> WaitForBarrierHitAsync(string name, int timeoutMs, CancellationToken cancellationToken)
    {
        return _barriers.TryGetValue(name, out var barrier)
            && await barrier.WaitForArrivalAsync(timeoutMs, cancellationToken);
    }

    public bool ReleaseBarrier(string name, int count, bool disarm = false)
    {
        if (count <= 0 || !_barriers.TryGetValue(name, out var barrier))
            return false;
        if (disarm)
        {
            if (!_barriers.TryRemove(new(name, barrier))) return false;
            barrier.Retire();
        }
        else
        {
            barrier.Release(count);
        }
        return true;
    }

    public void ResetBarriers()
    {
        foreach (var kv in _barriers)
        {
            if (_barriers.TryRemove(kv)) kv.Value.Retire();
        }
    }

    public void ResetObservations()
    {
        _counted.Clear();
        while (_events.TryDequeue(out _)) { }
        Interlocked.Exchange(ref _authRefreshCount, 0);
    }

    public JsonObject Snapshot()
    {
        var countedObj = new JsonObject();
        foreach (var kv in _counted.ToArray().OrderBy(k => k.Key, StringComparer.Ordinal))
        {
            countedObj[kv.Key] = kv.Value;
        }
        var activeObj = new JsonObject();
        foreach (var kv in _activeConnections.ToArray().OrderBy(k => k.Key, StringComparer.Ordinal))
        {
            activeObj[kv.Key] = kv.Value;
        }
        var barriersObj = new JsonObject();
        foreach (var kv in _barriers.ToArray().OrderBy(k => k.Key, StringComparer.Ordinal))
        {
            barriersObj[kv.Key] = kv.Value.HitCount;
        }
        var eventsArr = new JsonArray();
        foreach (var ev in _events.ToArray())
        {
            eventsArr.Add(ev.DeepClone());
        }
        return new JsonObject
        {
            ["counted"] = countedObj,
            ["activeConnections"] = activeObj,
            ["barriers"] = barriersObj,
            ["authRefreshes"] = Volatile.Read(ref _authRefreshCount),
            ["events"] = eventsArr,
        };
    }
}
