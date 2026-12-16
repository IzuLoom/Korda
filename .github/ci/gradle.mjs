import { spawn } from 'node:child_process';
import { constants } from 'node:os';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';

const maxAttempts = 3;
const pauseMs = 120_000;
const tailLength = 128 * 1024;
const mirrorScript = fileURLToPath(new URL('./central-mirror.init.gradle.kts', import.meta.url));
const centralRateLimit = /Could not (?:GET|HEAD) 'https:\/\/repo\.maven\.apache\.org\/maven2\/[^'\r\n]+'\.?\s*> Received status code 429\b/;
const transientStatus = /\b(?:status code:?|HTTP(?: response code:?)?) (?:408|429|50[0234])\b/i;
const transientConnection = /\b(?:timed out|TimeoutException|SocketTimeoutException|UnknownHostException|connection reset|connection refused|temporary failure in name resolution)\b/i;
const downloadRequest = /\b(?:Could not (?:GET|HEAD|download(?: pinned file)?)|Failed to download|Unable to download|Downloading)\b[^\r\n]*https?:\/\//i;

/** Identify retryable downloads in Gradle's final failure, including the wrapper-selected DSL plugin. */
export function isTransientDownloadFailure(output) {
  // Gradle's wrapper fails before Gradle starts and reports its own Java exception.
  const wrapperFailure = output.match(/^Exception in thread "main"[\s\S]*?org\.gradle\.wrapper\./m)?.[0];
  if (wrapperFailure && /\bhttps?:\/\//i.test(wrapperFailure) &&
      (transientStatus.test(wrapperFailure) || transientConnection.test(wrapperFailure) ||
       /\bDownloading from .+ failed: timeout\b/i.test(wrapperFailure))) {
    return true;
  }

  const failure = output.lastIndexOf('* What went wrong:');
  if (failure === -1 || /\bBuild completed with \d+ failures\b/i.test(output)) return false;
  const lines = output.slice(failure).split(/\r?\n/);
  if (lines.some(line => /^\s*>\s*Download retries exhausted for\b/i.test(line))) return false;
  // Gradle can hide the HTTP cause behind "plugin not found". Only the kotlin-dsl
  // shorthand selects its version from the pinned Gradle distribution in this build.
  const plugin = lines[1]?.match(/^Plugin \[id: '([^']+)', version: '([^']+)'\] was not found /);
  if (plugin?.[1] === 'org.gradle.kotlin.kotlin-dsl') {
    const marker = plugin[1] + ':' + plugin[1] + '.gradle.plugin:' + plugin[2];
    if (lines.includes("- Plugin Repositories (could not resolve plugin artifact '" + marker + "')") &&
        lines.some(line => /^\s*Gradle Central Plugin Repository(?:\(|$)/.test(line))) return true;
  }
  for (let index = 1; index < lines.length && !lines[index].startsWith('* '); index++) {
    const request = lines[index];
    if (!downloadRequest.test(request)) continue;
    // The next, more deeply indented line is Gradle's cause for this request.
    const cause = lines[index + 1] ?? '';
    const detail = cause.search(/\S/) > request.search(/\S/) ? cause : '';
    if (transientStatus.test(request) || transientStatus.test(detail) ||
        transientConnection.test(request) || transientConnection.test(detail)) return true;
  }
  return false;
}

/** Retry a temporary download failure up to twice, preserving the final exit code. */
export async function runGradle(args, run = launchGradle, wait = delay) {
  const noMirrorFlag = args.includes('--no-central-mirror');
  const forwarded = noMirrorFlag ? args.filter(arg => arg !== '--no-central-mirror') : args;
  const targetsLibrary = forwarded.some(arg => /^:[a-z][a-z0-9-]*:/.test(arg) && !arg.startsWith(':mxc:'));
  const allowMirror = !noMirrorFlag && !targetsLibrary;
  const publishes = forwarded.some(arg => !arg.startsWith('-') && /^publish/i.test(arg.split(':').at(-1)));
  const preparesTag = forwarded.some(arg => arg.split(':').at(-1) === 'prepareReleaseTag');
  let mirror = false;
  for (let attempt = 1; ; attempt++) {
    const { code, output } = await run(mirror ? ['--init-script', mirrorScript, ...forwarded] : forwarded);
    if (code === 0 || publishes || attempt === maxAttempts) return code;
    const failure = output.slice(output.lastIndexOf('* What went wrong:'));
    // A mirror can lag behind Central. Allow the remaining attempt on the original repository.
    const missing = mirror && failure.includes('https://maven-central.storage-download.googleapis.com/maven2/') &&
      /Could not find |Received status code 404\b/.test(failure);
    if (!missing && !isTransientDownloadFailure(output)) return code;
    // Tag creation can only be retried while Gradle is still bootstrapping or configuring.
    if (preparesTag && !/configuring (?:root )?project|org\.gradle\.wrapper\./i.test(output)) return code;
    mirror = allowMirror && !mirror && centralRateLimit.test(failure);
    console.error('Gradle download failed. Retrying in %s seconds (attempt %s/%s).%s',
      pauseMs / 1000, attempt + 1, maxAttempts, mirror ? ' Using the Google-hosted Maven Central mirror.' : '');
    await wait(pauseMs);
  }
}

/** Start the wrapper from the caller's checkout and preserve both output streams. */
async function launchGradle(args) {
  const windows = process.platform === 'win32';
  let command = './gradlew';
  let commandArgs = args;
  if (windows) {
    // A batch script needs cmd.exe. Quote every argument and reject characters
    // that can break cmd.exe quoting or trigger expansion, even inside quotes.
    if (args.some(arg => /["%\x00\r\n]/.test(arg))) {
      throw new Error('Windows Gradle arguments cannot contain double quotes, percent signs, or line breaks.');
    }
    const quoted = args.map(arg => '"' + arg.replace(/\\+$/, trailing => trailing + trailing) + '"');
    command = process.env.ComSpec || 'cmd.exe';
    commandArgs = ['/d', '/s', '/v:off', '/c', '".\\gradlew.bat ' + quoted.join(' ') + '"'];
  }
  const child = spawn(command, commandArgs, {
    stdio: ['inherit', 'pipe', 'pipe'],
    windowsVerbatimArguments: windows,
  });
  const tails = ['', ''];
  for (const [index, stream, destination] of [[0, child.stdout, process.stdout], [1, child.stderr, process.stderr]]) {
    stream.on('data', chunk => {
      tails[index] = (tails[index] + chunk.toString()).slice(-tailLength);
    });
    stream.pipe(destination, { end: false });
  }
  return new Promise((resolve, reject) => {
    child.on('error', reject);
    child.on('close', (code, signal) => {
      resolve({ code: code ?? 128 + (constants.signals[signal] ?? 0), output: signal ? '' : tails.join('\n') });
    });
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    process.exitCode = await runGradle(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
