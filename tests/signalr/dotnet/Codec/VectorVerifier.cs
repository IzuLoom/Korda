using System.Buffers;
using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.SignalR.Protocol;

namespace Korda.SignalR.Codec;

/// <summary>
/// Executes the SR-P01 source-stage verification audit against the pinned ASP.NET Core v11.0.1
/// Git checkout and tests/signalr/vectors/** inventory.
/// </summary>
public sealed class VectorVerifier
{
    // Pin the reviewed inventory separately from its own self-reported digest.
    private const string FrozenManifestSha256 = "84fc01e440387f0811302b2cda1d071f6d63c2660b9c35d317e83525eafbf82b";

    private static readonly HashSet<string> ValidDispositions = new(StringComparer.Ordinal)
    {
        "execute", "negative", "local-policy", "upstream-internal"
    };

    private static readonly Dictionary<string, string> ExpectedNupkgHashes = new(StringComparer.Ordinal)
    {
        ["Microsoft.AspNetCore.SignalR.Common"] = "305ef52d01badda66d8a9e53ef86e55d4b78cb431b84e5a0f37f892fe7da1f6f",
        ["Microsoft.AspNetCore.SignalR.Protocols.Json"] = "63d2f72122d4c069367ca7031dc4de0b1bafdf5a9f8212e316e6628367c2c66b",
        ["Microsoft.AspNetCore.SignalR.Protocols.MessagePack"] = "80d4e928ca080f4556496b3f72ef84e940829635c0aeae6ed2bf1d2e360cf7bd",
    };

    private readonly string _sourceDir;
    private readonly string _inventoryDir;

    public VectorVerifier(string sourceDir, string inventoryDir)
    {
        _sourceDir = sourceDir;
        _inventoryDir = inventoryDir;
    }

    public async Task<int> VerifyAsync(TextWriter stdout, TextWriter stderr)
    {
        VerifyRuntimeAndPackages();
        VerifyUpstreamGitTree();

        var manifestPath = Path.Combine(_inventoryDir, "manifest.json");
        if (!File.Exists(manifestPath))
            throw new InvalidOperationException($"Missing inventory manifest: {manifestPath}");

        var manifestBytes = await File.ReadAllBytesAsync(manifestPath);
        var manifest = JsonNode.Parse(manifestBytes)?.AsObject()
            ?? throw new InvalidDataException("manifest.json must be a JSON object");

        var manifestUpstream = manifest["upstreamCommit"]?.GetValue<string>();
        if (!string.Equals(manifestUpstream, CodecCli.ExpectedUpstreamCommit, StringComparison.Ordinal))
            throw new InvalidOperationException($"manifest.json upstreamCommit mismatch: {manifestUpstream}");

        // 1. Verify pinned source blobs against immutable Git tree
        var sourceBlobs = VerifySourceBlobs(manifest);

        // 2. Verify inventory files, SHA-256 hashes, and inventoryDigest
        VerifyInventoryFilesAndDigest(manifest);

        // 3. Verify wire-f-cases.json (32 exact encodings, 666+141 prefixes, F_i+F12, type99, handshake, edge probes)
        var wireCounts = VerifyWireFCases();

        // 4. Verify sr-wire-gates.json (W01..W12)
        var gateCount = VerifySrWireGates(sourceBlobs);

        // 5. Verify fixture-deviations.json (SR-I01 route/fixture deviation roster)
        var devCount = VerifyFixtureDeviations(sourceBlobs);

        // 6. Verify upstream-roster.jsonl (source keys, blobs, hashes, dispositions, provider counts, live codec checks)
        var codecCounts = new Dictionary<string, int>(StringComparer.Ordinal);
        var rosterCounts = VerifyUpstreamRoster(sourceBlobs, codecCounts);

        // 7. Cross-check all familyCounts in manifest.json
        var expectedCounts = manifest["familyCounts"]?.AsObject()
            ?? throw new InvalidDataException("manifest.json missing familyCounts");

        var observedCounts = new Dictionary<string, int>(StringComparer.Ordinal)
        {
            ["wire_f_vectors"] = wireCounts.TotalEncodings,
            ["wire_f_json_proper_prefixes"] = wireCounts.JsonPrefixes,
            ["wire_f_binary_proper_prefixes"] = wireCounts.BinaryPrefixes,
            ["wire_type99_probes"] = wireCounts.Type99Probes,
            ["wire_handshake_probes"] = wireCounts.HandshakeProbes,
            ["wire_edge_probes"] = wireCounts.EdgeProbes,
            ["sr_wire_gates"] = gateCount,
            ["fixture_deviations"] = devCount,
        };
        foreach (var kv in rosterCounts)
        {
            observedCounts[kv.Key] = kv.Value;
        }

        if (expectedCounts.Count != observedCounts.Count)
        {
            throw new InvalidOperationException(
                $"familyCounts key count mismatch: manifest has {expectedCounts.Count}, observed {observedCounts.Count}");
        }
        foreach (var kv in expectedCounts)
        {
            var exp = kv.Value?.GetValue<int>() ?? -1;
            if (!observedCounts.TryGetValue(kv.Key, out var act) || act != exp)
            {
                throw new InvalidOperationException(
                    $"familyCounts mismatch for '{kv.Key}': manifest={exp}, observed={act}");
            }
        }

        // Report any more specific row-level errors before checking the final manifest pin.
        if (Convert.ToHexStringLower(SHA256.HashData(manifestBytes)) != FrozenManifestSha256)
            throw new InvalidOperationException("Inventory differs from the frozen manifest for SR-P01");

        // Print summary by family
        await stdout.WriteLineAsync($"SR-P01 Codec Verification PASS");
        await stdout.WriteLineAsync($"upstreamCommit={CodecCli.ExpectedUpstreamCommit}");
        await stdout.WriteLineAsync($"runtime={Environment.Version} signalrVersion={CodecCli.ExpectedSignalRVersion}");
        await stdout.WriteLineAsync($"inventoryDigest={manifest["inventoryDigest"]?.GetValue<string>()}");
        await stdout.WriteLineAsync($"verifiedSourceBlobs={sourceBlobs.Count}");
        foreach (var kv in codecCounts.OrderBy(k => k.Key, StringComparer.Ordinal))
        {
            await stdout.WriteLineAsync($"codec.{kv.Key}={kv.Value}");
        }
        foreach (var kv in observedCounts.OrderBy(k => k.Key, StringComparer.Ordinal))
        {
            await stdout.WriteLineAsync($"family.{kv.Key}={kv.Value}");
        }
        return 0;
    }

