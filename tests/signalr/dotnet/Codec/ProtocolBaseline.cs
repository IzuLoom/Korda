using System.Buffers;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Protocol;
using Microsoft.Extensions.Options;

namespace Korda.SignalR.Codec;

/// <summary>Calibrates the upstream protocol providers against their reviewed CLR bindings.</summary>
internal static class ProtocolBaseline
{
    /// <summary>Reads one complete baseline and returns its verified outcome, failing on any binding or wire drift.</summary>
    internal static string Verify(JsonObject row, string key, string provider, byte[] framed, byte[] unframed,
        JsonHubProtocol jsonDefault, MessagePackHubProtocol mpDefault)
    {
        var name = row["rowName"]!.GetValue<string>();
        var protocol = row["protocol"]!.GetValue<string>();
        if (!CodecCli.FrameBytes(protocol, unframed).AsSpan().SequenceEqual(framed))
            throw new InvalidDataException($"Framing mismatch for {key}");

        if (provider == "ClientResultData")
        {
            VerifyClientResult(protocol == "json" ? jsonDefault : mpDefault, name, framed, key);
            return "raw-result-roundtrip-ok";
        }

        IHubProtocol codec = protocol == "json" ? CreateJsonProtocol(row["options"]!.AsObject()) : mpDefault;
        var message = ReadOne(codec, framed, BinderFor(name), key);
        var written = codec.GetMessageBytes(message);
        if (provider == "OutOfOrderJsonTestData")
        {
            // These inputs deliberately move properties and add whitespace. Preserve values and presence.
            if (!JsonNode.DeepEquals(JsonNode.Parse(unframed), JsonNode.Parse(CodecCli.UnframeBytes("json", written.ToArray()))))
                throw new InvalidOperationException($"Out-of-order JSON changed meaning for {key}");
            return "parse-exact";
        }

        if (!written.Span.SequenceEqual(framed))
            throw new InvalidOperationException($"Re-encoded frame mismatch for {key}");
        return "roundtrip-exact";
    }

    /// <summary>Applies the selected upstream naming, default-value and escaping settings for a JSON row.</summary>
    private static JsonHubProtocol CreateJsonProtocol(JsonObject options) => new(Options.Create(new JsonHubProtocolOptions
    {
        PayloadSerializerOptions = new JsonSerializerOptions
        {
            DefaultIgnoreCondition = options["ignoreNullValues"]!.GetValue<bool>()
                ? JsonIgnoreCondition.WhenWritingDefault : JsonIgnoreCondition.Never,
            PropertyNamingPolicy = options["useCamelCase"]!.GetValue<bool>() ? JsonNamingPolicy.CamelCase : null,
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        }
    }));

