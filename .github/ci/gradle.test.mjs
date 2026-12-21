import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { isTransientDownloadFailure, runGradle } from './gradle.mjs';

const mavenFailure = [
  'FAILURE: Build failed with an exception.',
  '',
  '* What went wrong:',
  "> A problem occurred configuring project ':build-logic'.",
  '   > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.10.',
  "     > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'.",
  '        > Received status code 429 from server: Too Many Requests',
  '',
  '* Try:',
  '> Run with --stacktrace option to get the stack trace.',
].join('\n');

test('detects the original Maven 429 and temporary dependency and wrapper download failures', () => {
  assert.ok(isTransientDownloadFailure(mavenFailure));
  assert.ok(isTransientDownloadFailure(mavenFailure.replace('429 from server: Too Many Requests', '503 from server: Service Unavailable')));
  assert.ok(isTransientDownloadFailure(mavenFailure.replace('Received status code 429 from server: Too Many Requests', 'Read timed out')));
  assert.ok(isTransientDownloadFailure([
    'Downloading https://services.gradle.org/distributions/gradle-bin.zip',
    'Exception in thread "main" java.io.IOException: Downloading from https://services.gradle.org/distributions/gradle-bin.zip failed: timeout (60000ms)',
    '    at org.gradle.wrapper.Install.fetchDistribution(SourceFile:3)',
  ].join('\n')));
});

test('ignores permanent downloads, ordinary failures, and downloads already retried by a build task', () => {
  assert.equal(isTransientDownloadFailure(mavenFailure.replace('429 from server: Too Many Requests', '404 from server: Not Found')), false);
  assert.equal(isTransientDownloadFailure('Read timed out'), false);
  assert.equal(isTransientDownloadFailure('* What went wrong:\n> Execution failed for task :test.\n  > Some tests failed.'), false);
  assert.equal(isTransientDownloadFailure(mavenFailure.replace('Could not resolve org.jetbrains.kotlin', 'Download retries exhausted for org.jetbrains.kotlin')), false);
});

test('retries the wrapper-selected Kotlin DSL marker when Gradle omits the HTTP cause', async () => {
  // The merged build failed during plugin resolution, before Gradle could start :test.
  const failure = [
    '* What went wrong:',
    "Plugin [id: 'org.gradle.kotlin.kotlin-dsl', version: '6.7.6'] was not found in any of the following sources:",
    '',
    "- Gradle Core Plugins (plugin is not in 'org.gradle' namespace)",
    '- Included Builds (No included builds contain this plugin)',
    "- Plugin Repositories (could not resolve plugin artifact 'org.gradle.kotlin.kotlin-dsl:org.gradle.kotlin.kotlin-dsl.gradle.plugin:6.7.6')",
    '  Searched in the following repositories:',
    '    MavenRepo',
    '    Gradle Central Plugin Repository',
    '',
    '* Try:',
  ].join('\n');
  assert.ok(isTransientDownloadFailure(failure.replaceAll('\n', '\r\n')));
  assert.ok(isTransientDownloadFailure(failure.replace('Plugin Repository', 'Plugin Repository(http://127.0.0.1/m2/)')));
  assert.equal(isTransientDownloadFailure(failure.replaceAll('org.gradle.kotlin.kotlin-dsl', 'unknown.plugin')), false);
  assert.equal(isTransientDownloadFailure(failure.replace('gradle.plugin:6.7.6', 'gradle.plugin:1.2.3')), false);
  assert.equal(isTransientDownloadFailure(failure.replace('Gradle Central Plugin Repository', 'MavenRepo')), false);
  assert.equal(isTransientDownloadFailure(failure + '\n* What went wrong:\nExecution failed for task :test.'), false);

  const delays = [];
  let attempts = 0;
  const run = () => ({ code: ++attempts === 2 ? 0 : 1, output: failure });
  assert.equal(await runGradle(['--no-daemon', '-p', 'build-logic', 'test'], run, ms => delays.push(ms)), 0);
  assert.deepEqual(delays, [120_000]);
  assert.equal(await runGradle([':mxc:publishRelease'], run, assert.fail), 1);
  assert.equal(await runGradle([':mxc:prepareReleaseTag'], run, assert.fail), 1);
});

test('Central 429 switches only the next attempt to a fixed mirror without adding retries', async () => {
  const args = ['--no-daemon', ':mxc:verifyConsumer', '-PcandidateRepo=files with spaces'];
  const script = fileURLToPath(new URL('./central-mirror.init.gradle.kts', import.meta.url));
  const mirror = 'https://maven-central.storage-download.googleapis.com/maven2/';
  assert.ok(readFileSync(script, 'utf8').includes(mirror));
  const events = [];
  let attempts = 0;
  const code = await runGradle(args, actualArgs => {
    attempts++;
    assert.deepEqual(actualArgs, attempts === 2 ? ['--init-script', script, ...args] : args);
    events.push('run');
    if (attempts === 1) return { code: 1, output: mavenFailure };
    const missing = '* What went wrong:\nCould not find example:lib:1.0.\nSearched in the following locations:\n  - ' + mirror + 'example/lib/1.0/lib-1.0.pom';
    return { code: attempts === 2 ? 1 : 0, output: missing };
  }, ms => events.push(ms));
  assert.equal(code, 0);
  assert.deepEqual(events, ['run', 120_000, 'run', 120_000, 'run']);
});

