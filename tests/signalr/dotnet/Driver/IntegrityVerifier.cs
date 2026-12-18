using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.SignalR.Client;
using Microsoft.AspNetCore.SignalR.Protocol;

namespace Korda.SignalR.Driver;

public sealed record HostChallengeInfo(
    string RunNonce,
    long Pid,
    string Role,
    string Profile,
    string Uri,
    string Challenge,
    Dictionary<string, string> RuntimeVersions,
    Dictionary<string, string> LibraryHashes
);

public sealed record IntegrityReport(
    string RuntimeVersion,
    string FrameworkDescription,
    Dictionary<string, string> AssemblyVersions,
    Dictionary<string, string> AssemblyHashes,
    Dictionary<string, string> PackageLockHashes,
    string? VectorsDigest,
    int? VectorCaseCount,
    HostChallengeInfo? HostChallenge
);

public static partial class IntegrityVerifier
{
    private const string ExpectedRuntimePrefix = "11.0.1";

    [GeneratedRegex("^[0-9a-f]{32}$")]
    private static partial Regex ChallengeHexRegex();

    public static Uri ValidateLoopbackUri(string rawUrl)
    {
        if (!Uri.TryCreate(rawUrl, UriKind.Absolute, out var uri))
        {
            throw new ArgumentException("Malformed target URI");
        }
        if (uri.Scheme is not ("http" or "https"))
        {
            throw new ArgumentException($"Target URI must use http or https, got '{uri.Scheme}'");
        }
        if (!string.IsNullOrEmpty(uri.UserInfo) || !string.IsNullOrEmpty(uri.Query) || !string.IsNullOrEmpty(uri.Fragment))
        {
            throw new ArgumentException("Target base URI cannot carry credentials, query string, or fragment");
        }
        if (uri.Host is not ("127.0.0.1" or "localhost" or "::1" or "[::1]"))
        {
            throw new ArgumentException($"Target URI must bind strictly to loopback, got '{uri.Host}'");
        }
        return uri;
    }

    public static void VerifyHostChallenge(
        HostChallengeInfo actual,
        string? expectedRole,
        long? expectedPid,
        string? expectedChallenge,
        string? expectedRunNonce,
        string? expectedProfile)
    {
        if (string.IsNullOrWhiteSpace(actual.RunNonce))
        {
            throw new InvalidOperationException("Host challenge missing runNonce");
        }
        if (actual.Pid <= 0)
        {
            throw new InvalidOperationException($"Host challenge invalid PID: {actual.Pid}");
        }
        if (string.IsNullOrWhiteSpace(actual.Role))
        {
            throw new InvalidOperationException("Host challenge missing role");
        }
        if (string.IsNullOrWhiteSpace(actual.Profile))
        {
            throw new InvalidOperationException("Host challenge missing profile");
        }
        if (!ChallengeHexRegex().IsMatch(actual.Challenge))
        {
            throw new InvalidOperationException("Host challenge must be 32 lowercase hex characters");
        }
        ValidateLoopbackUri(actual.Uri);

        if (!string.IsNullOrEmpty(expectedRunNonce) && actual.RunNonce != expectedRunNonce)
        {
            throw new InvalidOperationException("Substituted host detected: runNonce mismatch");
        }
        if (expectedPid.HasValue && actual.Pid != expectedPid.Value)
        {
            throw new InvalidOperationException($"Substituted host detected: PID mismatch (expected {expectedPid.Value}, got {actual.Pid})");
        }
        if (!string.IsNullOrEmpty(expectedRole) && actual.Role != expectedRole)
        {
            throw new InvalidOperationException($"Substituted host detected: role mismatch (expected '{expectedRole}', got '{actual.Role}')");
        }
        if (!string.IsNullOrEmpty(expectedProfile) && actual.Profile != expectedProfile)
        {
            throw new InvalidOperationException($"Substituted host detected: profile mismatch (expected '{expectedProfile}', got '{actual.Profile}')");
        }
        if (!string.IsNullOrEmpty(expectedChallenge) && actual.Challenge != expectedChallenge)
        {
            throw new InvalidOperationException("Substituted host detected: 128-bit challenge mismatch");
        }
    }

