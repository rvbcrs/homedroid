'use strict';
// Custom image modules on the web dashboard: the Add image dialog, the card and their copy.
// Slices dashboard.html like tests/minecraft-dashboard.test.cjs.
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

const KUMA = {image: 'louislam/uptime-kuma:1.23.16', name: 'Uptime Kuma', ports: [3001], port: 3001, volumes: ['/app/data'],
  env: {NODE_ENV: 'production'}, size: '≈ 180 MB', warnings: []};
const STORED = {id: 'custom-kuma', name: 'Uptime Kuma', image: 'louislam/uptime-kuma:1.23.16', port: 3001, web: true,
  volumes: ['/app/data'], env: {TZ: 'Europe/Amsterdam'}, command: ['node', 'server.js'], size: '≈ 180 MB', commandLine: 'node server.js'};

/** A stand-in for an element the dialog only pokes at. */
const stub = (extra = {}) => ({
  value: '', checked: false, disabled: false, textContent: '', innerHTML: '', onclick: null, oninput: null,
  classList: {hidden: false, add(c) { if (c === 'hidden') this.hidden = true; }, remove(c) { if (c === 'hidden') this.hidden = false; }, toggle() {}},
  focus() {}, scrollIntoView() {}, insertAdjacentHTML() {}, querySelector: () => stub(),
  ...extra,
});
/** A form row: [data-k] and [data-v] inputs, or one input for a data folder. */
const row = (k, v) => ({querySelector: sel => (sel === '[data-k]' ? {value: k} : {value: v})});

