// Check local Markdown destinations in the tracked documentation.
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

const files = execFileSync('git', ['ls-files', '-z', '--', '*.md'], {encoding: 'utf8'}).split('\0').filter(Boolean);
let checked = 0;
for (const path of files) {
  const markdown = readFileSync(path, 'utf8').replace(/^```[^]*?^```/gm, '');
  for (const [, link] of markdown.matchAll(/\]\(([^\s)#?]+)[^)]*\)/g)) {
    if (/^[a-z]+:/i.test(link)) continue;
    checked++;
    if (!existsSync(resolve(dirname(path), decodeURIComponent(link)))) {
      console.error(path + ' links to missing ' + link);
      process.exitCode = 1;
    }
  }
}
if (!files.includes('README.md') || !files.includes('AGENTS.md')) {
  throw new Error('The repository README and contributor instructions must be tracked.');
}
console.log('Checked %d relative links across %d Markdown files.', checked, files.length);
