using System.Net.Security;
using System.Security.Cryptography.X509Certificates;

namespace Korda.SignalR.Driver;

public static class TlsFactory
{
    public static X509Certificate2? LoadCaCertificate(string? caCertPath)
    {
        if (string.IsNullOrWhiteSpace(caCertPath))
        {
            return null;
        }
        var pem = File.ReadAllText(caCertPath);
        return X509Certificate2.CreateFromPem(pem);
    }

    public static bool ValidateCertificate(
        X509Certificate? certificate,
        X509Chain? chain,
        SslPolicyErrors sslPolicyErrors,
        X509Certificate2? privateCa)
    {
        if (sslPolicyErrors == SslPolicyErrors.None)
        {
            return true;
        }
        if (privateCa is null || certificate is null)
        {
            return false;
        }
        // Reject missing cert or hostname mismatch strictly — never disable hostname verification.
        if ((sslPolicyErrors & SslPolicyErrors.RemoteCertificateNotAvailable) != 0 ||
            (sslPolicyErrors & SslPolicyErrors.RemoteCertificateNameMismatch) != 0)
        {
            return false;
        }

        using var leaf = certificate as X509Certificate2 ?? new X509Certificate2(certificate);
        using var customChain = new X509Chain();
        customChain.ChainPolicy.TrustMode = X509ChainTrustMode.CustomRootTrust;
        customChain.ChainPolicy.CustomTrustStore.Add(privateCa);
        if (chain is not null)
        {
            foreach (var elem in chain.ChainElements)
            {
                if (!elem.Certificate.Thumbprint.Equals(leaf.Thumbprint, StringComparison.OrdinalIgnoreCase))
                {
                    customChain.ChainPolicy.ExtraStore.Add(elem.Certificate);
                }
            }
        }
        customChain.ChainPolicy.RevocationMode = X509RevocationMode.NoCheck;
        customChain.ChainPolicy.VerificationFlags = X509VerificationFlags.NoFlag;
        return customChain.Build(leaf);
    }

    public static HttpClientHandler CreateHttpClientHandler(X509Certificate2? privateCa)
    {
        var handler = new HttpClientHandler();
        if (privateCa is not null)
        {
            handler.ServerCertificateCustomValidationCallback = (_, cert, chain, errors) =>
                ValidateCertificate(cert, chain, errors, privateCa);
        }
        return handler;
    }

    public static HttpClient CreateHttpClient(X509Certificate2? privateCa, TimeSpan? timeout = null)
    {
        var client = new HttpClient(CreateHttpClientHandler(privateCa), disposeHandler: true);
        client.Timeout = timeout ?? TimeSpan.FromSeconds(20);
        return client;
    }
}
