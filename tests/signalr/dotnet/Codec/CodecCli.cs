using System.Buffers;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Protocol;

namespace Korda.SignalR.Codec;

/// <summary>
/// Public reusable Codec CLI implementation shared with the Driver project.
/// Exposes verify, metadata, encode, decode, and handshake subcommands.
/// </summary>
public static class CodecCli
{
    public const string ExpectedUpstreamCommit = "eaa350d1b3433cb72cdc1c80529274914e73374e";
    public const string ExpectedSignalRVersion = "11.0.1";

    public static async Task<int> RunAsync(string[] args, TextWriter stdout, TextWriter stderr)
    {
        if (args.Length == 0)
        {
            await stderr.WriteLineAsync("Usage: Codec <verify|metadata|encode|decode|handshake> [options]");
            return 2;
        }

        try
        {
            return args[0] switch
            {
                "verify" => await RunVerifyAsync(args[1..], stdout, stderr),
                "metadata" => await RunMetadataAsync(stdout),
                "encode" => await RunEncodeAsync(args[1..], stdout, stderr),
                "decode" => await RunDecodeAsync(args[1..], stdout, stderr),
                "handshake" => await RunHandshakeAsync(args[1..], stdout, stderr),
                _ => await FailAsync(stderr, $"Unknown Codec subcommand '{args[0]}'")
            };
        }
        catch (Exception ex)
        {
            await stderr.WriteLineAsync($"ERROR: {ex.GetType().Name}: {ex.Message}");
            return 1;
        }
    }

    private static async Task<int> FailAsync(TextWriter stderr, string message)
    {
        await stderr.WriteLineAsync($"ERROR: {message}");
        return 2;
    }

    private static Dictionary<string, string> ParseOptions(string[] args)
    {
        var map = new Dictionary<string, string>(StringComparer.Ordinal);
        for (var i = 0; i < args.Length; i++)
        {
            if (args[i].StartsWith("--", StringComparison.Ordinal))
            {
                var key = args[i][2..];
                if (i + 1 < args.Length && !args[i + 1].StartsWith("--", StringComparison.Ordinal))
                {
                    map[key] = args[++i];
                }
                else
                {
                    map[key] = "true";
                }
            }
        }
        return map;
    }

    private static async Task<int> RunVerifyAsync(string[] args, TextWriter stdout, TextWriter stderr)
    {
        var opts = ParseOptions(args);
        if (!opts.TryGetValue("source", out var sourceDir) || string.IsNullOrWhiteSpace(sourceDir))
        {
            return await FailAsync(stderr, "Missing required --source <UPSTREAM> option");
        }
        if (!opts.TryGetValue("inventory", out var inventoryDir) || string.IsNullOrWhiteSpace(inventoryDir))
        {
            return await FailAsync(stderr, "Missing required --inventory <vectorsDir> option");
        }
        var verifier = new VectorVerifier(Path.GetFullPath(sourceDir), Path.GetFullPath(inventoryDir));
        return await verifier.VerifyAsync(stdout, stderr);
    }