test('ordinary download retries leave the Gradle repositories unchanged', async () => {
  const args = ['--no-daemon', '-p', 'build-logic', 'test'];
  for (const output of [mavenFailure.replace('429', '503'), mavenFailure.replace('repo.maven.apache.org', 'example.org')]) {
    let attempts = 0;
    const run = actualArgs => {
      assert.deepEqual(actualArgs, args);
      return { code: ++attempts === 2 ? 0 : 1, output };
    };
    assert.equal(await runGradle(args, run, ms => assert.equal(ms, 120_000)), 0);
    assert.equal(attempts, 2);
  }
});

test('keeps the final nonzero status and never retries publication or test failures', async () => {
  let attempts = 0;
  const failedDownload = () => ({ code: ++attempts, output: mavenFailure });
  assert.equal(await runGradle(['help'], failedDownload, () => {}), 3);
  assert.equal(attempts, 3);
  assert.equal(await runGradle([':mxc:publishRelease'], failedDownload, assert.fail), 4);
  const tagFailure = mavenFailure.replace(/A problem occurred configuring project ':build-logic'/,
    "Execution failed for task ':mxc:prepareReleaseTag'");
  assert.equal(await runGradle([':mxc:prepareReleaseTag'], () => ({ code: 1, output: tagFailure }), assert.fail), 1);
  assert.equal(await runGradle(['test'], () => ({ code: 7, output: 'There were failing tests.' }), assert.fail), 7);
});

test('workflows share download handling and submit the signed release exactly once', () => {
  const workflow = name => readFileSync(new URL('../workflows/' + name + '.yml', import.meta.url), 'utf8');
  const builds = ['ci', 'build', 'mxc', 'release'].map(workflow);
  for (const source of builds) {
    assert.match(source, /node .*gradle\.mjs.* --no-daemon/);
    assert.doesNotMatch(source, /uses: actions\/(?:download-artifact|setup-java)@/);
  }
  const commands = builds.join('\n').split('\n').filter(line => /gradlew|:publishRelease\b/.test(line));
  assert.equal(commands.length, 1);
  assert.match(commands[0], /\.\/gradlew --no-daemon :mxc:publishRelease\b/);
  for (const name of ['ci', 'release', 'release-tag', 'security']) {
    assert.match(workflow(name), /curl .*--retry 2 --retry-delay 120/);
  }
});

test('CI checks, product builds and retries take their JDK from the Gradle catalog', () => {
  const read = path => readFileSync(new URL(path, import.meta.url), 'utf8');
  const setup = read('../actions/setup-jdk/action.yml');
  for (const caller of [read('../workflows/ci.yml'), read('../workflows/signalr.yml'), read('../actions/mxc-tools/action.yml')]) {
    assert.ok(caller.includes('uses: ./.github/actions/setup-jdk'));
    assert.doesNotMatch(caller, /java-version:|graalvm-version:/);
  }
  assert.ok(setup.includes('gradle/libs.versions.toml'));
  const versions = Array.from(setup.matchAll(/^ +java-version: (.+)$/gm), match => match[1]);
  assert.deepEqual(versions, Array(6).fill('${{ steps.versions.outputs.java }}'));
});