    private void VerifyRuntimeAndPackages()
    {
        if (Environment.Version.ToString() != CodecCli.ExpectedSignalRVersion)
            throw new InvalidOperationException($"Expected .NET {CodecCli.ExpectedSignalRVersion} runtime, got {Environment.Version}");

        var meta = CodecCli.CollectMetadata();
        var assemblies = meta["assemblies"]!.AsObject();
        foreach (var pkg in ExpectedNupkgHashes.Keys)
        {
            if (assemblies[pkg] is not JsonObject info)
                throw new InvalidOperationException($"Missing loaded SignalR assembly: {pkg}");

            var infoVer = info["informationalVersion"]?.GetValue<string>() ?? "";
            if (infoVer.Split('+')[0] != CodecCli.ExpectedSignalRVersion)
                throw new InvalidOperationException($"Assembly {pkg} version mismatch: expected {CodecCli.ExpectedSignalRVersion}, got {infoVer}");

            var origCommit = info["originalRepoCommitHash"]?.GetValue<string>() ?? "";
            if (!string.Equals(origCommit, CodecCli.ExpectedUpstreamCommit, StringComparison.Ordinal))
                throw new InvalidOperationException($"Assembly {pkg} OriginalRepoCommitHash mismatch: {origCommit}");
        }

        var nupkgs = meta["nupkgSha256"]!.AsObject();
        foreach (var kv in ExpectedNupkgHashes)
        {
            if (nupkgs[kv.Key] is JsonNode node)
            {
                var actual = node.GetValue<string>();
                if (!string.Equals(actual, kv.Value, StringComparison.Ordinal))
                    throw new InvalidOperationException($"NuGet package SHA-256 mismatch for {kv.Key}: expected {kv.Value}, got {actual}");
            }
        }
    }

    private void VerifyUpstreamGitTree()
    {
        if (!Directory.Exists(Path.Combine(_sourceDir, "src", "SignalR")))
            throw new InvalidOperationException($"Missing src/SignalR under source directory: {_sourceDir}");

        var head = RunGit(_sourceDir, "rev-parse", "HEAD").Trim();
        if (!string.Equals(head, CodecCli.ExpectedUpstreamCommit, StringComparison.Ordinal))
            throw new InvalidOperationException($"UPSTREAM HEAD mismatch: expected {CodecCli.ExpectedUpstreamCommit}, got {head}");

        var dirty = RunGit(_sourceDir, "status", "--porcelain", "--untracked-files=all", "--", "src/SignalR").Trim();
        if (!string.IsNullOrEmpty(dirty))
            throw new InvalidOperationException($"UPSTREAM src/SignalR is dirty:\n{dirty}");
    }

