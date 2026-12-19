using System.Buffers;
using System.IO.Pipelines;
using System.Net;
using Microsoft.AspNetCore.Connections;
using Microsoft.AspNetCore.Http.Features;

namespace Korda.SignalR.Driver;

/// <summary>
/// Observe the bytes written by the official HubConnection to the HTTP transport.
/// A new connection gets one initial handshake. Stateful socket replacement retains
/// the same connection and its replay writer, so Sequence is never parsed as a handshake.
/// </summary>
internal sealed class HandshakeConnectionFactory(IConnectionFactory inner, ConnectionProbe probe) : IConnectionFactory
{
    /// <summary>Wrap each successful connection while preserving the transport's feature collection and lifetime.</summary>
    public async ValueTask<ConnectionContext> ConnectAsync(EndPoint endPoint, CancellationToken cancellationToken = default)
    {
        var connection = await inner.ConnectAsync(endPoint, cancellationToken);
        return new ObservedConnection(connection, probe);
    }

    private sealed class ObservedConnection(ConnectionContext inner, ConnectionProbe probe) : ConnectionContext, IDuplexPipe
    {
        public override IFeatureCollection Features => inner.Features;
        public override string ConnectionId { get => inner.ConnectionId; set => inner.ConnectionId = value; }
        public override IDictionary<object, object?> Items { get => inner.Items; set => inner.Items = value; }
        public override CancellationToken ConnectionClosed { get => inner.ConnectionClosed; set => inner.ConnectionClosed = value; }
        public override EndPoint? LocalEndPoint { get => inner.LocalEndPoint; set => inner.LocalEndPoint = value; }
        public override EndPoint? RemoteEndPoint { get => inner.RemoteEndPoint; set => inner.RemoteEndPoint = value; }
        public override IDuplexPipe Transport { get => this; set => throw new NotSupportedException(); }
        public PipeReader Input => inner.Transport.Input;
        public PipeWriter Output { get; } = new HandshakeWriter(inner.Transport.Output, probe);

        public override void Abort(ConnectionAbortedException abortReason) => inner.Abort(abortReason);
        public override ValueTask DisposeAsync() => inner.DisposeAsync();
    }

    /// <summary>Copy only the first flush across any number of writer segments, leaving ownership with the transport.</summary>
    private sealed class HandshakeWriter(PipeWriter inner, ConnectionProbe probe) : PipeWriter
    {
        private ArrayBufferWriter<byte>? _initial = new();
        private Memory<byte> _pending;

        public override bool CanGetUnflushedBytes => inner.CanGetUnflushedBytes;
        public override long UnflushedBytes => inner.UnflushedBytes;
        public override void CancelPendingFlush() => inner.CancelPendingFlush();
        public override void Complete(Exception? exception = null) => inner.Complete(exception);
        public override ValueTask CompleteAsync(Exception? exception = null) => inner.CompleteAsync(exception);

        /// <summary>Borrow the same memory as the underlying pipe until its matching Advance.</summary>
        public override Memory<byte> GetMemory(int sizeHint = 0)
        {
            var memory = inner.GetMemory(sizeHint);
            if (_initial is not null) _pending = memory;
            return memory;
        }

        public override Span<byte> GetSpan(int sizeHint = 0) => GetMemory(sizeHint).Span;

        /// <summary>Capture the committed prefix while the transport's memory is still valid.</summary>
        public override void Advance(int bytes)
        {
            if (_initial is not null)
            {
                _initial.Write(_pending.Span[..bytes]);
                _pending = default;
            }
            inner.Advance(bytes);
        }

        /// <summary>Read the request at its flush boundary and forward the original flush and cancellation.</summary>
        public override ValueTask<FlushResult> FlushAsync(CancellationToken cancellationToken = default)
        {
            if (_initial is not null)
            {
                probe.RecordHandshake(_initial.WrittenMemory);
                _initial = null;
            }
            return inner.FlushAsync(cancellationToken);
        }
    }
}
