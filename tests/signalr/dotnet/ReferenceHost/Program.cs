using System.Text;
using Microsoft.AspNetCore.Http.Connections;
using Korda.SignalR.ReferenceHost;

var cfg = new HostOptionsConfig();
for (var i = 0; i < args.Length; i++)
{
    switch (args[i])
    {
        case "--run-nonce":
            cfg.RunNonce = args[++i];
            break;
        case "--challenge":
            cfg.Challenge = args[++i];
            break;
        case "--control-token":
            cfg.ControlToken = args[++i];
            break;
        case "--control-token-file":
            cfg.ControlToken = File.ReadAllText(args[++i], Encoding.UTF8).Trim();
            break;
        case "--auth-secret":
            cfg.AuthSecret = Encoding.UTF8.GetBytes(args[++i]);
            break;
        case "--auth-secret-file":
            cfg.AuthSecret = Encoding.UTF8.GetBytes(File.ReadAllText(args[++i], Encoding.UTF8).Trim());
            break;
        case "--tls-cert":
            cfg.TlsCertPath = args[++i];
            break;
        case "--tls-key":
            cfg.TlsKeyPath = args[++i];
            break;
        case "--tls-password":
            cfg.TlsPassword = args[++i];
            break;
        case "--https-only":
            cfg.HttpsOnly = true;
            break;
        case "--min-negotiate-version":
            cfg.MinNegotiateVersion = int.Parse(args[++i]);
            break;
        case "--stateful-reconnect-window-ms":
            cfg.StatefulReconnectWindowMs = int.Parse(args[++i]);
            break;
        case "--stateful-reconnect-buffer-bytes":
            cfg.StatefulReconnectBufferBytes = long.Parse(args[++i]);
            break;
        case "--disable-transport":
            cfg.DisabledTransportsOnNoWs.Add(Enum.Parse<HttpTransportType>(args[++i], ignoreCase: true));
            break;
        case "--disable-transport-on":
        {
            var spec = args[++i];
            var eq = spec.IndexOf('=');
            if (eq <= 0 || eq == spec.Length - 1)
                throw new ArgumentException($"Invalid --disable-transport-on '{spec}', expected <route>=<transport>");
            var route = spec[..eq];
            var tr = Enum.Parse<HttpTransportType>(spec[(eq + 1)..], ignoreCase: true);
            if (!cfg.DisabledTransportsByRoute.TryGetValue(route, out var set))
            {
                set = new HashSet<HttpTransportType>();
                cfg.DisabledTransportsByRoute[route] = set;
            }
            set.Add(tr);
            break;
        }
        case "--self-verify":
            cfg.SelfVerify = true;
            break;
        default:
            throw new ArgumentException($"Unknown ReferenceHost option: {args[i]}");
    }
}

if (cfg.SelfVerify)
{
    var rc = await HostRunner.RunSelfVerifyAsync(cfg);
    Environment.ExitCode = rc;
    return;
}

var state = new LabState();
var tokens = new LabTokenService(cfg.AuthSecret);
var app = HostRunner.BuildApp(cfg, state, tokens);

await app.StartAsync();
var (primaryUri, _, _) = HostRunner.ResolveAddresses(app);
var readiness = HostRunner.BuildReadinessObject(cfg, primaryUri);
Console.Out.WriteLine(readiness.ToJsonString());
Console.Out.Flush();

await app.WaitForShutdownAsync();
