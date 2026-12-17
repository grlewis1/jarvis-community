// Fake DSH used only by runners/tests/runner.test.mjs.
//
// It mimics the small part of `dsh --profile headless` the runner relies on:
//   - the task is read from stdin (the runner passes `-` and a prompt file),
//   - stdout receives the final answer; stderr receives diagnostic/progress lines,
//   - exit 0 means completed, non-zero means failed,
//   - a long run can be cancelled/killed before it finishes.
// It never starts a model, a network client or the real DSH.

import fs from 'node:fs';

const mode = String(process.env.FAKE_DSH_MODE || 'success');
const marker = String(process.env.FAKE_DSH_MARKER || '');
const prompt = fs.readFileSync(0, 'utf8');
const args = process.argv.slice(2);

if (marker) {
  fs.writeFileSync(`${marker}.args.json`, JSON.stringify(args), 'utf8');
  fs.writeFileSync(`${marker}.stdin.txt`, prompt, 'utf8');
  fs.writeFileSync(`${marker}.cwd.txt`, process.cwd(), 'utf8');
  fs.writeFileSync(`${marker}.env.json`, JSON.stringify({
    runnerTokenPresent: Boolean(process.env.JARVIS_RUNNER_TOKEN),
    hubTokenPresent: Boolean(process.env.JARVIS_HUB_TOKEN),
    hubUrlPresent: Boolean(process.env.JARVIS_HUB_URL),
  }), 'utf8');
}

const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms); });

if (mode === 'success') {
  fs.writeSync(2, 'dsh: reasoning: working on it\n');
  await sleep(1500);
  fs.writeSync(1, 'Fake DSH final answer.\n');
  process.exitCode = 0;
} else if (mode === 'quick') {
  fs.writeSync(1, 'Fake DSH quick answer.\n');
  process.exitCode = 0;
} else if (mode === 'fail') {
  fs.writeSync(2, 'dsh: test failure detail\n');
  process.exitCode = 7;
} else if (mode === 'sleep') {
  fs.writeSync(2, 'dsh: stuck working\n');
  await sleep(1800);
  if (marker) fs.writeFileSync(`${marker}.finished`, 'this should not exist if the runner killed the child\n', 'utf8');
  fs.writeSync(1, 'Fake DSH late answer.\n');
  process.exitCode = 0;
} else {
  fs.writeSync(2, `fake-dsh: unknown FAKE_DSH_MODE ${mode}\n`);
  process.exitCode = 64;
}