test('SignalR warmup retries transient downloads while prepareRun and checkAll run directly without launcher retries', async () => {
  const script = fileURLToPath(new URL('./central-mirror.init.gradle.kts', import.meta.url));
  const args = ['--no-daemon', ':signalr-lab:warmInputs'];
  let attempts = 0;
  const delays = [];
  const code = await runGradle(args, actualArgs => {
    attempts++;
    assert.deepEqual(actualArgs, attempts === 2 ? ['--init-script', script, ...args] : args);
    return attempts === 1 ? { code: 1, output: mavenFailure } : { code: 0, output: '' };
  }, ms => delays.push(ms));
  assert.equal(code, 0);
  assert.deepEqual(delays, [120_000]);
  assert.equal(
    await runGradle(['--no-daemon', ':signalr:publishMavenPublicationToQualificationRepository'], () => ({ code: 1, output: mavenFailure }), assert.fail),
    1,
  );

  const signalr = readFileSync(new URL('../workflows/signalr.yml', import.meta.url), 'utf8');
  assert.match(signalr, /node "\$GITHUB_WORKSPACE\/\.github\/ci\/gradle\.mjs" --no-daemon --no-build-cache --rerun-tasks :signalr:checkAll/);
  assert.match(signalr, /node "\$GITHUB_WORKSPACE\/\.github\/ci\/gradle\.mjs" --no-daemon --no-build-cache --rerun-tasks :signalr-spring:checkAll/);
  assert.match(signalr, /node "\$GITHUB_WORKSPACE\/\.github\/ci\/gradle\.mjs" --no-daemon :signalr-lab:warmInputs/);
  assert.match(signalr, /\.\/gradlew --no-daemon --offline :signalr-lab:prepareRun "-PsrRun=\$RUN" --no-build-cache --rerun-tasks/);
  assert.match(signalr, /\.\/gradlew --no-daemon :signalr-lab:checkAll "-PsrRun=\$RUN" --parallel --continue --no-build-cache --rerun-tasks/);
  assert.doesNotMatch(signalr, /gradle\.mjs[^\n]*:signalr-lab:(?:prepareRun|checkAll)/);
  assert.doesNotMatch(signalr, /uses: actions\/(?:download-artifact|setup-java)@/);
  assert.match(signalr, /curl .*--retry 2 --retry-delay 120/);
});

test('SignalR offline prepareRun temporarily registers the Google Central mirror only when offline and cleans up before checkAll', () => {
  const signalr = readFileSync(new URL('../workflows/signalr.yml', import.meta.url), 'utf8');
  const gradleJs = readFileSync(new URL('./gradle.mjs', import.meta.url), 'utf8');
  const step = signalr.split('name: Seal immutable candidate and run qualification readers')[1].split('\n  signalr-gate:')[0];
  const mirror = 'https://maven-central.storage-download.googleapis.com/maven2/';

  assert.match(step, /init_dir="\$\{GRADLE_USER_HOME:-\$HOME\/\.gradle\}\/init\.d"/);
  assert.match(step, /init_script="\$init_dir\/central-mirror-offline\.init\.gradle\.kts"/);
  assert.match(step, /trap cleanup EXIT/);
  assert.match(step, /if \(gradle\.startParameter\.isOffline\)/);
  assert.ok(step.includes(mirror));
  assert.match(step, /excludeGroupAndSubgroups\("org\.gradle\.toolchains"\)/);
  assert.match(step, /excludeModule\("org\.gradle\.kotlin\.kotlin-dsl", "org\.gradle\.kotlin\.kotlin-dsl\.gradle\.plugin"\)/);
  assert.match(step, /excludeModule\("org\.gradle\.kotlin", "gradle-kotlin-dsl-plugins"\)/);
  assert.match(step, /beforeSettings \{[\s\S]*pluginManagement\.repositories\.maven \{[\s\S]*dependencyResolutionManagement\.repositories\.maven \{/);
  assert.match(step, /beforeProject \{[\s\S]*afterEvaluate \{[\s\S]*if \(repositories\.isNotEmpty\(\)\) \{[\s\S]*repositories\.maven \{/);

  const writePos = step.indexOf('cat > "$init_script"');
  const preparePos = step.indexOf('./gradlew --no-daemon --offline :signalr-lab:prepareRun');
  const removePos = step.indexOf('rm -f "$init_script"', preparePos);
  const checkAllPos = step.indexOf('./gradlew --no-daemon :signalr-lab:checkAll');
  assert.ok(writePos > 0 && writePos < preparePos, 'init script must be created before offline prepareRun');
  assert.ok(removePos > preparePos && removePos < checkAllPos, 'init script must be removed before checkAll');
  assert.doesNotMatch(gradleJs, /central-mirror-offline/);
});

test('uses the caller checkout, forwards arguments, and preserves stdout and stderr', () => {
  const checkout = mkdtempSync(join(tmpdir(), 'gradle worktree '));
  const windows = process.platform === 'win32';
  const argument = '-PcandidateRepo=windows path & echo SHOULD_NOT_RUN!';
  const batch = '@echo off\r\necho "%~1"\r\n>&2 echo wrapper-error\r\nexit /b 17\r\n';
  const shell = '#!/bin/sh\nprintf \'\"%s\"\\n\' "$1"\nprintf \'wrapper-error\\n\' >&2\nexit 17\n';
  try {
    writeFileSync(join(checkout, windows ? 'gradlew.bat' : 'gradlew'), windows ? batch : shell, { mode: 0o755 });
    const result = spawnSync(process.execPath, [fileURLToPath(new URL('./gradle.mjs', import.meta.url)), argument], {
      cwd: checkout,
      encoding: 'utf8',
    });
    assert.equal(result.status, 17, result.stderr);
    assert.equal(result.stdout.trim(), '"' + argument + '"');
    assert.equal(result.stderr.trim(), 'wrapper-error');
  } finally {
    rmSync(checkout, { recursive: true });
  }
});
