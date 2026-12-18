// Only exact, leading bracket groups select work. The summary is never executed.
import { appendFileSync, readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

export const scopes = JSON.parse(readFileSync(new URL('./scopes.json', import.meta.url)));

export const plannedSignalrScopes = {
  signalr: { srCore: true },
  'signalr-spring': { srCore: true, srSpring: true },
  'signalr-lab': { srLab: true },
  'signalr-all': { srCore: true, srSpring: true, srLab: true },
};

export const plannedSignalrTasks = {
  signalr: ['test', 'javadoc', 'checkMethodDocs', 'verifyBytecode', 'checkAll'],
  'signalr-spring': ['test', 'javadoc', 'checkMethodDocs', 'verifyBytecode', 'checkAll'],
  'signalr-lab': [
    'warmInputs', 'prepareRun', 'verifyVectors', 'protocolTest', 'hostTest',
    'interopTest', 'tsInteropTest', 'packageTest', 'stressTest', 'nativeTest',
    'verifyRun', 'checkAll',
  ],
};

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

/** Parse task names from a plain-console Gradle `tasks --all` report. */
function parseTaskNames(reportPath) {
  const report = readFileSync(reportPath, 'utf8');
  return new Set([...report.matchAll(/^([a-zA-Z0-9]+)(?: - .*|\r?)$/gm)].map(match => match[1]));
}

export function select(title, catalog = scopes) {
  const match = /^((?:\[[a-z][a-z0-9-]*\])+)[ ]+([^\s\[].*)$/u.exec(title);
  if (!match || /[\r\n]/u.test(title)) {
    throw new Error('Use [scope] Summary or [scope][scope] Summary. See .github/ci/scopes.json.');
  }
  const keys = match[1].slice(1, -1).split('][');
  const result = {
    ci: false, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
    srCore: false, srSpring: false, srLab: false,
  };
  const entries = keys.flatMap(key => {
    if (!Object.hasOwn(catalog, key)) throw new Error('Unknown PR scope [' + key + ']. See .github/ci/scopes.json.');
    return Array.isArray(catalog[key]) ? catalog[key] : [key];
  });
  const selected = new Set(entries);
  // Run each registered suite once, in catalog order, independent of title order.
  const suites = Object.entries(catalog).filter(([name]) => selected.has(name)).map(([, spec]) => spec);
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

/** Validate active catalog tasks and SignalR module tasks against separate Gradle task reports. */
export function checkTasks(reportPaths, catalog = scopes) {
  if (!reportPaths.length) {
    throw new Error('Usage: title.mjs --check-tasks <mxc-tasks> [<signalr-tasks> <signalr-spring-tasks> <signalr-lab-tasks>]');
  }
  const [mxcReport, signalrReport, signalrSpringReport, signalrLabReport] = reportPaths;
  const listedMxc = parseTaskNames(mxcReport);
  let usesSignalr = false;

  for (const scope of Object.keys(catalog)) {
    const selected = select('[' + scope + '] Validate the catalog', catalog);
    const tasks = [selected.linux, ...selected.other].flatMap(host => host.tasks.split(' ').filter(Boolean));
    if (runsPerformance(selected)) tasks.push(':mxc:performanceTest');
    if (selected.performanceLinux) tasks.push(':mxc:stageMaven');
    for (const task of tasks) {
      if (!listedMxc.has(task.split(':').at(-1))) {
        throw new Error('Scope [' + scope + '] selects a task missing from Gradle: ' + task);
      }
    }
    if (selected.srCore || selected.srSpring || selected.srLab) usesSignalr = true;
  }

  const hasSignalrReports = reportPaths.length > 1;
  if (usesSignalr && reportPaths.length !== 4) {
    throw new Error('Active SignalR scopes require separate task reports for :signalr, :signalr-spring, and :signalr-lab.');
  }
  if (!hasSignalrReports) return;
  if (reportPaths.length !== 4) {
    throw new Error('Expected 1 or 4 module task reports: <mxc> [<signalr> <signalr-spring> <signalr-lab>].');
  }

  const signalrListed = {
    signalr: parseTaskNames(signalrReport),
    'signalr-spring': parseTaskNames(signalrSpringReport),
    'signalr-lab': parseTaskNames(signalrLabReport),
  };

  for (const [project, requiredTasks] of Object.entries(plannedSignalrTasks)) {
    const listed = signalrListed[project];
    for (const task of requiredTasks) {
      if (!listed.has(task)) {
        throw new Error('SignalR task missing from Gradle module report: :' + project + ':' + task);
      }
    }
  }

  const plannedCatalog = { ...catalog, ...plannedSignalrScopes };
  for (const scope of Object.keys(plannedSignalrScopes)) {
    const selected = select('[' + scope + '] Validate SignalR catalog', plannedCatalog);
    const required = [];
    if (selected.srCore) required.push(['signalr', 'checkAll']);
    if (selected.srSpring) required.push(['signalr-spring', 'checkAll']);
    if (selected.srLab) required.push(['signalr-lab', 'warmInputs'], ['signalr-lab', 'prepareRun'], ['signalr-lab', 'checkAll']);
    for (const [project, task] of required) {
      if (!signalrListed[project].has(task)) {
        throw new Error('Scope [' + scope + '] selects a task missing from Gradle: :' + project + ':' + task);
      }
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv[2] === '--check-tasks') {
    checkTasks(process.argv.slice(3));
  } else if (process.argv[2] === '--actions') {
    const selected = select(process.env.PR_TITLE ?? '');
    const json = JSON.stringify(selected);
    appendFileSync(process.env.GITHUB_OUTPUT, 'selected=' + json + '\n');
    appendFileSync(process.env.GITHUB_STEP_SUMMARY, '### Selected checks\n\n    ' + json + '\n');
    console.log(selected);
  }
}