    /// <summary>Uses the types of the pinned providers' expected messages, independently of the input bytes.</summary>
    private static SimpleInvocationBinder BinderFor(string name) => name switch
    {
        "InvocationMessage_HasInvocationId" or "StreamInvocationMessage_HasInvocationId"
            or "InvocationWithNoHeadersNoIdIntAndStringArgs" or "StreamInvocationWithNoHeadersAndIntAndStringArgs"
            => new([typeof(int), typeof(string)]),
        "InvocationMessage_HasHeaders" or "InvocationMessage_HasFloatArgument" or "StreamInvocationMessage_HasFloatArgument"
            => new([typeof(int), typeof(string), typeof(float)]),
        "InvocationMessage_IntegerArrayArgumentFirst" or "StreamInvocationMessage_IntegerArrayArgumentFirst"
            => new([typeof(int), typeof(int)]),
        "InvocationMessage_StringIsoDateArgument" or "InvocationMessage_StringIsoDateArgumentFirst"
            or "InvocationMessage_HasNonAsciiArgument" => new([typeof(string)]),
        "InvocationMessage_DateTimeOffsetArgument" or "InvocationMessage_DateTimeOffsetArgumentFirst"
            => new([typeof(DateTimeOffset)]),
        "InvocationMessage_HasBoolArgument" or "StreamInvocationMessage_HasBoolArgument" => new([typeof(bool)]),
        "InvocationMessage_HasNullArgument" or "StreamInvocationMessage_HasNullArgument"
            or "InvocationWithNoHeadersNoIdAndSingleNullArg" or "StreamInvocationWithNoHeadersAndNullArg"
            => new([typeof(object)]),
        "InvocationMessage_HasStreamAndNormalArgument" or "InvocationWithStreamAndNormalArgument"
            or "StreamInvocationWithStreamAndNormalArgument" or "InvocationWithNoHeadersNoIdAndSingleIntArg"
            or "StreamInvocationWithNoHeadersAndIntArg" => new([typeof(int)]),
        "InvocationWithNoHeadersNoIdIntAndEnumArgs" => new([typeof(int), typeof(WireTestEnum)]),
        "StreamInvocationWithNoHeadersAndEnumArg" => new([typeof(WireTestEnum)]),
        "InvocationWithNoHeadersNoIdAndCustomObjectArg" or "StreamInvocationWithNoHeadersAndIntStringAndCustomObjectArgs"
            => new([typeof(int), typeof(string), typeof(WireCustomObject)]),
        // These four providers supply two separate DTO arguments, even when the name says "ArrayArg".
        "InvocationWithNoHeadersNoIdAndArrayOfCustomObjectArgs" or "InvocationWithHeadersNoIdAndArrayOfCustomObjectArgs"
            or "StreamInvocationWithNoHeadersAndCustomObjectArrayArg" or "StreamInvocationWithHeadersAndCustomObjectArrayArg"
            => new([typeof(WireCustomObject), typeof(WireCustomObject)]),
        "StreamInvocationMessage_HasHeaders" or "InvocationMessage_HasCustomArgumentWithNoCamelCase"
            or "InvocationMessage_HasCustomArgumentWithNullValueIgnore" or "InvocationMessage_HasCustomArgumentWithNullValueInclude"
            or "InvocationMessage_HasCustomArgumentWithNullValueIgnoreAndNoCamelCase"
            or "StreamInvocationMessage_HasCustomArgumentWithNoCamelCase" or "StreamInvocationMessage_HasCustomArgumentWithNullValueIgnore"
            or "StreamInvocationMessage_HasCustomArgumentWithNullValueInclude" or "StreamInvocationMessage_HasCustomArgumentWithNullValueIgnoreAndNoCamelCase"
            => new([typeof(WireCustomObject)]),
        "StreamItemMessage_HasIntegerItem" or "CompletionMessage_HasIntegerResult" or "CompletionMessage_ResultFirst"
            or "StreamItemWithNoHeadersAndIntItem" or "CompletionWithNoHeadersAndIntResult" => new(returnType: typeof(int)),
        "StreamItemMessage_HasFloatItem" or "CompletionMessage_HasFloatResult"
            or "StreamItemWithNoHeadersAndFloatItem" or "CompletionWithNoHeadersAndFloatResult" => new(returnType: typeof(float)),
        "StreamItemMessage_HasStringItem" or "CompletionMessage_HasStringResult" or "StreamItemMessage_ItemFirst"
            or "StreamItemWithNoHeadersAndStringItem" or "CompletionWithNoHeadersAndStringResult" => new(returnType: typeof(string)),
        "StreamItemMessage_HasBoolItem" or "CompletionMessage_HasBoolResult"
            or "StreamItemWithNoHeadersAndBoolItem" or "CompletionWithNoHeadersAndBooleanResult" => new(returnType: typeof(bool)),
        "StreamItemWithNoHeadersAndEnumItem" or "CompletionWithNoHeadersAndEnumResult" => new(returnType: typeof(WireTestEnum)),
        "StreamItemWithNoHeadersAndCustomObjectArrayItem" or "StreamItemWithHeadersAndCustomObjectArrayItem"
            or "CompletionWithNoHeadersAndCustomObjectArrayResult" or "CompletionWithHeadersAndCustomObjectArrayResult"
            => new(returnType: typeof(WireCustomObject[])),
        "StreamItemMessage_HasHeaders" or "CompletionMessage_HasTestHeadersAndCustomItemResult"
            or "StreamItemWithNoHeadersAndCustomObjectItem" or "CompletionWithNoHeadersAndCustomObjectResult"
            or "StreamItemMessage_HasCustomItemWithNoCamelCase" or "StreamItemMessage_HasCustomItemWithNullValueIgnore"
            or "StreamItemMessage_HasCustomItemWithNullValueInclude" or "StreamItemMessage_HasCustomItemWithNullValueIgnoreAndNoCamelCase"
            or "CompletionMessage_HasCustomResultWithNoCamelCase" or "CompletionMessage_HasCustomResultWithNullValueIgnore"
            or "CompletionMessage_HasCustomResultWithNullValueInclude" or "CompletionMessage_HasCustomResultWithNullValueIncludeAndNoCamelCase"
            => new(returnType: typeof(WireCustomObject)),
        "StreamItemMessage_HasNullItem" or "CompletionMessage_HasNullResult"
            or "StreamItemWithNoHeadersAndNullItem" or "CompletionWithNoHeadersAndNullResult" => new(returnType: typeof(object)),
        // Remaining baselines have zero ordinary arguments and no typed payload.
        _ => new([]),
    };

