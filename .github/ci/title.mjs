// Only exact, leading bracket groups select work. The summary is never executed.
import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';
import { runGradle } from './gradle.mjs';

export const scopes = JSON.parse(readFileSync(new URL('./scopes.json', import.meta.url)));

const hosts = [
  { runner: 'ubuntu-26.04', group: 'linux' },
  { runner: 'macos-15', group: 'macWindows' },
  { runner: 'windows-2025', group: 'macWindows' },
];
const linuxBackendTasks = new Set([
  'checkHost', 'jvmTest', 'integrationTest', 'checkAot', 'checkCompatibility', 'checkExamples',
]);
const jdkOnlyTasks = new Set(['checkNative', 'checkAbi']);

/** Independent performance jobs use the same Gradle task on each selected host. */
const runsPerformance = plan => plan.performanceLinux || plan.performanceMacOS || plan.performanceWindows;

/** Empty legacy selection used when a PR selects only headless library scopes. */
function emptyLegacySelection() {
  return {
    ci: false, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
    linux: { tasks: '' }, other: [], mxc: false,
  };
}

export function select(title) {
  const match = /^((?:\[[a-z][a-z0-9-]*\])+)[ ]+([^\s\[].*)$/u.exec(title);
  if (!match || /[\r\n]/u.test(title)) {
    throw new Error('Use [scope] Summary or [scope][scope] Summary. See .github/ci/scopes.json.');
  }
  const keys = match[1].slice(1, -1).split('][');
  const result = {
    ci: false, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
  };
  const entries = keys.flatMap(key => {
    if (!Object.hasOwn(scopes, key)) throw new Error('Unknown PR scope [' + key + ']. See .github/ci/scopes.json.');
    return Array.isArray(scopes[key]) ? scopes[key] : [key];
  });
  const selected = new Set(entries);
  // Run each registered suite once, in catalog order, independent of title order.
  const suites = Object.entries(scopes).filter(([name]) => selected.has(name)).map(([, spec]) => spec);
  for (const key of Object.keys(result)) result[key] = suites.some(suite => suite[key] === true);
  const matrix = hosts.flatMap(({ runner, group }) => {
    const explicit = [...new Set(suites.flatMap(suite => [
      ...(suite.allHosts ?? []),
      ...(suite[group] ?? []),
    ]))];
    // The aggregate Gradle task already includes the individual product suites.
    const tasks = explicit.includes('checkHost') ? ['checkHost'] : explicit;
    if (!tasks.length) return [];
    return [{
      runner,
      tasks: tasks.map(task => ':mxc:' + task).join(' '),
      nativeImage: tasks.some(task => !jdkOnlyTasks.has(task)),
      linuxBackends: group === 'linux' && tasks.some(task => linuxBackendTasks.has(task)),
    }];
  });
  result.linux = matrix.find(host => host.runner === 'ubuntu-26.04') ?? { tasks: '' };
  result.other = matrix.filter(host => host.runner !== 'ubuntu-26.04');
  result.mxc = matrix.length !== 0 || runsPerformance(result);
  return result;
}

/** Resolve the exact base and head SHAs for PR, merged PR, or merge_group events. */
function resolveEventRefs() {
  const eventName = process.env.EVENT_NAME || 'pull_request';
  const merged = process.env.MERGED === 'true';
  if (eventName === 'merge_group') {
    return { eventKind: 'merge_group', base: '', head: 'HEAD' };
  }
  const head = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
  const base = process.env.BASE_SHA || execFileSync('git', ['rev-parse', 'HEAD^'], { encoding: 'utf8' }).trim();
  return { eventKind: merged ? 'merged' : 'pull_request', base, head };
}

/** Delegate library scope routing, path attribution and matrix expansion to Kotlin via argv (never shell). */
async function selectWithLibraries(title) {
  const buildCode = await runGradle(['--no-daemon', '-q', '-p', '.github/ci', 'writeClasspath']);
  if (buildCode !== 0) {
    throw new Error('Failed to build .github/ci Kotlin selector (exit ' + buildCode + ')');
  }
  const classpath = readFileSync('.github/ci/build/runtime-classpath.txt', 'utf8').trim();
  const { eventKind, base, head } = resolveEventRefs();
  const javaBin = process.env.JAVA_HOME
    ? process.env.JAVA_HOME + (process.platform === 'win32' ? '\\bin\\java.exe' : '/bin/java')
    : 'java';
  const raw = execFileSync(
    javaBin,
    [
      '-cp', classpath, 'korda.ci.LibraryCiKt',
      '--select',
      '--repo', process.cwd(),
      '--event', eventKind,
      '--base', base,
      '--head', head,
      '--title', title,
    ],
    { encoding: 'utf8' },
  );
  const libraries = JSON.parse(raw.trim());
  const legacy = libraries.legacyTitle ? select(libraries.legacyTitle) : emptyLegacySelection();
  const hasAny = libraries.active || legacy.ci || legacy.doc || legacy.build || legacy.rehearsal || legacy.mxc;
  if (!hasAny) {
    throw new Error('PR title selected zero CI jobs.');
  }
  return { selected: legacy, libraries };
}

if (process.argv[2] === '--check-tasks') {
  const taskReport = readFileSync(process.argv[3], 'utf8');
  const listed = new Set([...taskReport.matchAll(/^([a-zA-Z0-9]+)(?: - .*|\r?)$/gm)].map(match => match[1]));
  for (const scope of Object.keys(scopes)) {
    const selected = select('[' + scope + '] Validate the catalog');
    const tasks = [selected.linux, ...selected.other].flatMap(host => host.tasks.split(' ').filter(Boolean));
    if (runsPerformance(selected)) tasks.push(':mxc:performanceTest');
    if (selected.performanceLinux) tasks.push(':mxc:stageMaven');
    for (const task of tasks) {
      if (!listed.has(task.split(':').at(-1))) {
        throw new Error('Scope [' + scope + '] selects a task missing from Gradle: ' + task);
      }
    }
  }
} else if (process.argv[2] === '--actions') {
  const { selected, libraries } = await selectWithLibraries(process.env.PR_TITLE ?? '');
  const selectedJson = JSON.stringify(selected);
  const librariesJson = JSON.stringify(libraries);
  appendFileSync(process.env.GITHUB_OUTPUT, 'selected=' + selectedJson + '\n');
  appendFileSync(process.env.GITHUB_OUTPUT, 'libraries=' + librariesJson + '\n');
  appendFileSync(
    process.env.GITHUB_STEP_SUMMARY,
    '### Selected checks\n\n    ' + selectedJson + '\n\n### Selected headless libraries\n\n    ' + librariesJson + '\n',
  );
  console.log({ selected, libraries });
}
