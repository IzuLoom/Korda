// Only exact, leading bracket groups select work. The summary is never executed.
import { appendFileSync, readFileSync } from 'node:fs';

export const scopes = JSON.parse(readFileSync(new URL('./scopes.json', import.meta.url)));

export function select(title) {
  const match = /^((?:\[[a-z][a-z0-9-]*\])+)[ ]+([^\s\[].*)$/u.exec(title);
  if (!match || /[\r\n]/u.test(title)) {
    throw new Error('Use [scope] Summary or [scope][scope] Summary. See CONTRIBUTING.md.');
  }
  const keys = match[1].slice(1, -1).split('][');
  const result = { ci: false, doc: false, foundation: false, schema: false, rehearsal: false };
  const entries = keys.flatMap(key => {
    if (!Object.hasOwn(scopes, key)) throw new Error('Unknown PR scope [' + key + ']. See CONTRIBUTING.md.');
    return Array.isArray(scopes[key]) ? scopes[key] : [key];
  });
  const selected = new Set(entries);
  // Run each registered suite once, in catalog order, independent of title order.
  const suites = Object.entries(scopes).filter(([name]) => selected.has(name)).map(([, spec]) => spec);
  for (const key of Object.keys(result)) result[key] = suites.some(suite => suite[key] === true);
  for (const host of ['linux', 'macWindows']) {
    result[host] = [...new Set(suites.flatMap(suite => suite[host] ?? []))].join(' ');
  }
  result.mxc = Boolean(result.foundation || result.schema || result.linux || result.macWindows);
  return result;
}

if (process.argv[2] === '--actions') {
  const selected = select(process.env.PR_TITLE ?? '');
  const json = JSON.stringify(selected);
  appendFileSync(process.env.GITHUB_OUTPUT, 'selected=' + json + '\n');
  appendFileSync(process.env.GITHUB_STEP_SUMMARY, '### Selected checks\n\n    ' + json + '\n');
  console.log(selected);
}
