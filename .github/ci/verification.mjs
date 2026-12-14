import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';

/** Return the prior run ID only when the latest checks prove this edit changes no CI input. */
export function previousVerification(event, revision, number, api) {
  const pr = event.pull_request;
  if (event.action !== 'edited' || pr?.state !== 'open' || event.changes?.title || event.changes?.base) return;
  const { workflow_runs: runs } = api(
    'actions/workflows/ci.yml/runs?event=pull_request&head_sha=' + pr.head.sha + '&per_page=100');
  // Never search past a failed, cancelled or unidentifiable run for an older green result.
  const prior = runs.filter(run => run.run_number < number).sort((a, b) => b.run_number - a.run_number)[0];
  if (!prior || prior.status !== 'completed' || prior.conclusion !== 'success' ||
      prior.display_title !== pr.title || prior.head_sha !== pr.head.sha ||
      !Number.isSafeInteger(prior.id) || prior.id <= 0) return;
  if (!prior.pull_requests?.some(p => p.number === pr.number && p.head.ref === pr.head.ref &&
      p.head.sha === pr.head.sha && p.base.ref === pr.base.ref && p.base.sha === pr.base.sha)) return;

  const { jobs } = api('actions/runs/' + prior.id + '/jobs?filter=latest&per_page=100');
  const gates = jobs.filter(job => job.name === 'CI / Verification');
  if (gates.length !== 1 || gates[0].conclusion !== 'success') return;
  const scopes = jobs.find(job => job.name === 'Read PR scopes' && job.conclusion === 'success');
  if (scopes?.steps?.some(step => step.name === 'Validate scopes for ' + revision &&
      step.conclusion === 'success')) return prior.id;
}

/** Read Actions metadata using the job's read-only token and a bounded request time. */
function actionsApi(path) {
  return JSON.parse(execFileSync('gh', ['api', 'repos/' + process.env.GITHUB_REPOSITORY + '/' + path],
    { encoding: 'utf8', timeout: 15000, maxBuffer: 8 * 1024 * 1024 }));
}

if (process.argv[2] === '--previous') {
  const event = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8'));
  let verified;
  try {
    verified = previousVerification(event, process.env.GITHUB_SHA, Number(process.env.GITHUB_RUN_NUMBER), actionsApi);
  } catch {
    console.warn('Cannot read prior checks. Running the selected checks again.');
  }
  if (verified) appendFileSync(process.env.GITHUB_OUTPUT, 'verified=' + verified + '\n');
}