    private Dictionary<string, string> VerifySourceBlobs(JsonObject manifest)
    {
        var blobsNode = manifest["sourceBlobs"]?.AsObject()
            ?? throw new InvalidDataException("manifest.json missing sourceBlobs");
        if (blobsNode.Count < 28)
            throw new InvalidDataException($"Expected at least 28 pinned sourceBlobs, got {blobsNode.Count}");

        var result = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var kv in blobsNode)
        {
            var rel = kv.Key;
            var expectedBlob = kv.Value?.GetValue<string>() ?? "";
            var lsOut = RunGit(_sourceDir, "--no-replace-objects", "ls-tree", CodecCli.ExpectedUpstreamCommit, "--", $"src/SignalR/{rel}").Trim();
            var parts = lsOut.Split([' ', '\t'], StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 3 || parts[1] != "blob")
                throw new InvalidOperationException($"Missing upstream Git blob for src/SignalR/{rel}");
            if (!string.Equals(parts[2], expectedBlob, StringComparison.Ordinal))
                throw new InvalidOperationException($"Git blob OID mismatch for src/SignalR/{rel}: manifest={expectedBlob}, git={parts[2]}");
            result[rel] = expectedBlob;
        }
        return result;
    }

    private void VerifyInventoryFilesAndDigest(JsonObject manifest)
    {
        var invFiles = manifest["inventoryFiles"]?.AsArray()
            ?? throw new InvalidDataException("manifest.json missing inventoryFiles");
        var expectedDigest = manifest["inventoryDigest"]?.GetValue<string>()
            ?? throw new InvalidDataException("manifest.json missing inventoryDigest");

        var expectedNames = new HashSet<string>(StringComparer.Ordinal) { "manifest.json" };
        var entries = new List<(string File, long Bytes, string Sha)>();
        foreach (var item in invFiles)
        {
            var obj = item!.AsObject();
            var file = obj["file"]!.GetValue<string>();
            var bytes = obj["bytes"]!.GetValue<long>();
            var sha = obj["sha256"]!.GetValue<string>();
            if (!expectedNames.Add(file))
                throw new InvalidDataException($"Duplicate inventoryFile entry: {file}");
            entries.Add((file, bytes, sha));
        }

        // Reject any extra uninventoried files in vectors/
        foreach (var path in Directory.EnumerateFiles(_inventoryDir, "*", SearchOption.AllDirectories))
        {
            var rel = Path.GetRelativePath(_inventoryDir, path).Replace('\\', '/');
            if (!expectedNames.Contains(rel))
                throw new InvalidOperationException($"Unexpected extra file in inventory directory: {rel}");
        }

        entries.Sort((a, b) => StringComparer.Ordinal.Compare(a.File, b.File));
        var sb = new StringBuilder();
        foreach (var (file, bytes, sha) in entries)
        {
            var full = Path.Combine(_inventoryDir, file);
            if (!File.Exists(full))
                throw new InvalidOperationException($"Missing inventory file: {file}");
            var raw = File.ReadAllBytes(full);
            if (raw.Length != bytes)
                throw new InvalidOperationException($"Byte length mismatch for {file}: manifest={bytes}, actual={raw.Length}");
            var actualSha = Convert.ToHexStringLower(SHA256.HashData(raw));
            if (!string.Equals(actualSha, sha, StringComparison.Ordinal))
                throw new InvalidOperationException($"SHA-256 mismatch for {file}: manifest={sha}, actual={actualSha}");
            sb.Append(actualSha).Append(' ').Append(file).Append('\n');
        }

        var computedDigest = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(sb.ToString())));
        if (!string.Equals(computedDigest, expectedDigest, StringComparison.Ordinal))
            throw new InvalidOperationException($"inventoryDigest mismatch: manifest={expectedDigest}, computed={computedDigest}");
    }

    private (int TotalEncodings, int JsonPrefixes, int BinaryPrefixes, int Type99Probes, int HandshakeProbes, int EdgeProbes) VerifyWireFCases()
    {
        var path = Path.Combine(_inventoryDir, "wire-f-cases.json");
        var root = JsonNode.Parse(File.ReadAllText(path, Encoding.UTF8))!.AsObject();
        var cases = root["cases"]!.AsArray();
        if (cases.Count != 32)
            throw new InvalidOperationException($"Expected 32 wire F01-F16 encodings, got {cases.Count}");

        var jsonProto = new JsonHubProtocol();
        var mpProto = new MessagePackHubProtocol();
        var binder = new SimpleInvocationBinder([typeof(string)], typeof(string), typeof(string));

        var fMessages = BuildF01ToF16Messages();
        var seenCaseVariant = new HashSet<string>(StringComparer.Ordinal);
        int jsonPrefixCount = 0;
        int binPrefixCount = 0;

        foreach (var item in cases)
        {
            var obj = item!.AsObject();
            var cid = obj["caseId"]!.GetValue<string>();
            var variant = obj["variant"]!.GetValue<string>();
            var disp = obj["disposition"]!.GetValue<string>();
            RequireDisposition(disp, $"{cid}:{variant}");
            if (!seenCaseVariant.Add($"{cid}:{variant}"))
                throw new InvalidOperationException($"Duplicate F-case {cid}:{variant}");

            var framedHex = obj["framedHex"]!.GetValue<string>();
            var unframedHex = obj["unframedHex"]!.GetValue<string>();
            var framedBytes = Convert.FromHexString(framedHex);
            var unframedBytes = Convert.FromHexString(unframedHex);

            VerifyByteFields(obj, unframedBytes, framedBytes, $"{cid}:{variant}");

            var msg = fMessages[cid];
            IHubProtocol proto = variant == "json" ? jsonProto : mpProto;
            var actualFramed = proto.GetMessageBytes(msg).ToArray();
            if (!actualFramed.AsSpan().SequenceEqual(framedBytes))
            {
                throw new InvalidOperationException(
                    $"Exact byte mismatch for {cid} ({variant}): expected={framedHex}, actual={Convert.ToHexStringLower(actualFramed)}");
            }

            // Test every proper prefix including empty prefix
            for (var prefixLen = 0; prefixLen < framedBytes.Length; prefixLen++)
            {
                var prefixSeq = new ReadOnlySequence<byte>(framedBytes.AsMemory(0, prefixLen));
                if (proto.TryParseMessage(ref prefixSeq, binder, out var partialMsg) || partialMsg is not null)
                    throw new InvalidOperationException($"Proper prefix {prefixLen} of {cid} ({variant}) unexpectedly parsed");
                if (prefixSeq.Length != prefixLen)
                    throw new InvalidOperationException($"Proper prefix {prefixLen} of {cid} ({variant}) mutated sequence length");
            }
            if (variant == "json") jsonPrefixCount += framedBytes.Length;
            else binPrefixCount += framedBytes.Length;

            // Concatenate with F12 (Ping) and require two successive reads finishing on clean boundary
            var pingBytes = proto.GetMessageBytes(PingMessage.Instance).ToArray();
            var combined = new byte[framedBytes.Length + pingBytes.Length];
            Buffer.BlockCopy(framedBytes, 0, combined, 0, framedBytes.Length);
            Buffer.BlockCopy(pingBytes, 0, combined, framedBytes.Length, pingBytes.Length);
            var seq = new ReadOnlySequence<byte>(combined);
            if (!proto.TryParseMessage(ref seq, binder, out var parsedFirst) || parsedFirst is null)
                throw new InvalidOperationException($"Failed first read on {cid}+F12 ({variant})");
            if (parsedFirst.GetType() != msg.GetType())
                throw new InvalidOperationException($"Type mismatch on {cid} ({variant}): expected {msg.GetType().Name}, got {parsedFirst.GetType().Name}");
            var reencoded = proto.GetMessageBytes(parsedFirst).ToArray();
            if (!reencoded.AsSpan().SequenceEqual(framedBytes))
                throw new InvalidOperationException($"Round-trip bytes drifted for {cid} ({variant})");
            if (!proto.TryParseMessage(ref seq, binder, out var parsedSecond) || parsedSecond is not PingMessage)
                throw new InvalidOperationException($"Failed second Ping read on {cid}+F12 ({variant})");
            if (seq.Length != 0)
                throw new InvalidOperationException($"Expected clean 0 remainder after {cid}+F12 ({variant}), got {seq.Length}");
        }

        if (jsonPrefixCount != 666 || binPrefixCount != 141)
            throw new InvalidOperationException($"Prefix count mismatch: json={jsonPrefixCount} (exp 666), binary={binPrefixCount} (exp 141)");

        // Type 99 before F12 in both formats
        var type99 = root["type99Probes"]!.AsArray();
        if (type99.Count != 2) throw new InvalidOperationException($"Expected 2 type99Probes, got {type99.Count}");
        foreach (var node in type99)
        {
            var obj = node!.AsObject();
            var protoName = obj["protocol"]!.GetValue<string>();
            IHubProtocol proto = protoName == "json" ? jsonProto : mpProto;
            var combined = Convert.FromHexString(obj["combinedHex"]!.GetValue<string>());
            var seq = new ReadOnlySequence<byte>(combined);
            var before = seq.Length;
            var ok1 = proto.TryParseMessage(ref seq, binder, out var m1);
            if (ok1 || m1 is not null || seq.Length == before)
                throw new InvalidOperationException($"Type 99 probe ({protoName}) expected false while consuming unknown frame");
            var ok2 = proto.TryParseMessage(ref seq, binder, out var m2);
            if (!ok2 || m2 is not PingMessage || seq.Length != 0)
                throw new InvalidOperationException($"Type 99 probe ({protoName}) failed to parse trailing Ping cleanly");
        }

        // Handshake probes (7b7d1e, coalesced v1/v2 with F01, version checks -1/0/1/2/3, duplicate/trailing/string-version)
        var hsProbes = root["handshakeProbes"]!.AsArray();
        if (hsProbes.Count != 11) throw new InvalidOperationException($"Expected 11 handshakeProbes, got {hsProbes.Count}");
        var hsOk = HandshakeProtocol.GetSuccessfulHandshake(jsonProto);
        if (!hsOk.SequenceEqual(new byte[] { 0x7B, 0x7D, 0x1E }))
            throw new InvalidOperationException($"Expected GetSuccessfulHandshake == 7b7d1e");
        foreach (var v in new[] { -1, 0, 1, 2 })
        {
            if (!jsonProto.IsVersionSupported(v) || !mpProto.IsVersionSupported(v))
                throw new InvalidOperationException($"Expected IsVersionSupported({v}) == true on Microsoft 11.0.1 codecs");
        }
        if (jsonProto.IsVersionSupported(3) || mpProto.IsVersionSupported(3))
            throw new InvalidOperationException("Expected IsVersionSupported(3) == false");

        foreach (var node in hsProbes)
        {
            var obj = node!.AsObject();
            var pid = obj["probeId"]!.GetValue<string>();
            RequireDisposition(obj["disposition"]!.GetValue<string>(), pid);
            var frame = Convert.FromHexString(obj["framedHex"]!.GetValue<string>());
            var input = new ReadOnlySequence<byte>(frame);
            if (obj["coalescedWithF01Hex"] is JsonNode coalNode)
            {
                var protoName = obj["protocol"]!.GetValue<string>();
                var ver = obj["version"]!.GetValue<int>();
                var bw = new ArrayBufferWriter<byte>();
                HandshakeProtocol.WriteRequestMessage(new HandshakeRequestMessage(protoName, ver), bw);
                var f01Bytes = (protoName == "json" ? (IHubProtocol)jsonProto : mpProto).GetMessageBytes(fMessages["F01"]).ToArray();
                var expectedCoal = bw.WrittenMemory.ToArray().Concat(f01Bytes).ToArray();
                var recordedCoal = Convert.FromHexString(coalNode.GetValue<string>());
                if (!bw.WrittenSpan.SequenceEqual(frame) || !expectedCoal.AsSpan().SequenceEqual(recordedCoal))
                    throw new InvalidOperationException($"Coalesced handshake bytes mismatch for {pid}");
                var seq = new ReadOnlySequence<byte>(recordedCoal);
                if (!HandshakeProtocol.TryParseRequestMessage(ref seq, out var req) || req?.Protocol != protoName || req.Version != ver)
                    throw new InvalidOperationException($"Failed coalesced handshake parse for {pid}");
                var proto = protoName == "json" ? (IHubProtocol)jsonProto : mpProto;
                if (!proto.TryParseMessage(ref seq, binder, out var m)
                    || m is not InvocationMessage { InvocationId: "i", Target: "Echo", Arguments: ["a"] } || !seq.IsEmpty)
                    throw new InvalidOperationException($"Failed coalesced F01 parse after handshake for {pid}");
            }
            else if (pid == "HS_SUCCESS_RESPONSE")
            {
                if (!hsOk.SequenceEqual(frame) || !HandshakeProtocol.TryParseResponseMessage(ref input, out var response)
                    || response is not { Error: null } || !input.IsEmpty)
                    throw new InvalidOperationException($"Successful handshake reply mismatch for {pid}");
            }
            else if (pid == "HS_STRING_VERSION")
            {
                ExpectThrows<InvalidDataException>(() => HandshakeProtocol.TryParseRequestMessage(ref input, out _), pid);
            }
            else
            {
                var version = pid switch
                {
                    "HS_DUPLICATE_PROTOCOL" or "HS_TRAILING_SECOND_ROOT" => 1,
                    "HS_VERSION_ZERO" => 0,
                    "HS_VERSION_NEGATIVE_ONE" => -1,
                    "HS_VERSION_THREE" => 3,
                    _ => throw new InvalidDataException($"Unknown handshake probe {pid}"),
                };
                if (!HandshakeProtocol.TryParseRequestMessage(ref input, out var req) || !input.IsEmpty
                    || req?.Protocol != "json" || req.Version != version)
                    throw new InvalidOperationException($"Expected Microsoft handshake parser to select json v{version} for {pid}");
            }
        }

        // Edge probes from wire-cases.md
        var edgeProbes = root["edgeProbes"]!.AsArray();
        if (edgeProbes.Count != 14) throw new InvalidOperationException($"Expected 14 edgeProbes, got {edgeProbes.Count}");
        foreach (var node in edgeProbes)
        {
            var obj = node!.AsObject();
            var pid = obj["probeId"]!.GetValue<string>();
            RequireDisposition(obj["disposition"]!.GetValue<string>(), pid);
            var protoName = obj["protocol"]!.GetValue<string>();
            IHubProtocol proto = protoName == "json" ? jsonProto : mpProto;
            var framed = Convert.FromHexString(obj["framedHex"]!.GetValue<string>());
            var msExp = obj["microsoftExpectation"]!.GetValue<string>();
            var seq = new ReadOnlySequence<byte>(framed);
            if (msExp == "InvalidDataException")
            {
                ExpectThrows<InvalidDataException>(() => proto.TryParseMessage(ref seq, binder, out _), pid);
            }
            else if (msExp == "FormatException")
            {
                ExpectThrows<FormatException>(() => proto.TryParseMessage(ref seq, binder, out _), pid);
            }
            else
            {
                if (!proto.TryParseMessage(ref seq, binder, out var m) || !seq.IsEmpty)
                    throw new InvalidOperationException($"Edge probe {pid} expected Microsoft parse ({msExp})");
                var matches = msExp switch
                {
                    "PingMessage" => m is PingMessage,
                    "InvocationMessage(invocationId=\"\")" =>
                        m is InvocationMessage { InvocationId: "", Target: "Echo", Arguments: ["a"] },
                    "InvocationMessage(empty streamIds)" =>
                        m is InvocationMessage { InvocationId: null, Target: "Echo", Arguments: ["a"], StreamIds: null or [] },
                    "CompletionMessage(void)" => m is CompletionMessage { InvocationId: "i", Error: null, HasResult: false },
                    "CloseMessage(error=null, allowReconnect=false)" => m is CloseMessage { Error: null, AllowReconnect: false },
                    _ => throw new InvalidDataException($"Unknown edge expectation for {pid}: {msExp}"),
                };
                if (!matches)
                    throw new InvalidOperationException($"Edge probe {pid} did not yield {msExp}");
            }
        }

        return (cases.Count, jsonPrefixCount, binPrefixCount, type99.Count, hsProbes.Count, edgeProbes.Count);
    }

    private int VerifySrWireGates(Dictionary<string, string> sourceBlobs)
    {
        var path = Path.Combine(_inventoryDir, "sr-wire-gates.json");
        var root = JsonNode.Parse(File.ReadAllText(path, Encoding.UTF8))!.AsObject();
        var gates = root["gates"]!.AsArray();
        if (gates.Count != 12)
            throw new InvalidOperationException($"Expected 12 SR-WIRE gates (W01-W12), got {gates.Count}");
        for (var i = 1; i <= 12; i++)
        {
            var expectedId = $"W{i:D2}";
            var g = gates[i - 1]!.AsObject();
            if (g["gateId"]!.GetValue<string>() != expectedId)
                throw new InvalidOperationException($"Expected gate {expectedId} at index {i - 1}");
            RequireDisposition(g["disposition"]!.GetValue<string>(), expectedId);
            foreach (var r in g["sourceRefs"]!.AsArray())
            {
                var sp = r!.AsObject()["sourcePath"]!.GetValue<string>();
                var bid = r.AsObject()["blobId"]!.GetValue<string>();
                if (!sourceBlobs.TryGetValue(sp, out var expectedBid) || expectedBid != bid)
                    throw new InvalidOperationException($"Gate {expectedId} blobId mismatch for {sp}");
            }
        }
        return gates.Count;
    }

    private int VerifyFixtureDeviations(Dictionary<string, string> sourceBlobs)
    {
        var path = Path.Combine(_inventoryDir, "fixture-deviations.json");
        var root = JsonNode.Parse(File.ReadAllText(path, Encoding.UTF8))!.AsObject();
        var devs = root["deviations"]!.AsArray();
        if (devs.Count < 6)
            throw new InvalidOperationException($"Expected at least 6 SR-I01 fixture deviations, got {devs.Count}");
        bool foundTestHubStateful = false;
        foreach (var d in devs)
        {
            var obj = d!.AsObject();
            var id = obj["id"]!.GetValue<string>();
            RequireDisposition(obj["disposition"]!.GetValue<string>(), id);
            var sp = obj["upstreamSource"]!.GetValue<string>();
            var bid = obj["upstreamBlobId"]!.GetValue<string>();
            if (!sourceBlobs.TryGetValue(sp, out var expectedBid) || expectedBid != bid)
                throw new InvalidOperationException($"Deviation {id} blobId mismatch for {sp}");
            if (obj["route"]!.GetValue<string>() == "/testhub" && obj["labBehavior"]!.GetValue<string>().Contains("stateful reconnect", StringComparison.OrdinalIgnoreCase))
            {
                foundTestHubStateful = true;
            }
        }
        if (!foundTestHubStateful)
            throw new InvalidOperationException("Fixture deviation roster missing required /testhub stateful reconnect entry");
        return devs.Count;
    }

    private Dictionary<string, int> VerifyUpstreamRoster(Dictionary<string, string> sourceBlobs, Dictionary<string, int> codecCounts)
    {
        var path = Path.Combine(_inventoryDir, "upstream-roster.jsonl");
        var lines = File.ReadAllLines(path, Encoding.UTF8);
        var seenKeys = new HashSet<string>(StringComparer.Ordinal);
        var familyCounts = new Dictionary<string, int>(StringComparer.Ordinal);
        var providerCounts = new Dictionary<string, int>(StringComparer.Ordinal);

        var jsonDefault = new JsonHubProtocol();
        var mpDefault = new MessagePackHubProtocol();

        foreach (var line in lines)
        {
            if (string.IsNullOrWhiteSpace(line))
                throw new InvalidDataException("Blank line forbidden in upstream-roster.jsonl");
            var obj = JsonNode.Parse(line)!.AsObject();
            var key = obj["sourceKey"]!.GetValue<string>();
            if (!seenKeys.Add(key))
                throw new InvalidOperationException($"Duplicate sourceKey in upstream-roster.jsonl: {key}");

            var family = obj["family"]!.GetValue<string>();
            var commit = obj["sourceCommit"]!.GetValue<string>();
            var sp = obj["sourcePath"]!.GetValue<string>();
            var bid = obj["blobId"]!.GetValue<string>();
            var disp = obj["disposition"]!.GetValue<string>();
            RequireDisposition(disp, key);

            if (commit != CodecCli.ExpectedUpstreamCommit)
                throw new InvalidOperationException($"Row {key} has wrong sourceCommit: {commit}");
            if (!sourceBlobs.TryGetValue(sp, out var expectedBid) || expectedBid != bid)
                throw new InvalidOperationException($"Row {key} blobId mismatch for {sp}");

            familyCounts[family] = familyCounts.GetValueOrDefault(family) + 1;
            var providerKey = $"{obj["containingType"]!.GetValue<string>()}.{obj["dataProvider"]!.GetValue<string>()}";
            providerCounts[providerKey] = providerCounts.GetValueOrDefault(providerKey) + 1;

            // Verify byte length and SHA-256 consistency whenever hex/base64 fields exist
            byte[]? unframed = TryDecodeField(obj, "unframedHex", "unframedBase64");
            byte[]? framed = TryDecodeField(obj, "framedHex", "framedBase64");
            if (unframed is not null && framed is not null)
            {
                VerifyByteFields(obj, unframed, framed, key);
            }

            // Execute live Microsoft codec verification on handshake, JSON, and MessagePack rows
            var provider = obj["dataProvider"]!.GetValue<string>();
            if (provider is "ProtocolTestData" or "CustomProtocolTestData" or "OutOfOrderJsonTestData"
                or "BaseTestData" or "TestData" or "ClientResultData")
            {
                if (framed is null || unframed is null)
                    throw new InvalidDataException($"Missing protocol baseline bytes for {key}");
                var outcome = ProtocolBaseline.Verify(obj, key, provider, framed, unframed, jsonDefault, mpDefault);
                if (outcome != obj["microsoftExpectation"]!.GetValue<string>())
                    throw new InvalidDataException($"Incorrect Microsoft expectation for {key}: observed {outcome}");
                codecCounts[outcome] = codecCounts.GetValueOrDefault(outcome) + 1;
            }
            else
            {
                VerifyRosterRowWithMicrosoftCodec(obj, key, framed, jsonDefault, mpDefault);
            }
        }

        // Verify exact SR-P01 upstream provider row counts
        var requiredProviders = new Dictionary<string, int>(StringComparer.Ordinal)
        {
            ["JsonHubProtocolTestsBase.ProtocolTestData"] = 55,
            ["JsonHubProtocolTestsBase.OutOfOrderJsonTestData"] = 6,
            ["JsonHubProtocolTests.CustomProtocolTestData"] = 5,
            ["JsonHubProtocolTestsBase.MessageSizeData"] = 14,
            ["JsonHubProtocolTestsBase.ClientResultData"] = 5,
            ["MessagePackHubProtocolTestBase.BaseTestData"] = 33,
            ["MessagePackHubProtocolTests.TestData"] = 20,
            ["MessagePackHubProtocolTestBase.BaseInvalidPayloads"] = 36,
            ["MessagePackHubProtocolTestBase.ArgumentBindingErrors"] = 10,
            ["MessagePackHubProtocolTestBase.MessageSizeData"] = 14,
            ["MessagePackHubProtocolTests.ClientResultData"] = 3,
        };
        foreach (var kv in requiredProviders)
        {
            var actual = providerCounts.GetValueOrDefault(kv.Key);
            if (actual != kv.Value)
                throw new InvalidOperationException($"Upstream provider count mismatch for {kv.Key}: expected {kv.Value}, observed {actual}");
        }

        // Verify exact MessageSizeData lengths directly via Microsoft codecs (14 JSON + 14 MessagePack)
        VerifyUpstreamMessageSizes(jsonDefault, mpDefault);

        // Verify SkipResult_WithDeeplyNestedStructure (100,000 nested arrays ending in nil)
        VerifyDeeplyNestedSkip(mpDefault);

        // Cross-check upstream file test counts directly against git show HEAD:<file>
        VerifySourceProviderCountsDirectlyFromGit(providerCounts);

        familyCounts["upstream_roster_total"] = seenKeys.Count;
        return familyCounts;
    }

    /// <summary>Creates a single-byte segment for the upstream segmented handshake fixtures.</summary>
    private sealed class HandshakeSegment : ReadOnlySequenceSegment<byte>
    {
        /// <summary>Links this segment at its original offset without copying the underlying frame.</summary>
        private HandshakeSegment(byte[] frame, int offset, HandshakeSegment? previous)
        {
            Memory = frame.AsMemory(offset, 1);
            RunningIndex = offset;
            if (previous is not null) previous.Next = this;
        }

        /// <summary>Returns the nonempty handshake frame split at every byte boundary.</summary>
        internal static ReadOnlySequence<byte> Split(byte[] frame)
        {
            var first = new HandshakeSegment(frame, 0, null);
            var last = first;
            for (var i = 1; i < frame.Length; i++) last = new HandshakeSegment(frame, i, last);
            return new ReadOnlySequence<byte>(first, 0, last, 1);
        }
    }

    private static void VerifyRosterRowWithMicrosoftCodec(
        JsonObject obj,
        string key,
        byte[]? framed,
        JsonHubProtocol jsonDefault,
        MessagePackHubProtocol mpDefault)
    {
        var family = obj["family"]!.GetValue<string>();
        var method = obj["method"]!.GetValue<string>();
        var dataProvider = obj["dataProvider"]!.GetValue<string>();

        if (family == "handshake" && framed is not null)
        {
            var segmented = obj["options"]?["segmented"]?.GetValue<string>() == "per-byte";
            var seq = segmented ? HandshakeSegment.Split(framed) : new ReadOnlySequence<byte>(framed);
            var expected = obj["microsoftExpectation"]!.GetValue<string>();
            if (method == "ParsingHandshakeRequestMessageSuccessForValidMessages" || method == "ParsingHandshakeRequestMessageSuccessForValidMessageWithMultipleSegments")
            {
                // Pinned HandshakeProtocolTests.cs lines 15–23 include duplicate versions and two JSON roots.
                var version = obj["rowName"]!.GetValue<string>() switch { "2" or "3" => 10, "5" => 75, _ => 1 };
                if (!HandshakeProtocol.TryParseRequestMessage(ref seq, out var req) || req is null || req.Version != version
                    || (segmented ? $"protocol={req.Protocol},version={req.Version}" : req.Protocol) != expected)
                    throw new InvalidOperationException($"Handshake request mismatch for {key}");
            }
            else if (method == "ParsingHandshakeResponseMessageSuccessForValidMessages" || method == "ParsingHandshakeResponseMessageSuccessForValidMessageWithMultipleSegments")
            {
                if (!HandshakeProtocol.TryParseResponseMessage(ref seq, out var resp) || resp is null
                    || (segmented ? $"error={resp.Error}" : resp.Error) != (expected == "ok" ? null : expected))
                    throw new InvalidOperationException($"Handshake response mismatch for {key}");
            }
            else if (method == "ParsingHandshakeRequestNotCompleteReturnsFalse")
            {
                if (HandshakeProtocol.TryParseRequestMessage(ref seq, out _))
                    throw new InvalidOperationException($"Incomplete handshake unexpectedly parsed for {key}");
            }
            else if (method == "ParsingHandshakeRequestMessageThrowsForInvalidMessages")
            {
                ExpectThrows<InvalidDataException>(() => HandshakeProtocol.TryParseRequestMessage(ref seq, out _), key);
            }
            else if (method == "ParsingHandshakeResponseMessageThrowsForInvalidMessages")
            {
                ExpectThrows<InvalidDataException>(() => HandshakeProtocol.TryParseResponseMessage(ref seq, out _), key);
            }
            else
            {
                throw new InvalidDataException($"Unknown handshake method for {key}");
            }
            if (seq.Length != obj["expectedRemainderLength"]!.GetValue<int>()
                || framed.Length - seq.Length != obj["expectedConsumedLength"]!.GetValue<int>())
                throw new InvalidOperationException($"Handshake consumption mismatch for {key}");
        }
        else if (family == "json_protocol" && framed is not null)
        {
            if (method is "InvalidMessages" or "CustomInvalidMessages")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([], typeof(object));
                ExpectThrows<InvalidDataException>(() => jsonDefault.TryParseMessage(ref seq, binder, out _), key);
            }
            else if (method == "InvalidNestingWhileBindingTypesFails")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([typeof(int[])], null);
                ExpectThrows<InvalidDataException>(() => jsonDefault.TryParseMessage(ref seq, binder, out _), key);
            }
            else if (method == "ArgumentBindingErrors")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([typeof(int), typeof(string)], typeof(bool));
                if (!jsonDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not InvocationBindingFailureMessage)
                    throw new InvalidOperationException($"Expected InvocationBindingFailureMessage for {key}");
            }
            else if (method == "UnexpectedClientResultGivesEmptyCompletionMessage")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder();
                if (!jsonDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not CompletionMessage c || c.Result is not null || c.Error is not null)
                    throw new InvalidOperationException($"Expected empty CompletionMessage for {key}");
            }
            else if (method == "WrongTypeForClientResultGivesErrorCompletionMessage")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder(null, typeof(int));
                if (!jsonDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not CompletionMessage c || string.IsNullOrEmpty(c.Error))
                    throw new InvalidOperationException($"Expected error CompletionMessage for {key}");
            }
        }
        else if (family == "messagepack_protocol" && framed is not null)
        {
            if (dataProvider == "BaseInvalidPayloads")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([typeof(string)], typeof(string));
                ExpectThrows<InvalidDataException>(() => mpDefault.TryParseMessage(ref seq, binder, out _), key);
            }
            else if (dataProvider == "ArgumentBindingErrors")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([typeof(string)], typeof(string));
                if (!mpDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not InvocationBindingFailureMessage)
                    throw new InvalidOperationException($"Expected MessagePack InvocationBindingFailureMessage for {key}");
            }
            else if (method == "ParserDoesNotConsumePartialData")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([typeof(string)], typeof(string));
                if (mpDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not null)
                    throw new InvalidOperationException($"Expected partial data to return false for {key}");
            }
            else if (method == "ParseMessageWithExtraData")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder([], typeof(object));
                if (!mpDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not InvocationMessage inv || inv.InvocationId != "xyz" || inv.Target != "method")
                    throw new InvalidOperationException($"ParseMessageWithExtraData failed for {key}");
            }
            else if (method == "UnexpectedClientResultGivesEmptyCompletionMessage")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder();
                if (!mpDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not CompletionMessage c || c.Result is not null)
                    throw new InvalidOperationException($"UnexpectedClientResult failed for {key}");
            }
            else if (method == "WrongTypeForClientResultGivesErrorCompletionMessage")
            {
                var seq = new ReadOnlySequence<byte>(framed);
                var binder = new SimpleInvocationBinder(null, typeof(int));
                if (!mpDefault.TryParseMessage(ref seq, binder, out var msg) || msg is not CompletionMessage c || string.IsNullOrEmpty(c.Error))
                    throw new InvalidOperationException($"WrongTypeForClientResult failed for {key}");
            }
        }
    }

    private static void VerifyUpstreamMessageSizes(JsonHubProtocol jsonProto, MessagePackHubProtocol mpProto)
    {
        var cases = new (string Name, HubMessage Msg, int JsonSize, int MpSize)[]
        {
            ("InvocationMessage_WithoutInvocationId", new InvocationMessage("Target", [1]), 45, 15),
            ("InvocationMessage_WithInvocationId", new InvocationMessage("1", "Target", [1]), 64, 16),
            ("InvocationMessage_WithInvocationIdAndStreamId", new InvocationMessage("1", "Target", [1], ["2"]), 82, 18),
            ("CloseMessage_Empty", CloseMessage.Empty, 11, 5),
            ("CloseMessage_WithError", new CloseMessage("error"), 27, 10),
            ("StreamItemMessage_WithNullItem", new StreamItemMessage("1", null), 42, 7),
            ("StreamItemMessage_WithItem", new StreamItemMessage("1", 1), 39, 7),
            ("CompletionMessage_Empty", CompletionMessage.Empty("1"), 30, 7),
            ("CompletionMessage_WithResult", CompletionMessage.WithResult("1", 1), 41, 8),
            ("CompletionMessage_WithError", CompletionMessage.WithError("1", "error"), 46, 13),
            ("StreamInvocationMessage", new StreamInvocationMessage("1", "target", []), 63, 15),
            ("StreamInvocationMessage_WithStreamId", new StreamInvocationMessage("1", "target", [], ["2"]), 81, 17),
            ("CancelInvocationMessage", new CancelInvocationMessage("1"), 30, 6),
            ("PingMessage", PingMessage.Instance, 11, 3),
        };
        foreach (var (name, msg, jsonSize, mpSize) in cases)
        {
            var actualJson = jsonProto.GetMessageBytes(msg).Length;
            var actualMp = mpProto.GetMessageBytes(msg).Length;
            if (actualJson != jsonSize)
                throw new InvalidOperationException($"JSON MessageSize mismatch for {name}: expected {jsonSize}, got {actualJson}");
            if (actualMp != mpSize)
                throw new InvalidOperationException($"MessagePack MessageSize mismatch for {name}: expected {mpSize}, got {actualMp}");
        }
    }

    private static void VerifyDeeplyNestedSkip(MessagePackHubProtocol mpProto)
    {
        var body = new byte[10 + 100_000 + 1];
        body[0] = 0x95;
        body[1] = 3;
        body[2] = 0x80;
        body[3] = 0xA3;
        body[4] = (byte)'x';
        body[5] = (byte)'y';
        body[6] = (byte)'z';
        body[7] = 3;
        // Wait: 8 header bytes before nested arrays
        var unframed = new byte[8 + 100_000 + 1];
        Array.Copy(body, 0, unframed, 0, 8);
        Array.Fill(unframed, (byte)0x91, 8, 100_000);
        unframed[^1] = 0xC0;

        var framed = CodecCli.FrameBytes("messagepack", unframed);
        var seq = new ReadOnlySequence<byte>(framed);
        if (!mpProto.TryParseMessage(ref seq, new SimpleInvocationBinder(), out var msg) || msg is not CompletionMessage || seq.Length != 0)
            throw new InvalidOperationException("SkipResult_WithDeeplyNestedStructure failed on MessagePackHubProtocol");
    }

    private void VerifySourceProviderCountsDirectlyFromGit(Dictionary<string, int> providerCounts)
    {
        // Cross-check upstream dictionary counts directly by inspecting immutable Git blobs
        int CountEntries(string relPath, string dictName, string ctorName)
        {
            var content = RunGit(_sourceDir, "--no-replace-objects", "show", $"{CodecCli.ExpectedUpstreamCommit}:src/SignalR/{relPath}");
            var start = content.IndexOf($" {dictName} =>", StringComparison.Ordinal);
            if (start < 0) throw new InvalidOperationException($"Provider {dictName} not found in {relPath}");
            var end = content.IndexOf(".ToDictionary(", start, StringComparison.Ordinal);
            var block = content[start..end];
            // Strip single-line comments so commented-out entries are excluded per SR-P01
            var stripped = Regex.Replace(block, @"//[^\r\n]*", "");
            return Regex.Matches(stripped, $@"\bnew\s+{Regex.Escape(ctorName)}\s*\(").Count;
        }

        void AssertGitCount(string relPath, string dictName, string ctorName, string key)
        {
            var gitCount = CountEntries(relPath, dictName, ctorName);
            var invCount = providerCounts.GetValueOrDefault(key);
            if (gitCount != invCount)
                throw new InvalidOperationException($"Git vs inventory mismatch for {key}: git={gitCount}, inventory={invCount}");
        }

        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/JsonHubProtocolTestsBase.cs", "ProtocolTestData", "JsonProtocolTestData", "JsonHubProtocolTestsBase.ProtocolTestData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/JsonHubProtocolTestsBase.cs", "OutOfOrderJsonTestData", "JsonProtocolTestData", "JsonHubProtocolTestsBase.OutOfOrderJsonTestData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/JsonHubProtocolTestsBase.cs", "MessageSizeData", "MessageSizeTestData", "JsonHubProtocolTestsBase.MessageSizeData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/JsonHubProtocolTestsBase.cs", "ClientResultData", "ClientResultTestData", "JsonHubProtocolTestsBase.ClientResultData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/JsonHubProtocolTests.cs", "CustomProtocolTestData", "JsonProtocolTestData", "JsonHubProtocolTests.CustomProtocolTestData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTestBase.cs", "BaseTestData", "ProtocolTestData", "MessagePackHubProtocolTestBase.BaseTestData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTestBase.cs", "BaseInvalidPayloads", "InvalidMessageData", "MessagePackHubProtocolTestBase.BaseInvalidPayloads");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTestBase.cs", "ArgumentBindingErrors", "InvalidMessageData", "MessagePackHubProtocolTestBase.ArgumentBindingErrors");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTestBase.cs", "MessageSizeData", "MessageSizeTestData", "MessagePackHubProtocolTestBase.MessageSizeData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTests.cs", "TestData", "ProtocolTestData", "MessagePackHubProtocolTests.TestData");
        AssertGitCount("common/SignalR.Common/test/Internal/Protocol/MessagePackHubProtocolTests.cs", "ClientResultData", "ClientResultTestData", "MessagePackHubProtocolTests.ClientResultData");
    }

    private static Dictionary<string, HubMessage> BuildF01ToF16Messages()
    {
        var f03 = new InvocationMessage("i", "Echo", ["a"], ["u"])
        {
            Headers = new Dictionary<string, string> { ["h"] = "v" }
        };
        return new Dictionary<string, HubMessage>(StringComparer.Ordinal)
        {
            ["F01"] = new InvocationMessage("i", "Echo", ["a"]),
            ["F02"] = new InvocationMessage(null, "Echo", ["a"]),
            ["F03"] = f03,
            ["F04"] = new StreamItemMessage("i", "a"),
            ["F05"] = new StreamItemMessage("i", null),
            ["F06"] = CompletionMessage.WithError("i", "E"),
            ["F07"] = CompletionMessage.Empty("i"),
            ["F08"] = CompletionMessage.WithResult("i", "a"),
            ["F09"] = CompletionMessage.WithResult("i", null),
            ["F10"] = new StreamInvocationMessage("i", "Echo", ["a"]),
            ["F11"] = new CancelInvocationMessage("i"),
            ["F12"] = PingMessage.Instance,
            ["F13"] = CloseMessage.Empty,
            ["F14"] = new CloseMessage("E", allowReconnect: true),
            ["F15"] = new AckMessage(1),
            ["F16"] = new SequenceMessage(1),
        };
    }

    private static byte[]? TryDecodeField(JsonObject obj, string hexKey, string b64Key)
    {
        if (obj[hexKey] is JsonNode hn && hn.GetValueKind() == JsonValueKind.String)
            return Convert.FromHexString(hn.GetValue<string>());
        if (obj[b64Key] is JsonNode bn && bn.GetValueKind() == JsonValueKind.String)
            return Convert.FromBase64String(bn.GetValue<string>());
        return null;
    }

    private static void VerifyByteFields(JsonObject obj, byte[] unframed, byte[] framed, string label)
    {
        var expUnfrLen = obj["unframedLength"]!.GetValue<int>();
        var expUnfrSha = obj["unframedSha256"]!.GetValue<string>();
        var expFrLen = obj["framedLength"]!.GetValue<int>();
        var expFrSha = obj["framedSha256"]!.GetValue<string>();

        if (unframed.Length != expUnfrLen)
            throw new InvalidOperationException($"Unframed length mismatch for {label}: expected {expUnfrLen}, got {unframed.Length}");
        var actUnfrSha = Convert.ToHexStringLower(SHA256.HashData(unframed));
        if (!string.Equals(actUnfrSha, expUnfrSha, StringComparison.Ordinal))
            throw new InvalidOperationException($"Unframed SHA-256 mismatch for {label}: expected {expUnfrSha}, got {actUnfrSha}");

        if (framed.Length != expFrLen)
            throw new InvalidOperationException($"Framed length mismatch for {label}: expected {expFrLen}, got {framed.Length}");
        var actFrSha = Convert.ToHexStringLower(SHA256.HashData(framed));
        if (!string.Equals(actFrSha, expFrSha, StringComparison.Ordinal))
            throw new InvalidOperationException($"Framed SHA-256 mismatch for {label}: expected {expFrSha}, got {actFrSha}");
    }

    private static void RequireDisposition(string disposition, string label)
    {
        if (!ValidDispositions.Contains(disposition))
            throw new InvalidDataException($"Invalid disposition '{disposition}' on {label}");
    }

    private static void ExpectThrows<TException>(Action action, string label) where TException : Exception
    {
        try
        {
            action();
        }
        catch (TException)
        {
            return;
        }
        throw new InvalidOperationException($"Expected {typeof(TException).Name} for {label}, but no exception was thrown");
    }

    private static string RunGit(string workingDir, params string[] args)
    {
        var psi = new ProcessStartInfo("git")
        {
            WorkingDirectory = workingDir,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        using var proc = Process.Start(psi) ?? throw new InvalidOperationException("Failed to launch git");
        var stdout = proc.StandardOutput.ReadToEnd();
        var stderr = proc.StandardError.ReadToEnd();
        proc.WaitForExit();
        if (proc.ExitCode != 0)
            throw new InvalidOperationException($"git {string.Join(' ', args)} failed ({proc.ExitCode}): {stderr.Trim()}");
        return stdout;
    }
}
