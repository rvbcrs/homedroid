'use strict';
// A stop that SIGKILLs proot must take its tracees with it. Uptime Kuma's dumb-init starts the app
// in its own session, outside the process group the Supervisor kills, so before this patch the app
// lived on untraced with PPID 1. The behaviour itself was checked on an emulator; these checks
// keep its two halves together: the proot patch, and the --kill-on-exit flag that enables it.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const ROOT = path.join(__dirname, '..');
const PATCH = path.join(ROOT, 'native', 'patches', 'proot-ptrace-exitkill.patch');
const ALPINE = path.join(ROOT, 'app', 'src', 'main', 'java', 'dev', 'homedroid', 'Alpine.kt');

const added = () => fs.readFileSync(PATCH, 'utf8').split('\n').filter((l) => l.startsWith('+') && !l.startsWith('+++'));

test('proot sets PTRACE_O_EXITKILL with --kill-on-exit, and retries without it', () => {
  const code = added().join('\n');
  assert.match(code, /if \(tracee->killall_on_exit\) \{\n\+\s*status = ptrace\(PTRACE_SETOPTIONS, tracee->pid, NULL, options \| PTRACE_O_EXITKILL\);/);
  assert.match(code, /return ptrace\(PTRACE_SETOPTIONS, tracee->pid, NULL, options\);/);
  // Both option sets (with and without seccomp) go through the helper.
  assert.equal(added().filter((l) => /status = set_ptrace_options\(tracee,/.test(l)).length, 2);
  assert.match(code, /define PTRACE_O_EXITKILL\s+0x00100000/);
});

test('every proot that Homedroid starts passes --kill-on-exit', () => {
  const src = fs.readFileSync(ALPINE, 'utf8');
  assert.match(src, /add\(paths\.exe\("proot"\)\)\n\s*addAll\(listOf\("-0", "--link2symlink", "--kill-on-exit",/);
  const launches = fs.readdirSync(path.dirname(ALPINE))
    .filter((f) => f.endsWith('.kt'))
    .filter((f) => fs.readFileSync(path.join(path.dirname(ALPINE), f), 'utf8').includes('exe("proot")'));
  assert.deepEqual(launches, ['Alpine.kt']);
});
