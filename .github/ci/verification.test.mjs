import assert from 'node:assert/strict';
import { test } from 'node:test';
import { previousVerification } from './verification.mjs';

const pr = {
  state: 'open', number: 7, title: '[ci] Test workflows',
  head: { ref: 'feature', sha: 'head' }, base: { ref: 'main', sha: 'base' },
};
const edit = { action: 'edited', changes: { body: {} }, pull_request: pr };
const prior = {
  id: 50, run_number: 5, status: 'completed', conclusion: 'success',
  head_sha: pr.head.sha, display_title: pr.title, pull_requests: [pr],
};
const scopes = {
  name: 'Read PR scopes', conclusion: 'success',
  steps: [{ name: 'Validate scopes for merge', conclusion: 'success' }],
};
const gate = { name: 'CI / Verification', conclusion: 'success' };

/** Include the current run and an older green run to catch lookups that skip a newer failure. */
function history(run = prior, jobs = [scopes, gate]) {
  return path => {
    if (path === 'actions/workflows/ci.yml/runs?event=pull_request&head_sha=head&per_page=100') {
      return { workflow_runs: [{ ...prior, id: 40, run_number: 4 }, { ...prior, id: 60, run_number: 6 }, run] };
    }
    assert.equal(path, 'actions/runs/50/jobs?filter=latest&per_page=100');
    return { jobs };
  };
}

test('only a description edit can reuse matching checks', () => {
  assert.equal(previousVerification(edit, 'merge', 6, history()), 50);
  for (const action of ['opened', 'synchronize', 'reopened', 'closed']) {
    assert.equal(previousVerification({ ...edit, action }, 'merge', 6, assert.fail), undefined);
  }
  for (const changes of [{ title: {} }, { base: {} }, { body: {}, title: {} }]) {
    assert.equal(previousVerification({ ...edit, changes }, 'merge', 6, assert.fail), undefined);
  }
});

test('a failed, incomplete, unrelated or stale run forces fresh checks', () => {
  for (const change of [
    { conclusion: 'failure' }, { conclusion: 'cancelled' }, { status: 'in_progress' },
    { display_title: '[doc] Different scope' }, { head_sha: 'other' }, { pull_requests: [] },
    { pull_requests: [{ ...pr, number: 8 }] }, { pull_requests: [{ ...pr, head: { ...pr.head, ref: 'other' } }] },
    { pull_requests: [{ ...pr, base: { ...pr.base, sha: 'old' } }] },
    { pull_requests: [{ ...pr, base: { ...pr.base, ref: 'other' } }] },
  ]) {
    assert.equal(previousVerification(edit, 'merge', 6, history({ ...prior, ...change })), undefined);
  }
  assert.equal(previousVerification(edit, 'new-merge', 6, history()), undefined);
  assert.equal(previousVerification(edit, 'merge', 6, () => ({ workflow_runs: [] })), undefined);
});

test('a green workflow with a missing, renamed or skipped gate cannot satisfy verification', () => {
  for (const jobs of [
    [], [scopes], [gate], [scopes, gate, gate], [scopes, { ...gate, name: 'Ignored PR event' }],
    [scopes, { ...gate, conclusion: 'skipped' }], [scopes, { ...gate, conclusion: 'failure' }],
    [{ ...scopes, conclusion: 'skipped' }, gate], [{ ...scopes, steps: [] }, gate],
  ]) {
    assert.equal(previousVerification(edit, 'merge', 6, history(prior, jobs)), undefined);
  }
});

test('SignalR title edits, closed PRs, merge_group events and different selections cannot reuse verification', () => {
  const srPr = {
    state: 'open', number: 19, title: '[signalr-all] Implement hub transport',
    head: { ref: 'task/SR-HTTP', sha: 'sr-head' }, base: { ref: 'SignalR', sha: 'sr-base' },
  };
  const srPrior = {
    id: 88, run_number: 12, status: 'completed', conclusion: 'success',
    head_sha: srPr.head.sha, display_title: srPr.title, pull_requests: [srPr],
  };
  const srEdit = { action: 'edited', changes: { body: {} }, pull_request: srPr };
  const srHistory = (run = srPrior) => path => {
    if (path === 'actions/workflows/ci.yml/runs?event=pull_request&head_sha=sr-head&per_page=100') {
      return { workflow_runs: [run] };
    }
    assert.equal(path, 'actions/runs/88/jobs?filter=latest&per_page=100');
    return { jobs: [scopes, gate] };
  };

  // Description-only edit on an open SignalR PR reuses exact matching verification.
  assert.equal(previousVerification(srEdit, 'merge', 13, srHistory()), 88);

  // Retitling from [signalr] to [signalr-all], base change, or different merge SHA forces fresh checks.
  assert.equal(previousVerification({ ...srEdit, changes: { title: { from: '[signalr] Implement hub transport' } } }, 'merge', 13, assert.fail), undefined);
  assert.equal(previousVerification({ ...srEdit, changes: { base: { ref: { from: 'main' } } } }, 'merge', 13, assert.fail), undefined);
  assert.equal(previousVerification(srEdit, 'merge', 13, srHistory({ ...srPrior, display_title: '[signalr] Implement hub transport' })), undefined);
  assert.equal(previousVerification(srEdit, 'different-merge-sha', 13, srHistory()), undefined);

  // Closed unmerged, closed merged, and merge_group events never reuse prior verification.
  assert.equal(previousVerification({ action: 'closed', pull_request: { ...srPr, state: 'closed', merged: false } }, 'merge', 13, assert.fail), undefined);
  assert.equal(previousVerification({ action: 'closed', pull_request: { ...srPr, state: 'closed', merged: true } }, 'merge-commit', 13, assert.fail), undefined);
  assert.equal(previousVerification({ action: 'checks_requested', merge_group: { head_sha: 'mg-sha' } }, 'mg-sha', 13, assert.fail), undefined);
});