    public static (string Digest, int CaseCount) ComputeVectorsDigest(string vectorsDir)
    {
        var resolved = Path.GetFullPath(vectorsDir);
        if (!Directory.Exists(resolved))
        {
            throw new DirectoryNotFoundException($"Vectors directory not found: {resolved}");
        }
        if (File.GetAttributes(resolved).HasFlag(FileAttributes.ReparsePoint))
        {
            throw new InvalidOperationException($"Symbolic link forbidden for vectors directory: {resolved}");
        }

        var relPaths = new List<string>();
        CollectFiles(resolved, resolved, relPaths);
        if (relPaths.Count == 0)
        {
            throw new InvalidOperationException($"Vectors directory is empty: {resolved}");
        }

        relPaths.Sort((a, b) =>
        {
            var ba = Encoding.UTF8.GetBytes(a);
            var bb = Encoding.UTF8.GetBytes(b);
            return ba.AsSpan().SequenceCompareTo(bb);
        });

        using var ms = new MemoryStream();
        var caseCount = 0;
        foreach (var rel in relPaths)
        {
            var full = Path.Combine(resolved, rel.Replace('/', Path.DirectorySeparatorChar));
            var bytes = File.ReadAllBytes(full);
            var hash = PayloadDigests.Sha256Hex(bytes);
            var line = Encoding.UTF8.GetBytes($"{hash} tests/signalr/vectors/{rel}\n");
            ms.Write(line, 0, line.Length);

            if (rel.EndsWith(".jsonl", StringComparison.Ordinal))
            {
                var text = Encoding.UTF8.GetString(bytes);
                caseCount += text.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Length;
            }
            else if (rel.EndsWith("inventory.json", StringComparison.Ordinal) || rel.EndsWith("manifest.json", StringComparison.Ordinal))
            {
                using var doc = JsonDocument.Parse(bytes);
                if (doc.RootElement.TryGetProperty("cases", out var casesEl) && casesEl.ValueKind == JsonValueKind.Array)
                {
                    caseCount = Math.Max(caseCount, casesEl.GetArrayLength());
                }
                else if (doc.RootElement.TryGetProperty("caseCount", out var countEl) && countEl.TryGetInt32(out var c))
                {
                    caseCount = Math.Max(caseCount, c);
                }
            }
        }

        var digest = PayloadDigests.Sha256Hex(ms.ToArray());
        return (digest, caseCount);
    }

    private static void CollectFiles(string rootDir, string currentDir, List<string> outPaths)
    {
        foreach (var entry in Directory.EnumerateFileSystemEntries(currentDir))
        {
            var attr = File.GetAttributes(entry);
            if (attr.HasFlag(FileAttributes.ReparsePoint))
            {
                throw new InvalidOperationException($"Symbolic link forbidden under vectors directory: {entry}");
            }
            if (attr.HasFlag(FileAttributes.Directory))
            {
                CollectFiles(rootDir, entry, outPaths);
            }
            else
            {
                var rel = Path.GetRelativePath(rootDir, entry).Replace('\\', '/');
                outPaths.Add(rel);
            }
        }
    }

    public static async Task<IntegrityReport> VerifyPreConnectionAsync(
        DriverOptions options,
        ReferenceHostControl? hostControl,
        CancellationToken ct)
    {
        var frameworkDesc = RuntimeInformation.FrameworkDescription;
        var coreInfoVer = typeof(object).Assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion
            ?? Environment.Version.ToString();
        var runtimeSemVer = coreInfoVer.Split('+')[0];
        if (!runtimeSemVer.Equals(ExpectedRuntimePrefix, StringComparison.Ordinal) &&
            !frameworkDesc.Contains(ExpectedRuntimePrefix, StringComparison.Ordinal))
        {
            throw new InvalidOperationException(
                $"Runtime version mismatch: SR-LAB requires .NET {ExpectedRuntimePrefix}, got {frameworkDesc} ({coreInfoVer})");
        }

        // Force load SignalR assemblies and verify versions + binary SHA-256 hashes
        var signalrAssemblies = new Assembly[]
        {
            typeof(HubConnectionBuilderHttpExtensions).Assembly,
            typeof(HubConnectionBuilder).Assembly,
            typeof(HubProtocolConstants).Assembly,
            typeof(JsonHubProtocol).Assembly,
            typeof(MessagePackHubProtocol).Assembly,
        };

        var assemblyVersions = new Dictionary<string, string>(StringComparer.Ordinal);
        var assemblyHashes = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var asm in signalrAssemblies)
        {
            var name = asm.GetName().Name ?? "unknown";
            var infoVer = asm.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion
                ?? asm.GetName().Version?.ToString()
                ?? "unknown";
            var semVer = infoVer.Split('+')[0];
            if (!semVer.Equals(ExpectedRuntimePrefix, StringComparison.Ordinal))
            {
                throw new InvalidOperationException(
                    $"SignalR assembly version mismatch for {name}: expected {ExpectedRuntimePrefix}, got {infoVer}");
            }
            assemblyVersions[name] = infoVer;
            if (!string.IsNullOrEmpty(asm.Location) && File.Exists(asm.Location))
            {
                assemblyHashes[name] = PayloadDigests.Sha256Hex(File.ReadAllBytes(asm.Location));
            }
        }