    /// <summary>Requires one successful, fully consumed message, including successful application binding.</summary>
    private static HubMessage ReadOne(IHubProtocol codec, ReadOnlyMemory<byte> framed, IInvocationBinder binder, string key)
    {
        var input = new ReadOnlySequence<byte>(framed);
        if (!codec.TryParseMessage(ref input, binder, out var message) || !input.IsEmpty
            || message is null or InvocationBindingFailureMessage or StreamBindingFailureMessage)
            throw new InvalidOperationException($"Failed to bind {key}: {message?.GetType().Name}, remainder={input.Length}");
        return message;
    }

    /// <summary>Rewrites a RawResult through the official writer, then checks the typed completion and result presence.</summary>
    private static void VerifyClientResult(IHubProtocol codec, string name, byte[] framed, string key)
    {
        var json = codec is JsonHubProtocol;
        var id = json ? "1" : "xyz";
        var hasResult = name != "MissingResult";
        object? expected = name switch
        {
            "SimpleResult" or "SimpleResult_InvocationIdLast" => json ? 45 : 42,
            "MissingResult" or "NullResult" => null,
            "ComplexResult" or "ComplexResult_InvocationIdLast" => json
                ? new WireCustomObject { StringProp = "test", DoubleProp = 1.1, IntProp = 0, DateTimeProp = default, ByteArrProp = [2, 4, 6] }
                : new WireCustomObject(),
            _ => throw new InvalidDataException($"Unknown client result row {key}"),
        };
        var resultType = expected?.GetType() ?? (hasResult ? typeof(WireCustomObject) : typeof(int));
        var rawBinder = new SimpleInvocationBinder(returnType: typeof(RawResult));
        if (ReadOne(codec, framed, rawBinder, key) is not CompletionMessage raw || raw.Error is not null
            || raw.InvocationId != id || raw.HasResult != hasResult || (hasResult && raw.Result is not RawResult))
            throw new InvalidOperationException($"Raw result mismatch for {key}");

        var typedBinder = new SimpleInvocationBinder(returnType: resultType);
        if (ReadOne(codec, codec.GetMessageBytes(raw), typedBinder, key) is not CompletionMessage typed
            || typed.InvocationId != id || typed.HasResult != hasResult || typed.Error is not null || !Equals(typed.Result, expected))
            throw new InvalidOperationException($"Typed result mismatch for {key}");
    }
}
