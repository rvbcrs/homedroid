'use strict';
// The setpriv shim Homedroid writes into pulled custom and compose images (Oci.writeShims): it
// uses the image's own setpriv when that works under proot, else strips the privilege options.
const assert = require('node:assert/strict');
const { execFileSync, spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const SHIM = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'setpriv-shim.sh');

const run = (file, args, env = process.env) => execFileSync('sh', [file, ...args], { encoding: 'utf8', env });

/** A temp folder holding the shim as `setpriv` and, when given, `setpriv.homedroid-real`. */
function image(real) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'homedroid-shim-'));
  const setpriv = path.join(dir, 'setpriv');
  fs.copyFileSync(SHIM, setpriv);
  fs.chmodSync(setpriv, 0o755);
  if (real != null) {
    fs.writeFileSync(`${setpriv}.homedroid-real`, real);
    fs.chmodSync(`${setpriv}.homedroid-real`, 0o755);
  }
  return { dir, setpriv };
}

test('the shim strips setpriv options and runs the command', () => {
  assert.equal(run(SHIM, ['--reuid=1000', '--regid', '1000', '--init-groups', '--inh-caps=-all', 'echo', 'hi']), 'hi\n');
});

test('the shim stops reading options at --', () => {
  assert.equal(run(SHIM, ['--reuid', '1000', '--', 'printf', 'x']), 'x');
});

test('the shim runs a command right after a flag without a value', () => {
  const out = run(SHIM, ['--clear-groups', 'env'], { ...process.env, HOMEDROID_SHIM_TEST: 'seen' });
  assert.match(out, /^HOMEDROID_SHIM_TEST=seen$/m);
});

test('the shim uses the image setpriv when it works under proot', () => {
  const { dir, setpriv } = image('#!/bin/sh\necho "real setpriv: $*"\n');
  try {
    assert.equal(run(setpriv, ['--reuid=valkey', '--regid=valkey', '--clear-groups', '--', 'echo', 'hi']),
      'real setpriv: --reuid=valkey --regid=valkey --clear-groups -- echo hi\n');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('the shim strips the options itself when the image setpriv fails the probe', () => {
  const { dir, setpriv } = image('#!/bin/sh\n[ "$1" = --reuid ] && [ "$2" = 0 ] && exit 1\necho "real setpriv: $*"\n');
  try {
    assert.equal(run(setpriv, ['--reuid', '1000', '--inh-caps=-all', 'echo', 'hi']), 'hi\n');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('the shim exits instead of spinning when an option lacks its value', () => {
  // dash stops on the failed `shift 2`; bash --posix and busybox ash return 1 without shifting.
  const shells = [['sh'], ...(fs.existsSync('/bin/bash') ? [['/bin/bash', '--posix']] : [])];
  for (const [shell, ...flags] of shells) {
    const r = spawnSync(shell, [...flags, SHIM, '--reuid'], { encoding: 'utf8', timeout: 3000 });
    assert.equal(r.error, undefined, `${shell} ${flags.join(' ')}: ${r.error && r.error.code}`);
    assert.notEqual(r.status, 0, `${shell} ${flags.join(' ')} exited 0`);
  }
});
