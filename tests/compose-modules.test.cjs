'use strict';
// Compose modules on the web dashboard: the Compose tab of the Add image dialog, its report, the card and
// their copy. Slices dashboard.html like tests/custom-modules.test.cjs. A small fake DOM rebuilds the
// form's fields from the HTML the dialog paints, so a value survives a repaint only when the markup carries it.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const root = path.join(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'app', 'src', 'main', 'assets', 'dashboard.html'), 'utf8');
const askStart = html.indexOf('// ---- Dialogs and menus');
const askEnd = html.indexOf('\nlet menuEl = null', askStart);
const modStart = html.indexOf('// ---- Modules');
const modEnd = html.indexOf('const findMod =', modStart);
assert.ok(askStart > 0 && askEnd > askStart && modStart > 0 && modEnd > modStart, 'Dialogs and Modules sections must keep their markers');
const script = `${html.slice(askStart, askEnd)}\n${html.slice(modStart, modEnd)}`;
const LOCALES = ['en', 'pt-BR', 'ar'];

const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
const unescape = s => s.replace(/&(amp|lt|gt|quot|#39);/g, (m, e) => ({amp: '&', lt: '<', gt: '>', quot: '"', '#39': "'"}[e]));
const attrs = s => Object.fromEntries([...s.matchAll(/([\w-]+)(?:="([^"]*)")?/g)].map(m => [m[1], m[2] === undefined ? '' : unescape(m[2])]));
const fill = (text, values) => text.replace(/\{(\w+)\}/g, (m, k) => (k in values ? String(values[k]) : m));

/** An element the dialog reads or pokes at; `hidden` follows its class list. */
function element(a = {}, extra = {}) {
  const classes = new Set((a.class || '').split(/\s+/).filter(Boolean));
  return {
    value: '', checked: false, disabled: 'disabled' in a, textContent: '', innerHTML: '', onclick: null, oninput: null, dataset: {},
    classList: {contains: c => classes.has(c), add: c => { classes.add(c); }, remove: c => { classes.delete(c); },
      toggle: (c, on = !classes.has(c)) => { if (on) classes.add(c); else classes.delete(c); }},
    get hidden() { return classes.has('hidden'); },
    focus() {}, scrollIntoView() {}, insertAdjacentHTML() {}, querySelector: () => null,
    ...extra,
  };
}

/** #modalForm: setting innerHTML builds its fields, buttons and boxes from the markup, as a browser would. */
function fakeForm() {
  const form = {_html: '', elements: {}, boxes: [], bySel: {}, onsubmit: null};
  const build = h => {
    const elements = {}, boxes = [], bySel = {};
    for (const m of h.matchAll(/<textarea([^>]*)>([\s\S]*?)<\/textarea>/g)) {
      // A browser drops one newline right after <textarea>.
      const a = attrs(m[1]), el = element(a, {value: unescape(m[2].replace(/^\n/, ''))});
      if (a.name) elements[a.name] = el;
      if ('data-compose-file' in a) { el.dataset.composeFile = a['data-compose-file']; boxes.push(el); }
    }
    for (const m of h.matchAll(/<input([^>]*)>/g)) {
      const a = attrs(m[1]);
      if (a.name) elements[a.name] = element(a, {value: a.value ?? '', checked: 'checked' in a});
    }
    for (const m of h.matchAll(/<select([^>]*)>([\s\S]*?)<\/select>/g)) {
      const a = attrs(m[1]), options = [...m[2].matchAll(/<option([^>]*)>([\s\S]*?)<\/option>/g)].map(o => ({...attrs(o[1]), text: unescape(o[2])}));
      if (a.name) elements[a.name] = element(a, {options, value: (options.find(o => 'selected' in o) || options[0] || {}).value ?? ''});
    }
    for (const m of h.matchAll(/<button([^>]*)>([\s\S]*?)<\/button>/g)) {
      const a = attrs(m[1]), el = element(a, {textContent: unescape(m[2].replace(/<[^>]+>/g, '')).trim()});
      for (const key of ['data-custom-primary', 'data-compose-check']) if (key in a) bySel[`[${key}]`] = el;
      if ('data-custom-tab' in a) bySel[`[data-custom-tab="${a['data-custom-tab']}"]`] = el;
    }
    for (const m of h.matchAll(/<(?:div|p)([^>]*)>/g)) {
      const a = attrs(m[1]);
      for (const key of ['data-custom-error', 'data-compose-stale']) if (key in a) bySel[`[${key}]`] = element(a);
    }
    Object.assign(form, {elements, boxes, bySel});
  };
  Object.defineProperty(form, 'innerHTML', {get: () => form._html, set: v => { form._html = v; build(v); }});
  form.replaceChildren = () => { form.innerHTML = ''; };
  form.querySelectorAll = sel => (sel === '[data-compose-file]' ? form.boxes : []);
  return form;
}

/** Runs the sliced script in a node:vm context and returns its bindings plus the recorded calls. */
function load(overrides = {}) {
  const calls = [], toasts = [], refreshes = [];
  const form = fakeForm();
  const dialogClasses = new Set();
  const dialog = {open: false, returnValue: '', onclose: null, showModal() { dialog.open = true; },
    classList: {add: c => dialogClasses.add(c), remove: c => dialogClasses.delete(c), toggle: (c, on) => (on ? dialogClasses.add(c) : dialogClasses.delete(c)), contains: c => dialogClasses.has(c)},
    close(rv) { dialog.open = false; if (rv !== undefined) dialog.returnValue = rv; dialog.onclose?.(); }};
  const ctx = vm.createContext({
    navigator: {language: overrides.language || 'en'}, narrowScreen: {matches: false},
    document: {createElement: () => element(), body: {append() {}}},
    GUIDES: {}, setHTML() {}, renderJob() {}, tailscaleInfo: () => '', node: null,
    $: sel => form.bySel[sel] ?? (sel === '#modal' ? dialog : sel === '#modalForm' ? form : element()),
    esc, icon: name => `<i-${name}/>`, badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`, hostFor: () => 'host',
    toast: (msg, bad = false) => toasts.push({msg, bad}),
    refresh: () => refreshes.push(true),
    api: async (p, options = {}) => {
      calls.push({path: p, options: JSON.parse(JSON.stringify(options))});
      if (overrides.api) return overrides.api(p, options);
      return {ok: true};
    },
  });
  vm.runInContext(`${script}\nmodules = {job: {running: false}};\nthis.__M = {customModuleCopy, customErrorText, customModuleDialog, modCard,
    composeLineText, composeCountText, composeReportHtml};`, ctx);
  return {...ctx.__M, calls, toasts, refreshes, form, dialog, dialogClasses};
}
const submit = form => form.onsubmit({preventDefault() {}, submitter: {value: 'ok'}});
const click = (form, sel) => form.bySel[sel].onclick();
const type = (el, value) => { el.value = value; el.oninput?.(); };
const refusal = (code, message, status = 422, extra = {}) => Object.assign(new Error(message), {code, status, data: {error: message, code, ...extra}});

const IMMICH = 'name: immich\nservices:\n  immich-server:\n    image: ghcr.io/immich-app/immich-server:release\n';
const ENV = 'UPLOAD_LOCATION=./library\n';
const digest = hex => `sha256:${hex.repeat(64 / hex.length)}`;
const SERVER_PIN = `ghcr.io/immich-app/immich-server@${digest('4f2a')}`;
const REDIS_PIN = `docker.io/valkey/valkey@${digest('b1')}`;
const PINS = {'ghcr.io/immich-app/immich-server:release': {digest: SERVER_PIN, follow: true}, 'docker.io/valkey/valkey:8': {digest: REDIS_PIN, follow: true}};
/** A report with every level: a refusal on a build-only service and on an env file line, a warning, notes. */
const REPORT = {
  ok: false, name: 'immich', size: '≈ 1.9 GB', files: ['.env', 'stack.env'],
  services: [
    {name: 'immich-server', image: 'ghcr.io/immich-app/immich-server:release', pinned: SERVER_PIN, size: '≈ 520 MB', adapted: false},
    {name: 'redis', image: 'docker.io/valkey/valkey:8', pinned: REDIS_PIN, size: '≈ 40 MB', adapted: true},
    {name: 'web', image: null, pinned: null, size: null, adapted: false},
  ],
  lines: [
    {level: 'refuse', code: 'build_only', line: 40, service: 'web', params: {}},
    {level: 'warn', code: 'port_replaced', line: 21, service: 'immich-server', params: {wanted: '2283', real: '21000', owner: 'low'}},
    {level: 'info', code: 'localtime_skipped', line: 19, service: 'immich-server', params: {}},
    {level: 'info', code: 'ignored_key', line: 52, service: null, params: {key: 'x-extra'}},
    {level: 'refuse', code: 'env_syntax', line: 3, service: null, params: {file: 'stack.env'}},
  ],
  ports: [{guest: 2283, real: 21000, wanted: 2283, published: true, loopback: false, service: 'immich-server'},
    {guest: 6379, real: 20000, wanted: null, published: false, loopback: true, service: 'redis'}],
  uiPort: 2283, pins: PINS,
};
const CLEAN = {...REPORT, ok: true, files: ['.env'], services: REPORT.services.slice(0, 2), lines: REPORT.lines.filter(l => l.level !== 'refuse')};
const REPORT_WITH_FILES = {...CLEAN, files: ['.env', 'stack.env']};
const STORED = {id: 'custom-immich', kind: 'compose', name: 'Immich', compose: IMMICH, files: {'.env': ENV, 'stack.env': 'A=1\n'}, uiPort: null};

/** Opens Add image, switches to Compose and types the compose file and .env. */
async function composeTab(t) {
  await t.customModuleDialog();
  click(t.form, '[data-custom-tab="compose"]');
  type(t.form.elements.compose, IMMICH);
  type(t.form.boxes.find(b => b.dataset.composeFile === '.env'), ENV);
}

test('tabs render and switch, and the Image tab keeps its flow', async () => {
  const t = load({api: p => (p === 'modules/custom/inspect' ? {image: 'a/b:1', name: 'B', port: 3001, volumes: [], warnings: [], size: '≈ 9 MB'} : {ok: true})});
  const en = t.customModuleCopy.en;
  await t.customModuleDialog();
  assert.match(t.form.innerHTML, /role="tablist"/);
  assert.match(t.form.innerHTML, /aria-selected="true" data-custom-tab="image"/);
  assert.match(t.form.innerHTML, /aria-selected="false" data-custom-tab="compose"/);
  assert.ok(t.form.elements.image && !t.form.elements.compose);
  assert.equal(t.form.bySel['[data-custom-primary]'].textContent, en.check);

  click(t.form, '[data-custom-tab="compose"]');
  assert.match(t.form.innerHTML, /aria-selected="true" data-custom-tab="compose"/);
  assert.ok(t.form.innerHTML.includes(esc(en.composeTitle)));
  assert.ok(t.form.elements.compose && !t.form.elements.image && !t.form.elements.modName);
  assert.deepEqual(t.form.boxes.map(b => b.dataset.composeFile), ['.env']);
  assert.equal(t.form.bySel['[data-compose-check]'].textContent, en.check);
  const primary = t.form.bySel['[data-custom-primary]'];
  assert.equal(primary.textContent, en.addInstall);
  assert.equal(primary.disabled, true, 'nothing to add before a check');
  assert.ok(t.dialogClasses.has('wide'));

  // What was typed survives a trip to the Image tab.
  type(t.form.elements.compose, IMMICH);
  click(t.form, '[data-custom-tab="image"]');
  assert.ok(t.form.elements.image && !t.form.elements.compose);
  assert.ok(!t.dialogClasses.has('wide'));
  click(t.form, '[data-custom-tab="compose"]');
  assert.equal(t.form.elements.compose.value, IMMICH);

  click(t.form, '[data-custom-tab="image"]');
  t.form.elements.image.value = ' a/b:1 ';
  await submit(t.form);
  assert.deepEqual(t.calls.map(c => [c.path, c.options.body]), [['modules/custom/inspect', {image: 'a/b:1'}]]);
  assert.match(t.form.innerHTML, /name="modName"/);
  assert.doesNotMatch(t.form.innerHTML, /role="tablist"/, 'the image form itself has no tabs');
});

test('Check renders every line level with its translated text and line number', async () => {
  for (const locale of LOCALES) {
    const t = load({language: locale, api: () => REPORT});
    const copy = t.customModuleCopy[locale];
    await composeTab(t);
    await click(t.form, '[data-compose-check]');
    const check = t.calls.at(-1);
    assert.equal(check.path, 'modules/custom/compose/check');
    assert.equal(check.options.method, 'POST');
    assert.deepEqual(check.options.body, {compose: IMMICH, files: {'.env': ENV}});
    const page = t.form.innerHTML;
    assert.match(page, new RegExp(`lang="${locale}" dir="${locale === 'ar' ? 'rtl' : 'ltr'}"`));
    for (const mark of ['✗', '⚠', 'ⓘ', '✓']) assert.ok(page.includes(mark), `${locale}: ${mark}`);
    const texts = [
      [copy.composeCodes.build_only, fill(copy.composeLine, {line: 40})],
      [fill(copy.composeCodes.port_replaced, {wanted: 2283, real: 21000, owner: copy.ownerLow}), fill(copy.composeLine, {line: 21})],
      [copy.composeCodes.localtime_skipped, fill(copy.composeLine, {line: 19})],
      [fill(copy.composeCodes.ignored_key, {key: 'x-extra'}), fill(copy.composeLine, {line: 52})],
      // An env file's line counts in that file.
      [copy.composeCodes.env_syntax, fill(copy.composeFileLine, {file: 'stack.env', line: 3})],
    ];
    for (const [text, at] of texts) {
      assert.ok(page.includes(esc(text)), `${locale}: ${text}`);
      assert.ok(page.includes(esc(at)), `${locale}: ${at}`);
    }
    assert.doesNotMatch(page.replace(/<textarea[\s\S]*?<\/textarea>/g, ''), /\{(wanted|real|owner|key|file|line|guest|service|digest|size)\}/, locale);
    // Grouped per service, with the whole file in its own group.
    for (const name of ['immich-server', 'redis', 'web']) assert.match(page, new RegExp(`data-compose-service="${name}"`));
    assert.ok(page.includes(esc(copy.composeProject)));
    assert.ok(page.indexOf(esc(copy.composeCodes.localtime_skipped)) > page.indexOf('data-compose-service="immich-server"'));
    assert.ok(page.indexOf(esc(copy.composeCodes.localtime_skipped)) < page.indexOf('data-compose-service="redis"'));
    assert.equal(page.split(esc(copy.composeAdapted)).length - 1, 1, `${locale}: only redis is adapted`);
    assert.ok(page.includes(esc(fill(copy.composePinned, {digest: 'sha256:4f2a4f2a4f2a…'}))), locale);
    assert.ok(page.includes('≈ 520 MB') && page.includes(esc(fill(copy.download, {size: '≈ 1.9 GB'}))), locale);
    assert.ok(page.includes(esc(fill(copy.composePublished, {guest: 2283, real: 21000}))), locale);
    assert.ok(page.includes(esc(copy.composeTrust)) && page.includes(esc(copy.composeNetwork)), locale);
    // Name, Open button over the published ports, the extra env file's box, and what was typed kept.
    assert.equal(t.form.elements.modName.value, 'immich');
    assert.equal(t.form.elements.uiPort.value, '2283');
    assert.deepEqual(t.form.elements.uiPort.options.map(o => [o.value, o.text]),
      [['', copy.composeOpenNone], ['2283', fill(copy.composeOpenOption, {guest: 2283, service: 'immich-server', real: 21000})]]);
    assert.ok(t.form.elements.uiPort.options[1].text.startsWith('2283 · immich-server'));
    assert.deepEqual(t.form.boxes.map(b => [b.dataset.composeFile, b.value]), [['.env', ENV], ['stack.env', '']]);
    assert.equal(t.form.elements.compose.value, IMMICH);
    assert.equal(t.form.bySel['[data-compose-stale]'].hidden, true);
  }
});

test('a refuse line disables Add; a change after the check needs a new one', async () => {
  let answer = REPORT;
  const t = load({api: p => (p === 'modules/custom/compose/check' ? answer : {ok: true})});
  await composeTab(t);
  await click(t.form, '[data-compose-check]');
  assert.equal(t.form.bySel['[data-custom-primary]'].disabled, true);
  await submit(t.form);
  assert.equal(t.calls.filter(c => c.path === 'modules/custom').length, 0);

  answer = CLEAN;
  await click(t.form, '[data-compose-check]');
  // The next check asks for the pins the user saw.
  assert.deepEqual(t.calls.at(-1).options.body, {compose: IMMICH, files: {'.env': ENV}, pins: PINS});
  const primary = t.form.bySel['[data-custom-primary]'];
  assert.equal(primary.disabled, false);

  type(t.form.elements.compose, IMMICH + '  web:\n    image: nginx:1.27\n');
  assert.equal(primary.disabled, true);
  assert.equal(t.form.bySel['[data-compose-stale]'].hidden, false);
  type(t.form.elements.compose, IMMICH);
  assert.equal(primary.disabled, false);
  assert.equal(t.form.bySel['[data-compose-stale]'].hidden, true);
  type(t.form.boxes[0], 'UPLOAD_LOCATION=/x\n');
  assert.equal(primary.disabled, true, 'an env file is part of the check too');
});

test('Add posts {kind: "compose", name, compose, files, pins, uiPort}', async () => {
  for (const [choice, uiPort] of [['', null], ['2283', 2283]]) {
    const t = load({api: p => (p === 'modules/custom/compose/check' ? REPORT_WITH_FILES : {ok: true, id: 'custom-myimmich'})});
    await composeTab(t);
    await click(t.form, '[data-compose-check]');
    t.form.elements.modName.value = ' My Immich ';
    t.form.elements.uiPort.value = choice;
    await submit(t.form);
    const create = t.calls.at(-1);
    assert.equal(create.path, 'modules/custom');
    assert.equal(create.options.method, 'POST');
    // An empty box is no file.
    assert.deepEqual(create.options.body, {kind: 'compose', name: 'My Immich', compose: IMMICH, files: {'.env': ENV}, pins: PINS, uiPort});
    assert.equal(t.dialog.open, false);
    assert.deepEqual(t.toasts, [{msg: fill(t.customModuleCopy.en.adding, {name: 'My Immich'}), bad: false}]);
    assert.equal(t.refreshes.length, 1);
  }
});
test('Add keeps the dialog open: the phone\'s refusal lines replace the report, other refusals keep Add ready', async () => {
  const lines = [{level: 'refuse', code: 'inspect_network', line: 4, service: 'immich-server', params: {}}];
  let createError = refusal('compose_refused', 'The compose file has problems', 422, {lines});
  const t = load({language: 'pt-BR', api: p => { if (p === 'modules/custom/compose/check') return CLEAN; throw createError; }});
  const pt = t.customModuleCopy['pt-BR'];
  await composeTab(t);
  await click(t.form, '[data-compose-check]');
  await submit(t.form);
  assert.ok(t.dialog.open);
  assert.ok(t.form.innerHTML.includes(esc(pt.composeCodes.inspect_network)));
  assert.ok(t.form.bySel['[data-custom-error]'].innerHTML.includes(esc(pt.errComposeRefused)));
  assert.equal(t.form.bySel['[data-custom-error]'].hidden, false);
  assert.equal(t.form.bySel['[data-custom-primary]'].disabled, true);
  assert.equal(t.form.elements.compose.value, IMMICH);

  createError = refusal('busy', 'Another install is running', 409);
  await click(t.form, '[data-compose-check]');
  await submit(t.form);
  assert.ok(t.dialog.open);
  assert.ok(t.form.bySel['[data-custom-error]'].innerHTML.includes(esc(pt.errBusy)));
  assert.equal(t.form.bySel['[data-custom-primary]'].disabled, false);
});

test('an env file named two ways gets one box, keeping its text', async () => {
  const t = load({api: (p, o) => (p === 'modules/custom/custom-immich' && o.method !== 'POST' ? {...STORED, files: {'./stack.env': 'A=1\n'}}
    : {...CLEAN, files: ['.env', 'stack.env']})});
  await t.customModuleDialog('custom-immich');
  assert.deepEqual(t.form.boxes.map(b => [b.dataset.composeFile, b.value]), [['.env', ''], ['./stack.env', 'A=1\n']]);
});

test('a failed Check shows the reason and keeps the texts', async () => {
  const t = load({language: 'ar', api: () => { throw refusal('too_big', 'Too big', 400); }});
  const ar = t.customModuleCopy.ar;
  await composeTab(t);
  await click(t.form, '[data-compose-check]');
  assert.ok(t.form.bySel['[data-custom-error]'].innerHTML.includes(esc(ar.errTooBig)));
  assert.equal(t.form.bySel['[data-compose-check]'].disabled, false);
  assert.equal(t.form.bySel['[data-compose-check]'].textContent, ar.check);
  assert.equal(t.form.bySel['[data-custom-primary]'].disabled, true);
  assert.equal(t.form.elements.compose.value, IMMICH);
});

test('Edit fetches, checks with the id, and posts to /api/modules/custom/<id>', async () => {
  for (const updating of [false, true]) {
    const t = load({api: (p, o) => (p === 'modules/custom/custom-immich' && o.method !== 'POST' ? STORED
      : p === 'modules/custom/compose/check' ? CLEAN : {ok: true, updating})});
    const en = t.customModuleCopy.en;
    await t.customModuleDialog('custom-immich');
    assert.deepEqual(t.calls.map(c => [c.path, c.options.method ?? 'GET']), [['modules/custom/custom-immich', 'GET'], ['modules/custom/compose/check', 'POST']]);
    assert.deepEqual(t.calls[1].options.body, {compose: IMMICH, files: STORED.files, id: 'custom-immich'});
    assert.ok(t.dialog.open);
    assert.doesNotMatch(t.form.innerHTML, /role="tablist"/);
    assert.ok(t.form.innerHTML.includes(esc(fill(en.editTitle, {name: 'Immich'}))));
    assert.deepEqual(t.form.boxes.map(b => [b.dataset.composeFile, b.value]), [['.env', ENV], ['stack.env', 'A=1\n']]);
    assert.equal(t.form.elements.modName.value, 'Immich');
    assert.equal(t.form.elements.uiPort.value, '', 'a module stored without an Open button keeps none');
    const primary = t.form.bySel['[data-custom-primary]'];
    assert.equal(primary.textContent, en.save);
    assert.equal(primary.disabled, false);
    await submit(t.form);
    const save = t.calls.at(-1);
    assert.equal(save.path, 'modules/custom/custom-immich');
    assert.equal(save.options.method, 'POST');
    assert.deepEqual(save.options.body, {kind: 'compose', name: 'Immich', compose: IMMICH, files: STORED.files, pins: PINS, uiPort: null});
    assert.equal(t.dialog.open, false);
    assert.equal(t.toasts.at(-1).msg, fill(updating ? en.updating : en.saved, {name: 'Immich'}));
  }
});

test('Edit of a module that is gone says so and opens nothing', async () => {
  const t = load({api: () => { throw refusal('not_found', 'No custom module custom-immich', 404); }});
  await t.customModuleDialog('custom-immich');
  assert.equal(t.dialog.open, false);
  assert.deepEqual(t.toasts, [{msg: t.customModuleCopy.en.errGone, bad: true}]);
});

test('a compose card shows the badge and "compose · N services" for 1, 2 and 4 services in each locale', () => {
  const expected = {
    en: {1: 'compose · 1 service', 2: 'compose · 2 services', 4: 'compose · 4 services'},
    'pt-BR': {1: 'compose · 1 serviço', 2: 'compose · 2 serviços', 4: 'compose · 4 serviços'},
    ar: {1: 'compose · خدمة واحدة', 2: 'compose · خدمتان', 4: 'compose · 4 خدمات'},
  };
  for (const locale of LOCALES) {
    const t = load({language: locale});
    for (const n of [1, 2, 4]) {
      const card = t.modCard({id: 'custom-immich', name: 'Immich', description: '', custom: true, compose: true, port: 21000, size: '≈ 1.9 GB',
        kind: 'app', installed: true, enabled: true, state: 'running', restarts: 0, services: Array.from({length: n}, (_, i) => `custom-immich-s${i}`)});
      assert.ok(card.includes(esc(expected[locale][n])), `${locale} ${n}: ${card}`);
      assert.equal(t.composeCountText(n, locale), expected[locale][n]);
      assert.ok(card.includes(esc(t.customModuleCopy[locale].badge)), locale);
      assert.match(card, /data-act="editCustomMod" data-id="custom-immich"/);
      assert.doesNotMatch(card, /undefined/);
    }
  }
});

test('the service count has every plural category of each locale', () => {
  const {customModuleCopy} = load();
  for (const locale of LOCALES) {
    const forms = customModuleCopy[locale].composeServices;
    const categories = new Intl.PluralRules(locale).resolvedOptions().pluralCategories;
    assert.deepEqual(Object.keys(forms).sort(), [...categories].sort(), locale);
    for (const [category, text] of Object.entries(forms)) {
      assert.deepEqual((text.match(/\{\w+\}/g) || []).filter(h => h !== '{count}'), [], `${locale}.${category}`);
      assert.doesNotMatch(text, /[٠-٩]/, `${locale}.${category}`);
    }
    assert.match(forms.other, /\{count\}/, locale);
  }
  assert.deepEqual(Object.keys(customModuleCopy.ar.composeServices).sort(), ['few', 'many', 'one', 'other', 'two', 'zero']);
});

test('codesParity: every ComposeCore.CODES code has text in en, pt-BR and ar, with identical key sets', () => {
  const kt = fs.readFileSync(path.join(root, 'app', 'src', 'main', 'java', 'dev', 'homedroid', 'ComposeCore.kt'), 'utf8');
  const literal = /val CODES: Set<String> = setOf\(([\s\S]*?)\n\s*\)/.exec(kt);
  assert.ok(literal, 'ComposeCore.CODES must stay one setOf(...) literal');
  assert.equal(literal[1].replace(/"[a-z_]+"|[\s,]/g, ''), '', 'CODES holds only string constants');
  const codes = [...literal[1].matchAll(/"([a-z_]+)"/g)].map(m => m[1]).sort();
  assert.ok(codes.length > 50 && codes.includes('port_replaced') && codes.includes('no_services'), String(codes.length));
  const {customModuleCopy} = load();
  for (const locale of LOCALES) assert.deepEqual(Object.keys(customModuleCopy[locale].composeCodes).sort(), codes, locale);
});

test('compose code texts keep the same placeholders in every language, from the report\'s params, with Western digits', () => {
  const {customModuleCopy} = load();
  const allowed = new Set(['{wanted}', '{real}', '{owner}', '{key}', '{path}', '{to}', '{file}', '{name}', '{port}', '{platform}']);
  const holes = s => (s.match(/\{\w+\}/g) || []).sort();
  for (const [code, text] of Object.entries(customModuleCopy.en.composeCodes)) {
    assert.equal(typeof text, 'string', code);
    for (const hole of holes(text)) assert.ok(allowed.has(hole), `${code}: ${hole}`);
    for (const locale of ['pt-BR', 'ar']) assert.deepEqual(holes(customModuleCopy[locale].composeCodes[code]), holes(text), `${locale}.${code}`);
  }
  for (const text of Object.values(customModuleCopy.ar.composeCodes)) assert.doesNotMatch(text, /[٠-٩]/);
  // The texts the hand-offs fixed.
  assert.match(customModuleCopy.en.composeCodes.no_services, /no installable services/i);
  assert.equal(customModuleCopy.en.composeCodes.ports_exhausted, 'No free port for {port}.');
});

test('owners of a replaced port: codes in the page language, a name as it is', () => {
  const {composeLineText, customModuleCopy} = load();
  for (const locale of LOCALES) {
    const copy = customModuleCopy[locale];
    const line = owner => composeLineText({level: 'warn', code: 'port_replaced', line: 3, service: 'web', params: {wanted: '80', real: '21000', owner}}, copy);
    for (const [owner, key] of [['low', 'ownerLow'], ['reserved', 'ownerReserved'], ['phone', 'ownerPhone'], ['builtin', 'ownerBuiltin'], ['homedroid', 'ownerHomedroid']]) {
      const text = line(owner);
      assert.ok(text.includes(copy[key]) && text.includes('80') && text.includes('21000'), `${locale} ${owner}: ${text}`);
      assert.doesNotMatch(text, /\{/);
    }
    assert.ok(line('Gitea').includes('Gitea'));
    // A module name is user data, never looked up as a code.
    assert.ok(line('constructor').includes('constructor'));
  }
});

test('an unknown code renders as the code with its params; a missing param leaves no gap', () => {
  const {composeLineText, customModuleCopy, composeReportHtml} = load();
  const en = customModuleCopy.en;
  assert.equal(composeLineText({level: 'warn', code: 'new_thing', line: 2, service: null, params: {port: '80', owner: 'x'}}, en), 'new_thing (port=80, owner=x)');
  assert.equal(composeLineText({level: 'info', code: 'other_thing', line: 2, service: null, params: {}}, en), 'other_thing');
  assert.equal(composeLineText({level: 'info', code: 'constructor', line: 2, service: null, params: {}}, en), 'constructor');
  // var_required from an env file names no variable.
  const bare = composeLineText({level: 'refuse', code: 'var_required', line: 2, service: null, params: {file: '.env'}}, en);
  assert.doesNotMatch(bare, /\{|\s{2}/);
  // The compose author's own message is shown with the line; the phone's English default is not.
  const report = message => composeReportHtml({services: [], ports: [], lines: [
    {level: 'refuse', code: 'var_required', line: 7, service: null, params: {name: 'UPLOAD_LOCATION', message}}]}, en);
  assert.match(report('Set the photo folder'), /<q dir="auto">Set the photo folder<\/q>/);
  assert.doesNotMatch(report('UPLOAD_LOCATION is required'), /<q/);
});

test('name_bad reads by context: the API name error, or a report line', () => {
  const {customErrorText, composeLineText, customModuleCopy} = load();
  for (const locale of LOCALES) {
    const copy = customModuleCopy[locale];
    assert.equal(customErrorText(refusal('name_bad', 'Enter a name of up to 40 characters', 400), copy), copy.errName);
    assert.equal(composeLineText({level: 'refuse', code: 'name_bad', line: 4, service: 'Web App', params: {}}, copy), copy.composeCodes.name_bad);
    assert.notEqual(copy.errName, copy.composeCodes.name_bad);
  }
});

test('every compose API error code has its own text', () => {
  const {customErrorText, customModuleCopy} = load();
  for (const locale of LOCALES) {
    const copy = customModuleCopy[locale];
    for (const [code, key] of [['compose_refused', 'errComposeRefused'], ['too_big', 'errTooBig'], ['files_bad', 'errFilesBad'],
      ['pins_bad', 'errPinsBad'], ['ui_port_bad', 'errUiPort'], ['compose_bad', 'errComposeBad']]) {
      assert.ok(copy[key], `${locale}.${key}`);
      assert.equal(customErrorText(refusal(code, 'English fallback', 400), copy), copy[key], `${locale} ${code}`);
    }
  }
});

test('the report escapes what the compose file and the phone supply', () => {
  const {composeReportHtml, customModuleCopy} = load();
  const out = composeReportHtml({
    services: [{name: '<b>svc</b>', image: '"><img src=x onerror=alert(1)>', pinned: 'a/b@sha256:<i>', size: '<s>', adapted: false}],
    ports: [{guest: 80, real: 21000, wanted: 80, published: true, loopback: false, service: '<b>svc</b>'}],
    lines: [{level: 'info', code: 'ignored_key', line: 1, service: '<b>svc</b>', params: {key: '<script>'}},
      {level: 'warn', code: '<u>', line: 2, service: '<em>other</em>', params: {'<k>': '<v>'}},
      {level: 'warn', code: 'port_replaced', line: 3, service: null, params: {wanted: '80', real: '21000', owner: '<img>'}}],
  }, customModuleCopy.en);
  assert.doesNotMatch(out, /<b>svc|<img|<i>|<s>|<script>|<u>|<em>|<k>|<v>/);
  assert.match(out, /&lt;script&gt;/);
});