/** Runs the sliced script in a node:vm context and returns its bindings plus the recorded calls. */
function load(overrides = {}) {
  const calls = [], toasts = [], refreshes = [], asked = [];
  const elements = {image: stub(), modName: stub(), port: stub(), web: stub(), commandLine: stub()};
  const rows = {volume: [], env: []};
  const form = {
    _html: '', onsubmit: null, elements,
    get innerHTML() { return form._html; },
    set innerHTML(v) { form._html = v; },
    replaceChildren() { form._html = ''; },
    querySelectorAll: sel => (sel === '[data-custom-volume] input' ? rows.volume : sel === '[data-custom-env]' ? rows.env : []),
  };
  const dialog = {open: false, returnValue: '', onclose: null, showModal() { dialog.open = true; }, classList: {add() {}, remove() {}, toggle() {}},
    close(rv) { dialog.open = false; if (rv !== undefined) dialog.returnValue = rv; dialog.onclose?.(); }};
  const errorBox = stub(), primary = stub(), focused = {count: 0};
  const firstInput = stub({focus() { focused.count++; }});
  const bySelector = {'#modal': dialog, '#modalForm': form, '[data-custom-error]': errorBox, '[data-custom-primary]': primary,
    'input:not([type=hidden])': firstInput};
  const ctx = vm.createContext({
    navigator: {language: overrides.language || 'en'}, narrowScreen: {matches: !!overrides.narrow},
    document: {createElement: () => stub(), body: {append() {}}},
    GUIDES: {}, setHTML() {}, renderJob() {}, tailscaleInfo: () => '', node: null,
    $: sel => bySelector[sel] ?? stub(),
    esc: s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c])),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`,
    hostFor: () => 'host',
    toast: (msg, bad = false) => toasts.push({msg, bad}),
    refresh: () => refreshes.push(true),
    api: async (p, options = {}) => {
      calls.push({path: p, options: JSON.parse(JSON.stringify(options))});
      if (overrides.api) return overrides.api(p, options);
      return {ok: true};
    },
  });
  vm.runInContext(`${script}\nmodules = {job: {running: ${!!overrides.busy}}};\nthis.__M = {customModuleCopy, CUSTOM_ERRORS, CUSTOM_WARNINGS,
    customErrorText, customFormHtml, customFormValues, customModuleDialog, customModuleDelete, modCard, renderModAppsActsMarkup};`, ctx);
  if (overrides.answer !== undefined) ctx.ask = async opts => { asked.push(opts); return overrides.answer; };
  return {...ctx.__M, calls, toasts, refreshes, asked, form, elements, rows, dialog, errorBox, primary, focused};
}
const submit = form => form.onsubmit({preventDefault() {}, submitter: {value: 'ok'}});
const refusal = (code, message, status = 422, extra = {}) => Object.assign(new Error(message), {code, status, data: {error: message, code, ...extra}});

test('catalogues have the same keys in every language', () => {
  const {customModuleCopy} = load();
  const en = Object.keys(customModuleCopy.en).sort();
  for (const l of ['pt-BR', 'ar']) assert.deepEqual(Object.keys(customModuleCopy[l]).sort(), en, l);
});
test('catalogues keep the same placeholders, and Arabic keeps Western digits', () => {
  const {customModuleCopy} = load();
  const holes = s => (s.match(/\{\w+\}/g) || []).sort();
  // Strings only: the compose report codes and plural forms are checked in tests/compose-modules.test.cjs.
  const strings = copy => Object.entries(copy).filter(([, text]) => typeof text === 'string');
  for (const [key, text] of strings(customModuleCopy.en)) {
    for (const l of ['pt-BR', 'ar']) assert.deepEqual(holes(customModuleCopy[l][key]), holes(text), `${l}.${key}`);
  }
  for (const [key, text] of strings(customModuleCopy.ar)) assert.doesNotMatch(text, /[٠-٩]/, `ar.${key}`);
});
test('every error and warning code has copy', () => {
  const {customModuleCopy, CUSTOM_ERRORS, CUSTOM_WARNINGS} = load();
  for (const key of [...Object.values(CUSTOM_ERRORS), ...Object.values(CUSTOM_WARNINGS)]) assert.ok(customModuleCopy.en[key], key);
});
test('every code the phone sends from the custom module API is translated', () => {
  const {CUSTOM_ERRORS, CUSTOM_WARNINGS} = load();
  const read = f => fs.readFileSync(path.join(root, 'app', 'src', 'main', 'java', 'dev', 'homedroid', f), 'utf8');
  const codes = re => text => [...text.matchAll(re)].map(m => m[1]);
  const sent = new Set([
    ...codes(/Invalid\("([a-z_]+)"/g)(read('CustomAppsCore.kt')),
    ...codes(/error\(\d+, "([a-z_]+)"/g)(read('CustomModules.kt')),
    ...codes(/InspectError\("([a-z_]+)"/g)(read('Oci.kt')),
    // The compose calls: their own errors, Invalid codes and the INVALID texts they answer with.
    ...codes(/error\(\d+, "([a-z_]+)"/g)(read('ComposeModules.kt')),
    ...codes(/Invalid\("([a-z_]+)"/g)(read('ComposeModules.kt')),
    ...codes(/"([a-z_]+)" to "/g)(read('ComposeModules.kt')),
  ]);
  for (const code of ['compose_refused', 'compose_bad', 'too_big', 'files_bad', 'pins_bad', 'ui_port_bad']) assert.ok(sent.has(code), `scan finds ${code}`);
  // not_object is only thrown while loading custom-apps.json, never sent to the dashboard.
  sent.delete('not_object');
  for (const code of sent) assert.ok(CUSTOM_ERRORS[code], code);
  for (const code of ['no_port', 'many_ports', 'low_port', 'no_volumes', 'init_entrypoint']) assert.ok(CUSTOM_WARNINGS[code], code);
});
test('an unknown error code falls back to the phone\'s text', () => {
  const {customErrorText, customModuleCopy} = load();
  assert.equal(customErrorText({code: 'new_code', message: 'Something else'}, customModuleCopy.en), 'Something else');
  assert.equal(customErrorText({code: 'no_arch', message: 'x'}, customModuleCopy.en), customModuleCopy.en.errNoArch);
});
test('a missing module and a missing image read differently', () => {
  const {customErrorText, customModuleCopy} = load();
  const en = customModuleCopy.en;
  assert.equal(customErrorText(refusal('not_found', 'No custom module custom-x', 404), en), en.errGone);
  assert.equal(customErrorText(refusal('not_found', 'The registry has no such image or version', 422), en), en.errNotFound);
});
test('a refused port names the port and who holds it, in the page language', () => {
  const {customErrorText, customModuleCopy} = load();
  const taken = (owner, port) => refusal('port_taken', `Port ${port} is already used by someone.`, 409, {port, owner});
  for (const l of ['en', 'pt-BR', 'ar']) {
    const copy = customModuleCopy[l];
    const named = customErrorText(taken('Uptime Kuma', 3001), copy);
    assert.ok(named.includes('3001') && named.includes('Uptime Kuma'), `${l}: ${named}`);
    const coded = customErrorText(taken('builtin', 5432), copy);
    assert.ok(coded.includes('5432') && coded.includes(copy.ownerBuiltin), `${l}: ${coded}`);
    assert.doesNotMatch(coded, /builtin|\{/, l);
  }
  const en = customModuleCopy.en;
  assert.ok(customErrorText(taken('homedroid', 8800), en).includes(`8800 is already used by ${en.ownerHomedroid}`));
  assert.ok(customErrorText(taken('phone', 9000), en).includes(`9000 is already used by ${en.ownerPhone}`));
  // A module name is user data: shown as it is, never looked up as a code.
  assert.ok(customErrorText(taken('constructor', 3001), en).includes('by constructor.'));
  // Without the fields (an older phone), the phone's own text.
  assert.equal(customErrorText(refusal('port_taken', 'Port 3001 is already used by X.', 409), en), 'Port 3001 is already used by X.');
});
test('a port in the internal compose range names the range, in the page language', () => {
  const {customErrorText, customModuleCopy, CUSTOM_ERRORS} = load();
  assert.equal(CUSTOM_ERRORS.port_internal, 'errPortInternal');
  const internal = refusal('port_internal', 'Ports 20000–20999 are reserved.', 400, {first: 20000, last: 20999});
  for (const l of ['en', 'pt-BR', 'ar']) {
    const text = customErrorText(internal, customModuleCopy[l]);
    assert.ok(text.includes('20000') && text.includes('20999'), `${l}: ${text}`);
    assert.doesNotMatch(text, /\{/, l);
    // The range comes from the phone (ComposeCore.INTERNAL_RANGE), never from the copy.
    assert.doesNotMatch(customModuleCopy[l].errPortInternal, /\d{4}/, l);
  }
  // Without the fields (an older phone), the phone's own text.
  assert.equal(customErrorText(refusal('port_internal', 'Ports 20000–20999 are reserved.', 400), customModuleCopy.en),
    'Ports 20000–20999 are reserved.');
});
test('Add and install shows the port and its owner, escaped, under the form', async () => {
  const t = load({api: p => { if (p === 'modules/custom/inspect') return KUMA; throw refusal('port_taken', 'Port 3001 is already used by <b>Blog</b>.', 409, {port: 3001, owner: '<b>Blog</b>'}); }});
  await t.customModuleDialog();
  t.elements.image.value = KUMA.image;
  await submit(t.form);
  Object.assign(t.elements, {modName: {value: 'Kuma'}, image: {value: KUMA.image}, port: {value: '3001'}, web: {checked: true}, commandLine: {value: ''}});
  await submit(t.form);
  assert.ok(t.dialog.open);
  assert.ok(t.errorBox.innerHTML.includes('3001') && t.errorBox.innerHTML.includes('&lt;b&gt;Blog&lt;/b&gt;'), t.errorBox.innerHTML);
  assert.doesNotMatch(t.errorBox.innerHTML, /<b>/);
});
test('the login refusal also says the image may not exist: Docker Hub answers a typo with a login request', () => {
  const {customModuleCopy} = load();
  assert.match(customModuleCopy.en.errAuth, /did not find this image/);
  assert.match(customModuleCopy.en.errAuth, /login/);
  assert.match(customModuleCopy['pt-BR'].errAuth, /não encontrou esta imagem/);
  assert.match(customModuleCopy.ar.errAuth, /لم يعثر السجل على هذه الصورة/);
});
test('the form focuses its first field only on a wide screen, so a phone does not pop its keyboard', async () => {
  for (const [narrow, expected] of [[false, 1], [true, 0]]) {
    const add = load({narrow, api: () => KUMA});
    await add.customModuleDialog();
    add.elements.image.value = KUMA.image;
    await submit(add.form);
    assert.match(add.form.innerHTML, /name="modName"/);
    assert.equal(add.focused.count, expected, `add, narrow: ${narrow}`);
    const edit = load({narrow, api: () => STORED});
    await edit.customModuleDialog('custom-kuma');
    assert.equal(edit.focused.count, expected, `edit, narrow: ${narrow}`);
  }
});
test('the low-port copy says it is not supported yet and points to an environment variable', () => {
  const {customModuleCopy} = load();
  for (const key of ['warnLowPort', 'errPortLow']) {
    assert.match(customModuleCopy.en[key], /below 1024/);
    assert.match(customModuleCopy.en[key], /yet/);
    assert.match(customModuleCopy.en[key], /environment variable/);
    for (const l of ['en', 'pt-BR', 'ar']) assert.doesNotMatch(customModuleCopy[l][key], /2000|2080/, `${l}.${key}`);
  }
});
test('a custom card shows the badge, the image, Edit, and Delete only when not installed', () => {
  const {modCard} = load();
  const base = {id: 'custom-kuma', name: 'Uptime Kuma', description: '', image: 'louislam/uptime-kuma:1.23.16', custom: true,
    port: 3001, size: '≈ 180 MB', kind: 'app', enabled: true, state: 'running', restarts: 0, services: ['custom-kuma-server']};
  const on = modCard({...base, installed: true});
  assert.match(on, /louislam\/uptime-kuma:1\.23\.16/); assert.match(on, /data-act="editCustomMod" data-id="custom-kuma"/);
  assert.match(on, />Custom</);
  assert.doesNotMatch(on, /deleteCustomMod/);
  assert.match(modCard({...base, installed: false, state: undefined}), /data-act="deleteCustomMod" data-id="custom-kuma"/);
});
test('a custom card follows the browser language and job state', () => {
  const {modCard, customModuleCopy} = load({language: 'ar', busy: true});
  const card = modCard({id: 'custom-kuma', name: 'Uptime Kuma', description: '', image: 'a/b:1', custom: true, port: 3001,
    kind: 'app', installed: false, enabled: true, restarts: 0, services: []});
  assert.ok(card.includes(`lang="ar"`));
  assert.ok(card.includes(customModuleCopy.ar.badge) && card.includes(customModuleCopy.ar.edit) && card.includes(customModuleCopy.ar.delete));
  assert.match(card, /data-act="editCustomMod" data-id="custom-kuma" disabled/);
  assert.match(card, /data-act="deleteCustomMod" data-id="custom-kuma" disabled/);
});
test('a built-in card has none of the custom controls', () => {
  const {modCard} = load();
  const html = modCard({id: 'seerr', name: 'Seerr', description: 'd', port: 5055, kind: 'app', installed: true, enabled: true, state: 'running', restarts: 0, services: []});
  assert.doesNotMatch(html, /editCustomMod|deleteCustomMod/);
});
test('the form escapes what the image and the user supply', () => {
  const {customFormHtml, customModuleCopy} = load();
  const html = customFormHtml({name: '<b>x</b>', image: 'a/b:1', port: 3001, web: true, volumes: ['/d"><script>'], env: {K: '</textarea>'}, commandLine: ''}, customModuleCopy.en, {editing: false});
  assert.doesNotMatch(html, /<script>|<b>x<\/b>/);
  const edit = customFormHtml({name: 'x', image: '"><img src=x onerror=alert(1)>', port: null, web: false, volumes: [], env: {}, commandLine: '"><i>',
    imageEnv: {'<K>': '<v>'}, warnings: ['<w>'], size: '<s>'}, customModuleCopy.en, {editing: true});
  assert.doesNotMatch(edit, /<img|<i>|<K>|<v>|<w>|<s>/);
});
test('the form is pre-filled from the image: name, port, web page, folders, its own environment, warnings and size', () => {
  const {customFormHtml, customModuleCopy} = load();
  const en = customModuleCopy.en;
  const html = customFormHtml({...KUMA, web: true, env: {}, commandLine: '', imageEnv: KUMA.env, warnings: ['low_port', 'init_entrypoint', 'unknown_one']},
    en, {editing: false});
  assert.match(html, /name="modName"[^>]*value="Uptime Kuma"/);
  assert.match(html, /name="port"[^>]*value="3001"/);
  assert.match(html, /name="web" checked/);
  assert.match(html, /value="\/app\/data"/);
  assert.match(html, /NODE_ENV=production/);
  assert.match(html, /<details[^>]*>\s*<summary[^>]*>[^<]*\(1\)/);
  assert.ok(html.includes(en.warnLowPort) && html.includes(en.warnInit));
  assert.ok(html.includes('≈ 180 MB'));
  assert.ok(html.includes(en.trust));
  assert.match(html, /type="hidden" name="image" value="louislam\/uptime-kuma:1\.23\.16"/);
  assert.match(html, /name="commandLine"/);
  const edit = customFormHtml({...STORED, imageEnv: {}, warnings: []}, en, {editing: true});
  assert.doesNotMatch(edit, /type="hidden" name="image"/);
  assert.match(edit, /name="image"[^>]*value="louislam\/uptime-kuma:1\.23\.16"/);
  assert.match(edit, /name="commandLine"[^>]*value="node server.js"/);
  assert.match(edit, /data-k[^>]*value="TZ"/);
});
test('the form values send the start command only as typed text', () => {
  const {customFormValues, form, elements, rows} = load();
  elements.modName.value = ' Uptime Kuma '; elements.image.value = ' louislam/uptime-kuma:1.23.16 ';
  elements.port.value = '3001'; elements.web.checked = true; elements.commandLine.value = 'node "my server.js"';
  rows.volume.push({value: ' /app/data '}, {value: '  '});
  rows.env.push(row(' TZ ', 'Europe/Amsterdam'), row('', ''));
  assert.deepEqual(JSON.parse(JSON.stringify(customFormValues(form))), {name: 'Uptime Kuma', image: 'louislam/uptime-kuma:1.23.16', port: 3001, web: true,
    volumes: ['/app/data'], env: {TZ: 'Europe/Amsterdam'}, commandLine: 'node "my server.js"'});
  elements.port.value = '';
  const none = customFormValues(form);
  assert.equal(none.port, null); assert.equal(none.web, false); assert.ok(!('command' in none));
});
test('a port-less module has no Open button', () => {
  const {modCard} = load();
  assert.doesNotMatch(modCard({id: 'custom-bot', name: 'Bot', description: '', image: 'a/bot:1', custom: true, port: 0, openable: false,
    kind: 'app', installed: true, enabled: true, state: 'running', restarts: 0, services: []}), />Open</);
});
test('the Modules header offers Add image, also before any app is installed, and not while a job runs', () => {
  const {renderModAppsActsMarkup} = load();
  assert.match(renderModAppsActsMarkup({job: {running: false}, apps: []}), /data-act="addCustomMod" >[^<]*<i-plus\/>Add image</);
  const busy = renderModAppsActsMarkup({job: {running: true}, apps: [{id: 'a', installed: true, update: {status: 'current'}}]});
  assert.match(busy, /data-act="addCustomMod" disabled/);
  assert.match(busy, /data-act="checkModUpdates"/);
});
test('Add image: a refusal stays on step 1 with the translated reason under the field', async () => {
  const t = load({language: 'pt-BR', api: () => { throw refusal('auth_required', 'The registry asks for a login'); }});
  await t.customModuleDialog();
  assert.ok(t.dialog.open);
  assert.match(t.form.innerHTML, /lang="pt-BR" dir="ltr"/);
  t.elements.image.value = ' example/private:1 ';
  await submit(t.form);
  assert.deepEqual(t.calls.map(c => [c.path, c.options.body]), [['modules/custom/inspect', {image: 'example/private:1'}]]);
  assert.ok(t.dialog.open);
  assert.equal(t.errorBox.classList.hidden, false);
  assert.ok(t.errorBox.innerHTML.includes(t.customModuleCopy['pt-BR'].errAuth));
  assert.ok(t.form.innerHTML.includes(t.customModuleCopy['pt-BR'].check));
});
test('Add image: a checked image opens the pre-filled form, and Add and install sends it with commandLine only', async () => {
  const t = load({language: 'ar', api: p => (p === 'modules/custom/inspect' ? KUMA : {ok: true, id: 'custom-uptimekuma'})});
  await t.customModuleDialog();
  t.elements.image.value = KUMA.image;
  await submit(t.form);
  const ar = t.customModuleCopy.ar;
  assert.match(t.form.innerHTML, /lang="ar" dir="rtl"/);
  assert.ok(t.form.innerHTML.includes(ar.addInstall) && t.form.innerHTML.includes(ar.trust));
  assert.match(t.form.innerHTML, /value="Uptime Kuma"/);
  Object.assign(t.elements, {modName: {value: 'Uptime Kuma'}, image: {value: KUMA.image}, port: {value: '3001'}, web: {checked: true}, commandLine: {value: ''}});
  t.rows.volume.push({value: '/app/data'});
  await submit(t.form);
  const create = t.calls.at(-1);
  assert.equal(create.path, 'modules/custom');
  assert.equal(create.options.method, 'POST');
  assert.deepEqual(create.options.body, {name: 'Uptime Kuma', image: KUMA.image, port: 3001, web: true, volumes: ['/app/data'], env: {}, commandLine: '', size: '≈ 180 MB'});
  assert.equal(t.dialog.open, false);
  assert.equal(t.toasts.at(-1).bad, false);
  assert.ok(t.toasts.at(-1).msg.includes('Uptime Kuma'));
  assert.equal(t.refreshes.length, 1);
});
test('Add and install keeps the form open and shows a refusal from the phone', async () => {
  const t = load({api: p => { if (p === 'modules/custom/inspect') return {...KUMA, warnings: ['low_port']}; throw refusal('port_low', 'Ports below 1024 are not supported', 400); }});
  await t.customModuleDialog();
  t.elements.image.value = 'nginx:1.27';
  await submit(t.form);
  Object.assign(t.elements, {modName: {value: 'Nginx'}, image: {value: 'nginx:1.27'}, port: {value: '80'}, web: {checked: true}, commandLine: {value: ''}});
  await submit(t.form);
  assert.ok(t.dialog.open);
  assert.ok(t.errorBox.innerHTML.includes(t.customModuleCopy.en.errPortLow));
  assert.equal(t.refreshes.length, 0);
});
test('an answer that arrives after the dialog was closed changes nothing', async () => {
  let answer;
  const t = load({api: p => (p === 'modules/custom/inspect' ? new Promise(r => { answer = r; }) : {ok: true})});
  await t.customModuleDialog();
  t.elements.image.value = KUMA.image;
  const pending = submit(t.form);
  t.dialog.close('cancel');
  t.form.innerHTML = '<p>another dialog</p>';
  t.dialog.open = true;
  answer(KUMA);
  await pending;
  assert.equal(t.form.innerHTML, '<p>another dialog</p>');
  assert.ok(t.dialog.open);
});
test('Edit: the image field is on the form, Save becomes Save and update when it changes, and commandLine is sent', async () => {
  const t = load({api: (p, o) => (o.method === 'POST' ? {ok: true, updating: true} : STORED)});
  await t.customModuleDialog('custom-kuma');
  const en = t.customModuleCopy.en;
  assert.deepEqual(t.calls[0].path, 'modules/custom/custom-kuma');
  assert.match(t.form.innerHTML, /name="image"[^>]*value="louislam\/uptime-kuma:1\.23\.16"/);
  assert.ok(t.form.innerHTML.includes(en.save));
  t.elements.image.value = 'louislam/uptime-kuma:1.23.17';
  t.elements.image.oninput();
  assert.equal(t.primary.textContent, en.saveUpdate);
  t.elements.image.value = 'louislam/uptime-kuma:1.23.16';
  t.elements.image.oninput();
  assert.equal(t.primary.textContent, en.save);
  Object.assign(t.elements, {modName: {value: 'Kuma'}, image: {value: 'louislam/uptime-kuma:1.23.17'}, port: {value: '3001'}, web: {checked: true}, commandLine: {value: 'node server.js --debug'}});
  await submit(t.form);
  const save = t.calls.at(-1);
  assert.equal(save.path, 'modules/custom/custom-kuma');
  assert.equal(save.options.body.commandLine, 'node server.js --debug');
  assert.ok(!('command' in save.options.body) && !('size' in save.options.body));
  assert.equal(t.dialog.open, false);
  assert.equal(t.toasts.at(-1).msg, en.updating.replace('{name}', 'Kuma'));
});
test('Edit: a module that is gone says so and opens nothing', async () => {
  const t = load({api: () => { throw refusal('not_found', 'No custom module custom-kuma', 404); }});
  await t.customModuleDialog('custom-kuma');
  assert.equal(t.dialog.open, false);
  assert.deepEqual(t.toasts, [{msg: t.customModuleCopy.en.errGone, bad: true}]);
});
test('Delete asks first, naming the module, and translates a refusal', async () => {
  const no = load({answer: null});
  await no.customModuleDelete({id: 'custom-kuma', name: 'Uptime Kuma'});
  assert.equal(no.calls.length, 0);
  assert.ok(no.asked[0].title.includes('Uptime Kuma'));
  assert.equal(no.asked[0].danger, true);
  const yes = load({answer: {checks: [], value: ''}, language: 'pt-BR'});
  await yes.customModuleDelete({id: 'custom-kuma', name: 'Uptime Kuma'});
  assert.deepEqual(yes.calls.map(c => [c.path, c.options.method]), [['modules/custom/custom-kuma/delete', 'POST']]);
  assert.equal(yes.asked[0].locale, 'pt-BR');
  assert.equal(yes.toasts[0].bad, false);
  const busy = load({answer: {checks: [], value: ''}, api: () => { throw refusal('busy', 'Another install is running', 409); }});
  await busy.customModuleDelete({id: 'custom-kuma', name: 'Uptime Kuma'});
  assert.deepEqual(busy.toasts, [{msg: busy.customModuleCopy.en.errBusy, bad: true}]);
});
test('the domain target picker offers only installed apps with a port, and keeps the one selected', async () => {
  const helpers = html.slice(html.indexOf('const TARGET_TYPES'), html.indexOf('\n', html.indexOf('const targetValue =')));
  const start = html.indexOf('// ---- Domains'), end = html.indexOf('\n// ---- ', start + 1);
  assert.ok(helpers.length > 0 && start > 0 && end > start);
  const ctx = vm.createContext({
    CHG: {}, ACT: {}, registerPage() {}, $: () => ({}), setHTML() {}, esc: s => String(s ?? ''), icon: n => n,
    notice: (kind, h) => h, emptyState: () => '',
    api: async p => (p === 'domains' ? {domains: []} : p === 'deploys' ? [] : {apps: [
      {id: 'jellyfin', name: 'Jellyfin', installed: true, port: 8096},
      {id: 'custom-bot', name: 'Bot', custom: true, installed: true, port: 0},
      {id: 'custom-old', name: 'Old', custom: true, installed: true, port: 0},
      {id: 'seerr', name: 'Seerr', installed: false, port: 5055},
    ]}),
  });
  vm.runInContext(`${helpers}\n${html.slice(start, end)}\nthis.T = {renderDomains, targetValueControl};`, ctx);
  await ctx.T.renderDomains();
  const options = h => [...h.matchAll(/<option value="([^"]*)"/g)].map(m => m[1]);
  assert.deepEqual(options(ctx.T.targetValueControl('app', null)), ['jellyfin']);
  // A domain that already points at a port-less module still shows it, so saving keeps the target.
  assert.deepEqual(options(ctx.T.targetValueControl('app', {type: 'app', id: 'custom-old'})), ['jellyfin', 'custom-old']);
});
test('the Cluster placement table offers no Move or Install on… for a custom module', () => {
  const start = html.indexOf('async function renderPlacement(c)');
  const end = html.indexOf('/** Picks phones for moving', start);
  assert.ok(start > 0 && end > start);
  const out = {};
  const ctx = vm.createContext({
    placement: {at: Date.now(), phones: [{id: null, name: 'Main', online: true, modules: {job: {}, apps: [
      {id: 'seerr', name: 'Seerr', installed: true, enabled: true, state: 'running'},
      {id: 'custom-kuma', name: 'Uptime Kuma', custom: true, installed: true, enabled: true, state: 'running'},
    ]}, deploys: []}]},
    $: sel => (out[sel] ||= {classList: {toggle() {}}}),
    setHTML: (el, h) => { el.html = h; },
    esc: String, badge: s => s, icon: n => n,
  });
  vm.runInContext(`${html.slice(start, end)}\nthis.renderPlacement = renderPlacement;`, ctx);
  return ctx.renderPlacement({members: [{id: 'b', name: 'Other', online: false}], self: {name: 'Main'}}).then(() => {
    const table = out['#clPlacement'].html;
    const rowOf = id => table.split('<tr>').find(r => r.includes(id === 'seerr' ? 'Seerr' : 'Uptime Kuma'));
    assert.match(rowOf('seerr'), /data-act="placeApp"/);
    assert.doesNotMatch(rowOf('custom-kuma'), /placeApp|Move|Install on/);
  });
});