    public static JsonObject CollectMetadata()
    {
        var assemblies = new[]
        {
            typeof(HubMessage).Assembly,
            typeof(JsonHubProtocol).Assembly,
            typeof(MessagePackHubProtocol).Assembly,
        };

        var asmObj = new JsonObject();
        var hashObj = new JsonObject();
        foreach (var asm in assemblies)
        {
            var name = asm.GetName().Name ?? "unknown";
            var infoVer = asm.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "";
            var origCommit = asm.GetCustomAttributes<AssemblyMetadataAttribute>()
                .FirstOrDefault(a => string.Equals(a.Key, "OriginalRepoCommitHash", StringComparison.Ordinal))?.Value ?? "";
            var asmFile = asm.Location;
            var fileSha = !string.IsNullOrEmpty(asmFile) && File.Exists(asmFile)
                ? Convert.ToHexStringLower(SHA256.HashData(File.ReadAllBytes(asmFile)))
                : "";
            asmObj[name] = new JsonObject
            {
                ["version"] = asm.GetName().Version?.ToString() ?? "",
                ["informationalVersion"] = infoVer,
                ["originalRepoCommitHash"] = origCommit,
                ["assemblySha256"] = fileSha,
            };
            hashObj[name] = fileSha;
        }

        // Also locate pinned .nupkg archives in NUGET_PACKAGES if available
        var nugetRoot = Environment.GetEnvironmentVariable("NUGET_PACKAGES");
        if (string.IsNullOrWhiteSpace(nugetRoot))
        {
            var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            if (!string.IsNullOrWhiteSpace(home))
            {
                nugetRoot = Path.Combine(home, ".nuget", "packages");
            }
        }
        var nupkgObj = new JsonObject();
        if (!string.IsNullOrWhiteSpace(nugetRoot) && Directory.Exists(nugetRoot))
        {
            foreach (var pkg in new[]
            {
                "Microsoft.AspNetCore.SignalR.Common",
                "Microsoft.AspNetCore.SignalR.Protocols.Json",
                "Microsoft.AspNetCore.SignalR.Protocols.MessagePack"
            })
            {
                var lower = pkg.ToLowerInvariant();
                var nupkgPath = Path.Combine(nugetRoot, lower, ExpectedSignalRVersion, $"{lower}.{ExpectedSignalRVersion}.nupkg");
                if (File.Exists(nupkgPath))
                {
                    nupkgObj[pkg] = Convert.ToHexStringLower(SHA256.HashData(File.ReadAllBytes(nupkgPath)));
                }
            }
        }

        return new JsonObject
        {
            ["runtimeVersion"] = Environment.Version.ToString(),
            ["frameworkDescription"] = RuntimeInformation.FrameworkDescription,
            ["assemblies"] = asmObj,
            ["assemblyHashes"] = hashObj,
            ["nupkgSha256"] = nupkgObj,
        };
    }

