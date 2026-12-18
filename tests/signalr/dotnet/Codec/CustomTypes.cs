using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Protocol;

namespace Korda.SignalR.Codec;

/// <summary>
/// Mirror of the pinned upstream test DTO used solely for verifying wire-visible
/// serialization shapes (string, double, int, UTC DateTime, null, byte[]) against
/// Microsoft SignalR JsonHubProtocol and MessagePackHubProtocol.
/// </summary>
public sealed class WireCustomObject : IEquatable<WireCustomObject>
{
    public string StringProp { get; set; } = "SignalR!";
    public double DoubleProp { get; set; } = 6.2831853071;
    public int IntProp { get; set; } = 42;
    public DateTime DateTimeProp { get; set; } = new DateTime(2017, 4, 11, 0, 0, 0, DateTimeKind.Utc);
    public object? NullProp { get; set; } = null;
    public byte[] ByteArrProp { get; set; } = [1, 2, 3];

    public bool Equals(WireCustomObject? other)
    {
        if (other is null) return false;
        return string.Equals(StringProp, other.StringProp, StringComparison.Ordinal)
            && DoubleProp == other.DoubleProp
            && IntProp == other.IntProp
            && DateTime.Equals(DateTimeProp, other.DateTimeProp)
            && Equals(NullProp, other.NullProp)
            && ByteArrProp.SequenceEqual(other.ByteArrProp);
    }

    public override bool Equals(object? obj) => obj is WireCustomObject other && Equals(other);
    public override int GetHashCode() => HashCode.Combine(StringProp, DoubleProp, IntProp, DateTimeProp);
}

public enum WireTestEnum
{
    Zero = 0,
    One = 1
}

/// <summary>
/// Configurable IInvocationBinder used by Codec verify/decode commands.
/// </summary>
public sealed class SimpleInvocationBinder : IInvocationBinder
{
    private readonly Type[]? _paramTypes;
    private readonly Type? _returnType;
    private readonly Type? _streamItemType;

    public SimpleInvocationBinder(Type[]? paramTypes = null, Type? returnType = null, Type? streamItemType = null)
    {
        _paramTypes = paramTypes;
        _returnType = returnType;
        _streamItemType = streamItemType ?? returnType;
    }

    public IReadOnlyList<Type> GetParameterTypes(string methodName) =>
        _paramTypes ?? throw new InvalidOperationException("Unexpected GetParameterTypes call");

    public Type GetReturnType(string invocationId) =>
        _returnType ?? throw new InvalidOperationException("Unexpected GetReturnType call");

    public Type GetStreamItemType(string streamId) =>
        _streamItemType ?? throw new InvalidOperationException("Unexpected GetStreamItemType call");
}