        // Verify packages.lock.json when discoverable
        var packageLockHashes = new Dictionary<string, string>(StringComparer.Ordinal);
        var lockPath = FindPackagesLockFile();
        if (lockPath is not null)
        {
            var lockBytes = File.ReadAllBytes(lockPath);
            packageLockHashes["packages.lock.json"] = PayloadDigests.Sha256Hex(lockBytes);
            using var lockDoc = JsonDocument.Parse(lockBytes);
            if (lockDoc.RootElement.TryGetProperty("dependencies", out var depsEl) &&
                depsEl.TryGetProperty("net11.0", out var tfmEl))
            {
                VerifyLockedPackage(tfmEl, "Microsoft.AspNetCore.SignalR.Client", ExpectedRuntimePrefix, packageLockHashes);
                VerifyLockedPackage(tfmEl, "Microsoft.AspNetCore.SignalR.Protocols.MessagePack", ExpectedRuntimePrefix, packageLockHashes);
            }
            else
            {
                throw new InvalidOperationException($"packages.lock.json missing net11.0 dependencies: {lockPath}");
            }
        }

        string? vectorsDigest = null;
        int? vectorCaseCount = null;
        if (!string.IsNullOrWhiteSpace(options.VectorsDir))
        {
            var (digest, count) = ComputeVectorsDigest(options.VectorsDir);
            vectorsDigest = digest;
            vectorCaseCount = count;
            if (!string.IsNullOrWhiteSpace(options.ExpectedVectorsDigest) &&
                !string.Equals(digest, options.ExpectedVectorsDigest, StringComparison.OrdinalIgnoreCase))
            {
                throw new InvalidOperationException(
                    $"Vectors digest mismatch: expected {options.ExpectedVectorsDigest}, got {digest}");
            }
        }

        HostChallengeInfo? challenge = null;
        if (hostControl is not null)
        {
            challenge = await hostControl.GetChallengeAsync(ct);
            VerifyHostChallenge(
                challenge,
                options.ExpectedRole,
                options.ExpectedPid,
                options.ExpectedChallenge,
                options.ExpectedRunNonce,
                options.ExpectedProfile);
        }
        else if (!string.IsNullOrEmpty(options.ExpectedRole) ||
                 options.ExpectedPid.HasValue ||
                 !string.IsNullOrEmpty(options.ExpectedChallenge) ||
                 !string.IsNullOrEmpty(options.ExpectedRunNonce))
        {
            throw new InvalidOperationException(
                "Expected host RoleChallenge parameters were provided without --control-url; failing closed");
        }

        return new IntegrityReport(
            RuntimeVersion: runtimeSemVer,
            FrameworkDescription: frameworkDesc,
            AssemblyVersions: assemblyVersions,
            AssemblyHashes: assemblyHashes,
            PackageLockHashes: packageLockHashes,
            VectorsDigest: vectorsDigest,
            VectorCaseCount: vectorCaseCount,
            HostChallenge: challenge
        );
    }

    private static void VerifyLockedPackage(
        JsonElement tfmEl,
        string packageName,
        string expectedVersion,
        Dictionary<string, string> outHashes)
    {
        if (!tfmEl.TryGetProperty(packageName, out var pkgEl))
        {
            throw new InvalidOperationException($"packages.lock.json missing required package '{packageName}'");
        }
        var resolved = pkgEl.TryGetProperty("resolved", out var resEl) ? resEl.GetString() : null;
        var contentHash = pkgEl.TryGetProperty("contentHash", out var hashEl) ? hashEl.GetString() : null;
        if (resolved != expectedVersion)
        {
            throw new InvalidOperationException(
                $"packages.lock.json version mismatch for '{packageName}': expected {expectedVersion}, got {resolved}");
        }
        if (string.IsNullOrWhiteSpace(contentHash))
        {
            throw new InvalidOperationException($"packages.lock.json missing contentHash for '{packageName}'");
        }
        outHashes[packageName] = contentHash;
    }

    private static string? FindPackagesLockFile()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        for (var depth = 0; depth < 6 && dir is not null; depth++, dir = dir.Parent)
        {
            var candidate = Path.Combine(dir.FullName, "packages.lock.json");
            if (File.Exists(candidate))
            {
                return candidate;
            }
        }
        return null;
    }
}