    private static async Task<int> RunMetadataAsync(TextWriter stdout)
    {
        var meta = CollectMetadata();
        await stdout.WriteLineAsync(meta.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
        return 0;
    }

    private static IHubProtocol CreateProtocol(string protocolName) =>
        protocolName.ToLowerInvariant() switch
        {
            "json" => new JsonHubProtocol(),
            "messagepack" => new MessagePackHubProtocol(),
            _ => throw new ArgumentException($"Unsupported protocol '{protocolName}'. Expected 'json' or 'messagepack'.")
        };

    private static async Task<int> RunEncodeAsync(string[] args, TextWriter stdout, TextWriter stderr)
    {
        var opts = ParseOptions(args);
        if (!opts.TryGetValue("protocol", out var protoName))
            return await FailAsync(stderr, "Missing --protocol <json|messagepack>");
        if (!opts.TryGetValue("message-json", out var msgArg))
            return await FailAsync(stderr, "Missing --message-json <json-or-@file>");

        var rawJson = msgArg.StartsWith('@')
            ? await File.ReadAllTextAsync(msgArg[1..], Encoding.UTF8)
            : msgArg;
        var doc = JsonNode.Parse(rawJson)?.AsObject()
            ?? throw new InvalidDataException("Message descriptor must be a JSON object");

        var message = BuildHubMessageFromDescriptor(doc);
        var protocol = CreateProtocol(protoName);
        var framed = protocol.GetMessageBytes(message).ToArray();
        var unframed = UnframeBytes(protoName, framed);

        var result = new JsonObject
        {
            ["protocol"] = protoName.ToLowerInvariant(),
            ["framedHex"] = Convert.ToHexStringLower(framed),
            ["framedBase64"] = Convert.ToBase64String(framed),
            ["framedLength"] = framed.Length,
            ["framedSha256"] = Convert.ToHexStringLower(SHA256.HashData(framed)),
            ["unframedHex"] = Convert.ToHexStringLower(unframed),
            ["unframedBase64"] = Convert.ToBase64String(unframed),
            ["unframedLength"] = unframed.Length,
            ["unframedSha256"] = Convert.ToHexStringLower(SHA256.HashData(unframed)),
        };
        await stdout.WriteLineAsync(result.ToJsonString());
        return 0;
    }

    private static async Task<int> RunDecodeAsync(string[] args, TextWriter stdout, TextWriter stderr)
    {
        var opts = ParseOptions(args);
        if (!opts.TryGetValue("protocol", out var protoName))
            return await FailAsync(stderr, "Missing --protocol <json|messagepack>");

        byte[] bytes;
        if (opts.TryGetValue("input-hex", out var hex))
        {
            bytes = Convert.FromHexString(hex.Replace(" ", ""));
        }
        else if (opts.TryGetValue("input-base64", out var b64))
        {
            bytes = Convert.FromBase64String(b64);
        }
        else
        {
            return await FailAsync(stderr, "Missing --input-hex or --input-base64");
        }

        if (opts.TryGetValue("framed", out var framedFlag) && framedFlag.Equals("false", StringComparison.OrdinalIgnoreCase))
        {
            bytes = FrameBytes(protoName, bytes);
        }

        var binderMode = opts.GetValueOrDefault("binder", "default");
        IInvocationBinder binder = binderMode.ToLowerInvariant() switch
        {
            "string" => new SimpleInvocationBinder([typeof(string)], typeof(string), typeof(string)),
            "object" or "default" => new SimpleInvocationBinder([typeof(object)], typeof(object), typeof(object)),
            "custom" => new SimpleInvocationBinder([typeof(WireCustomObject)], typeof(WireCustomObject), typeof(WireCustomObject)),
            "empty" => new SimpleInvocationBinder([], typeof(object), typeof(object)),
            _ => throw new ArgumentException($"Unknown binder '{binderMode}'")
        };

        var protocol = CreateProtocol(protoName);
        var seq = new ReadOnlySequence<byte>(bytes);
        var initialLen = seq.Length;
        try
        {
            var parsed = protocol.TryParseMessage(ref seq, binder, out var msg);
            var outObj = new JsonObject
            {
                ["parsed"] = parsed,
                ["consumedBytes"] = initialLen - seq.Length,
                ["remainingBytes"] = seq.Length,
                ["messageType"] = msg?.GetType().Name,
                ["message"] = msg is null ? null : DescribeHubMessage(msg),
                ["error"] = null,
            };
            await stdout.WriteLineAsync(outObj.ToJsonString());
            return 0;
        }
        catch (Exception ex)
        {
            var outObj = new JsonObject
            {
                ["parsed"] = false,
                ["consumedBytes"] = initialLen - seq.Length,
                ["remainingBytes"] = seq.Length,
                ["messageType"] = null,
                ["message"] = null,
                ["error"] = $"{ex.GetType().Name}: {ex.Message}",
            };
            await stdout.WriteLineAsync(outObj.ToJsonString());
            return 0;
        }
    }

    private static async Task<int> RunHandshakeAsync(string[] args, TextWriter stdout, TextWriter stderr)
    {
        var opts = ParseOptions(args);
        if (!opts.TryGetValue("mode", out var mode))
            return await FailAsync(stderr, "Missing --mode <encode-request|decode-request|encode-response|decode-response>");

        switch (mode)
        {
            case "encode-request":
            {
                var proto = opts.GetValueOrDefault("protocol", "json");
                var ver = int.Parse(opts.GetValueOrDefault("version", "1"));
                var bw = new ArrayBufferWriter<byte>();
                HandshakeProtocol.WriteRequestMessage(new HandshakeRequestMessage(proto, ver), bw);
                var framed = bw.WrittenMemory.ToArray();
                await stdout.WriteLineAsync(new JsonObject
                {
                    ["framedHex"] = Convert.ToHexStringLower(framed),
                    ["framedBase64"] = Convert.ToBase64String(framed),
                    ["framedLength"] = framed.Length,
                }.ToJsonString());
                return 0;
            }
            case "encode-response":
            {
                opts.TryGetValue("error", out var err);
                var bw = new ArrayBufferWriter<byte>();
                HandshakeProtocol.WriteResponseMessage(err is null ? HandshakeResponseMessage.Empty : new HandshakeResponseMessage(err), bw);
                var framed = bw.WrittenMemory.ToArray();
                await stdout.WriteLineAsync(new JsonObject
                {
                    ["framedHex"] = Convert.ToHexStringLower(framed),
                    ["framedBase64"] = Convert.ToBase64String(framed),
                    ["framedLength"] = framed.Length,
                }.ToJsonString());
                return 0;
            }
            case "decode-request":
            {
                var bytes = Convert.FromHexString(opts["input-hex"].Replace(" ", ""));
                var seq = new ReadOnlySequence<byte>(bytes);
                var initial = seq.Length;
                var ok = HandshakeProtocol.TryParseRequestMessage(ref seq, out var req);
                await stdout.WriteLineAsync(new JsonObject
                {
                    ["parsed"] = ok,
                    ["consumedBytes"] = initial - seq.Length,
                    ["remainingBytes"] = seq.Length,
                    ["protocol"] = req?.Protocol,
                    ["version"] = req?.Version,
                }.ToJsonString());
                return 0;
            }
            case "decode-response":
            {
                var bytes = Convert.FromHexString(opts["input-hex"].Replace(" ", ""));
                var seq = new ReadOnlySequence<byte>(bytes);
                var initial = seq.Length;
                var ok = HandshakeProtocol.TryParseResponseMessage(ref seq, out var resp);
                await stdout.WriteLineAsync(new JsonObject
                {
                    ["parsed"] = ok,
                    ["consumedBytes"] = initial - seq.Length,
                    ["remainingBytes"] = seq.Length,
                    ["error"] = resp?.Error,
                }.ToJsonString());
                return 0;
            }
            default:
                return await FailAsync(stderr, $"Unknown handshake mode '{mode}'");
        }
    }

    public static byte[] FrameBytes(string protocolName, byte[] unframed)
    {
        if (protocolName.Equals("json", StringComparison.OrdinalIgnoreCase))
        {
            var framed = new byte[unframed.Length + 1];
            Buffer.BlockCopy(unframed, 0, framed, 0, unframed.Length);
            framed[^1] = 0x1E;
            return framed;
        }
        var prefix = EncodeVarint(unframed.Length);
        var result = new byte[prefix.Length + unframed.Length];
        Buffer.BlockCopy(prefix, 0, result, 0, prefix.Length);
        Buffer.BlockCopy(unframed, 0, result, prefix.Length, unframed.Length);
        return result;
    }

    public static byte[] UnframeBytes(string protocolName, byte[] framed)
    {
        if (protocolName.Equals("json", StringComparison.OrdinalIgnoreCase))
        {
            if (framed.Length == 0 || framed[^1] != 0x1E)
                throw new InvalidDataException("JSON frame missing 0x1E record separator");
            return framed[..^1];
        }
        var offset = 0;
        var length = 0;
        var shift = 0;
        while (offset < framed.Length && offset < 5)
        {
            var b = framed[offset++];
            length |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        if (framed.Length - offset != length)
            throw new InvalidDataException($"Binary length prefix {length} does not match body {framed.Length - offset}");
        return framed[offset..];
    }

    public static byte[] EncodeVarint(int length)
    {
        var list = new List<byte>(5);
        var n = (uint)length;
        do
        {
            var b = (byte)(n & 0x7F);
            n >>= 7;
            if (n != 0) b |= 0x80;
            list.Add(b);
        } while (n != 0);
        return list.ToArray();
    }

    private static HubMessage BuildHubMessageFromDescriptor(JsonObject doc)
    {
        var type = doc["type"]?.GetValue<int>() ?? throw new InvalidDataException("Missing 'type'");
        HubMessage msg = type switch
        {
            1 => new InvocationMessage(
                doc["invocationId"]?.GetValue<string>(),
                doc["target"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'target'"),
                ReadArgs(doc["arguments"]?.AsArray()),
                ReadStreamIds(doc["streamIds"]?.AsArray())),
            2 => new StreamItemMessage(
                doc["invocationId"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'invocationId'"),
                ConvertJsonNodeValue(doc["item"])),
            3 => BuildCompletion(doc),
            4 => new StreamInvocationMessage(
                doc["invocationId"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'invocationId'"),
                doc["target"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'target'"),
                ReadArgs(doc["arguments"]?.AsArray()),
                ReadStreamIds(doc["streamIds"]?.AsArray())),
            5 => new CancelInvocationMessage(
                doc["invocationId"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'invocationId'")),
            6 => PingMessage.Instance,
            7 => new CloseMessage(
                doc["error"]?.GetValue<string>(),
                doc["allowReconnect"]?.GetValue<bool>() ?? false),
            8 => new AckMessage(doc["sequenceId"]?.GetValue<long>() ?? throw new InvalidDataException("Missing 'sequenceId'")),
            9 => new SequenceMessage(doc["sequenceId"]?.GetValue<long>() ?? throw new InvalidDataException("Missing 'sequenceId'")),
            _ => throw new InvalidDataException($"Unsupported message type {type}")
        };

        if (doc["headers"] is JsonObject hdrs && msg is HubInvocationMessage invMsg)
        {
            invMsg.Headers = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var kv in hdrs)
            {
                invMsg.Headers[kv.Key] = kv.Value?.GetValue<string>() ?? "";
            }
        }
        return msg;
    }

    private static CompletionMessage BuildCompletion(JsonObject doc)
    {
        var id = doc["invocationId"]?.GetValue<string>() ?? throw new InvalidDataException("Missing 'invocationId'");
        if (doc.ContainsKey("error") && doc["error"] is not null)
        {
            return CompletionMessage.WithError(id, doc["error"]!.GetValue<string>());
        }
        if (doc.ContainsKey("result"))
        {
            return CompletionMessage.WithResult(id, ConvertJsonNodeValue(doc["result"]));
        }
        return CompletionMessage.Empty(id);
    }

    private static object?[] ReadArgs(JsonArray? arr)
    {
        if (arr is null) return [];
        var list = new object?[arr.Count];
        for (var i = 0; i < arr.Count; i++) list[i] = ConvertJsonNodeValue(arr[i]);
        return list;
    }

    private static string[]? ReadStreamIds(JsonArray? arr)
    {
        if (arr is null) return null;
        return arr.Select(n => n!.GetValue<string>()).ToArray();
    }

    private static object? ConvertJsonNodeValue(JsonNode? node)
    {
        if (node is null) return null;
        if (node is JsonValue v)
        {
            if (v.TryGetValue<bool>(out var b)) return b;
            if (v.TryGetValue<int>(out var i)) return i;
            if (v.TryGetValue<long>(out var l)) return l;
            if (v.TryGetValue<double>(out var d)) return d;
            if (v.TryGetValue<string>(out var s)) return s;
        }
        return node.ToJsonString();
    }

    private static JsonObject DescribeHubMessage(HubMessage msg)
    {
        var obj = new JsonObject { ["class"] = msg.GetType().Name };
        switch (msg)
        {
            case InvocationMessage m:
                obj["type"] = 1;
                obj["invocationId"] = m.InvocationId;
                obj["target"] = m.Target;
                obj["argumentCount"] = m.Arguments?.Length ?? 0;
                obj["streamIdCount"] = m.StreamIds?.Length ?? 0;
                break;
            case StreamItemMessage m:
                obj["type"] = 2;
                obj["invocationId"] = m.InvocationId;
                obj["item"] = m.Item?.ToString();
                break;
            case CompletionMessage m:
                obj["type"] = 3;
                obj["invocationId"] = m.InvocationId;
                obj["hasResult"] = m.HasResult;
                obj["result"] = m.Result?.ToString();
                obj["error"] = m.Error;
                break;
            case StreamInvocationMessage m:
                obj["type"] = 4;
                obj["invocationId"] = m.InvocationId;
                obj["target"] = m.Target;
                obj["argumentCount"] = m.Arguments?.Length ?? 0;
                obj["streamIdCount"] = m.StreamIds?.Length ?? 0;
                break;
            case CancelInvocationMessage m:
                obj["type"] = 5;
                obj["invocationId"] = m.InvocationId;
                break;
            case PingMessage:
                obj["type"] = 6;
                break;
            case CloseMessage m:
                obj["type"] = 7;
                obj["error"] = m.Error;
                obj["allowReconnect"] = m.AllowReconnect;
                break;
            case AckMessage m:
                obj["type"] = 8;
                obj["sequenceId"] = m.SequenceId;
                break;
            case SequenceMessage m:
                obj["type"] = 9;
                obj["sequenceId"] = m.SequenceId;
                break;
            case InvocationBindingFailureMessage m:
                obj["invocationId"] = m.InvocationId;
                obj["target"] = m.Target;
                obj["bindingError"] = m.BindingFailure.SourceException.Message;
                break;
        }
        return obj;
    }
}
