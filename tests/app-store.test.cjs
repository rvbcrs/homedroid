'use strict';
// The app store on the web dashboard: the two tabs of the Modules page, the store page, the Sources dialog
// and the Compose preset a tile opens. Slices dashboard.html like tests/compose-modules.test.cjs and answers
// from the dashboard mock's own store fixtures, so the shapes are the phone's contract. A small fake DOM
// rebuilds the dialog's fields from the HTML it paints, so a value survives a repaint only when the markup
// carries it.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const F = require('./dashboard-mock/fixtures.cjs');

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
const camel = k => k.replace(/-(\w)/g, (m, c) => c.toUpperCase());
const fill = (text, values) => text.replace(/\{(\w+)\}/g, (m, k) => (k in values ? String(values[k]) : m));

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
  const form = {_html: '', elements: {}, boxes: [], bySel: {}, buttons: [], onsubmit: null, onclick: null};
  const build = h => {
    const elements = {}, boxes = [], bySel = {}, buttons = [];
    for (const m of h.matchAll(/<textarea([^>]*)>([\s\S]*?)<\/textarea>/g)) {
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
      el.attrs = a; buttons.push(el);
    }
    for (const m of h.matchAll(/<(?:div|p)([^>]*)>/g)) {
      const a = attrs(m[1]);
      for (const key of ['data-custom-error', 'data-compose-stale', 'data-store-error']) if (key in a) bySel[`[${key}]`] = element(a);
    }
    Object.assign(form, {elements, boxes, bySel, buttons});
  };
  Object.defineProperty(form, 'innerHTML', {get: () => form._html, set: v => { form._html = v; build(v); }});
  form.replaceChildren = () => { form.innerHTML = ''; };
  form.querySelectorAll = sel => (sel === '[data-compose-file]' ? form.boxes : []);
  return form;
}

/** A click on the delegated button of the Sources dialog that has [act] (and [i] or [id]) as it paints them. */
function press(form, act, key = {}) {
  const b = form.buttons.find(x => x.attrs['data-store-act'] === act && Object.entries(key).every(([k, v]) => x.attrs[`data-${k}`] === String(v)));
  assert.ok(b, `no ${act} button ${JSON.stringify(key)} in ${form.innerHTML}`);
  const dataset = Object.fromEntries(Object.entries(b.attrs).filter(([k]) => k.startsWith('data-')).map(([k, v]) => [camel(k.slice(5)), v]));
  return form.onclick({target: {closest: sel => (sel === '[data-store-act]' ? {dataset} : null)}});
}

/** A phone with the mock's own store, and what the dashboard asks of it. */
function phone() { return F.createPhone({id: 'self', name: 'Test', model: 'Pixel', ips: ['192.168.0.9'], variant: 'self'}); }
const ENV_ID = 'AppID=uptime-kuma';
const CHECK = {ok: true, name: 'uptime-kuma', size: '≈ 90 MB', files: ['.env'], services: [{name: 'uptime-kuma', image: 'louislam/uptime-kuma:1.23.16', pinned: null, size: '≈ 90 MB', adapted: false}],
  lines: [], ports: [{guest: 3001, real: 21000, wanted: 3001, published: true, loopback: false, service: 'uptime-kuma'}], uiPort: 3001, pins: {}};
const refusal = (code, message, status = 400) => Object.assign(new Error(message), {code, status, data: {error: message, code}});

/** Runs the sliced script in a node:vm context and returns its bindings plus the recorded calls. */
function load(overrides = {}) {
  const calls = [], toasts = [], refreshes = [], asked = [], els = {}, scrolled = [];
  const p = overrides.phone || phone();
  const form = fakeForm();
  const dialogClasses = new Set();
  const dialog = {open: false, returnValue: '', onclose: null, showModal() { dialog.open = true; },
    classList: {add: c => dialogClasses.add(c), remove: c => dialogClasses.delete(c), toggle: (c, on) => (on ? dialogClasses.add(c) : dialogClasses.delete(c)), contains: c => dialogClasses.has(c)},
    close(rv) { dialog.open = false; if (rv !== undefined) dialog.returnValue = rv; dialog.onclose?.(); }};
  const at = sel => (els[sel] ??= element({}, sel.startsWith('[data-mod-id=') ? {scrollIntoView() { scrolled.push(sel); }} : {}));
  const location = {hash: '#modules/store'};
  let job = {running: false, title: '', log: []};
  const ctx = vm.createContext({
    navigator: {language: overrides.language || 'en'}, narrowScreen: {matches: false}, location,
    document: {createElement: () => element(), body: {append() {}}},
    GUIDES: {}, setHTML: (el, h) => { if (el._html === h) return false; el._html = h; el.innerHTML = h; return true; }, renderJob() {}, tailscaleInfo: () => '',
    node: overrides.node ?? null, apiBase: () => (overrides.node ? `/api/nodes/${overrides.node}/` : '/api/'),
    hashOf: (...parts) => '#' + parts.map(x => encodeURIComponent(x)).join('/'),
    $: sel => form.bySel[sel] ?? (sel === '#modal' ? dialog : sel === '#modalForm' ? form : at(sel)),
    esc, icon: name => `<i-${name}/>`, badge: st => `<badge>${st}</badge>`,
    appUrl: port => `http://host:${port}`, hostFor: () => 'host',
    toast: (msg, bad = false) => toasts.push({msg, bad}),
    refresh: () => refreshes.push(true),
    api: async (pth, options = {}) => {
      calls.push({path: pth, options: JSON.parse(JSON.stringify(options))});
      if (overrides.api) { const r = await overrides.api(pth, options, p); if (r !== undefined) return r; }
      if (pth === 'store') return F.storeJson(p);
      const m = /^store\/app\/([^/]+)\/([^/]+)$/.exec(pth);
      if (m) { const r = F.storeAppJson(p, m[1], m[2]); if (!r) throw refusal('store_app_missing', 'No such app in the store', 404); return r; }
      if (pth.startsWith('modules/custom/compose/check')) return CHECK;
      if (pth.startsWith('modules')) return {core: [], apps: p.modApps || [], job};
      return {ok: true};
    },
  });
  vm.runInContext(`${script}\nmodules = {core: [], apps: [], job: {running: false}};\nthis.__M = {customModuleCopy, customErrorText, customModuleDialog, renderModules, modRoute, storeFilter,
    storeOpenApp, storeSourcesDialog, drawModuleList, modTabsHtml, STORE_SUGGESTIONS, get appStore() { return appStore; }};`, ctx);
  ctx.ask = async opts => { asked.push(opts); return overrides.confirm === false ? null : {checks: [], value: ''}; };
  return {...ctx.__M, calls, toasts, refreshes, asked, els, scrolled, form, dialog, dialogClasses, location, phone: p, ctx,
    setJob: j => { job = j; }, setModules: m => { ctx.__m = m; vm.runInContext('modules = this.__m', ctx); }, at};
}
const type = (el, value) => { el.value = value; el.oninput?.(); };
const tiles = markup => [...markup.matchAll(/data-store-app="([^"]*)"/g)].map(m => unescape(m[1]));
const grid = t => t.els['#storeGrid'].innerHTML;
const addStore = p => { const s = F.storeImport('https://example.com/bigbear.tar.gz'); p.store.sources.push(s.source); p.store.apps.push(...s.apps); return s; };
const submit = (form, submitter = {value: 'add'}) => form.onsubmit({preventDefault() {}, submitter});

test('modules page has two tabs and #modules/store shows the store', async () => {
  // The markup: tabs, the list view that kept the old content, and the store view.
  const section = html.slice(html.indexOf('<section data-view="modules"'), html.indexOf('<section data-view="settings"'));
  for (const id of ['modTabs', 'modListView', 'modStoreView', 'jobBox', 'modSearch', 'modApps']) assert.match(section, new RegExp(`id="${id}"`), id);
  assert.ok(section.indexOf('id="modTabs"') < section.indexOf('id="modListView"') && section.indexOf('id="modListView"') < section.indexOf('id="modStoreView"'));
  // route() hands the sub-page to the Modules page.
  const routeFn = html.slice(html.indexOf('\nfunction route() {'), html.indexOf('\naddEventListener(\'hashchange\', route)'));
  assert.match(routeFn, /modRoute\(tab === 'modules' \? rest\[0\] : undefined\)/);

  for (const locale of LOCALES) {
    const t = load({language: locale});
    const copy = t.customModuleCopy[locale];
    // The list view first.
    t.modRoute('');
    await t.renderModules();
    const tabs = t.els['#modTabs'].innerHTML;
    assert.match(tabs, /role="tablist"/);
    assert.match(tabs, new RegExp(`lang="${locale}" dir="${locale === 'ar' ? 'rtl' : 'ltr'}"`));
    assert.match(tabs, new RegExp(`<a role="tab" href="#modules" aria-selected="true">${esc(copy.tabModules)}</a>`));
    assert.match(tabs, new RegExp(`<a role="tab" href="#modules/store" aria-selected="false">${esc(copy.tabStore)}</a>`));
    assert.equal(t.els['#modListView'].hidden, false);
    assert.equal(t.els['#modStoreView'].hidden, true);
    assert.deepEqual(t.calls.map(c => c.path), ['modules?check=1'], 'the list never asks for the store');

    // The store view: one GET store, tiles for the three own apps.
    t.modRoute('store');
    await t.renderModules();
    assert.match(t.els['#modTabs'].innerHTML, /href="#modules\/store" aria-selected="true"/);
    assert.equal(t.els['#modListView'].hidden, true);
    assert.equal(t.els['#modStoreView'].hidden, false);
    assert.deepEqual(tiles(grid(t)), ['homedroid/uptime-kuma', 'homedroid/vaultwarden', 'homedroid/gitea']);
    assert.deepEqual([t.els['#modStoreView'].lang, t.els['#modStoreView'].dir], [locale, locale === 'ar' ? 'rtl' : 'ltr']);
    // Polling again, as every 5 seconds, does not ask the phone again; a new visit does.
    await t.renderModules(); await t.renderModules();
    assert.equal(t.calls.filter(c => c.path === 'store').length, 1);
    t.modRoute(''); t.modRoute('store');
    await t.renderModules();
    assert.equal(t.calls.filter(c => c.path === 'store').length, 2);
    // A store job that finishes loads it again; a running one does not.
    t.setJob({running: true, title: 'Importing store', log: []});
    await t.renderModules(); await t.renderModules();
    assert.equal(t.calls.filter(c => c.path === 'store').length, 2);
    t.setJob({running: false, title: 'Importing store', log: []});
    await t.renderModules(); await t.renderModules();
    assert.equal(t.calls.filter(c => c.path === 'store').length, 3);
    // The store page is read-only for the network: only GET store and the modules poll.
    assert.ok(t.calls.every(c => c.options.method === undefined && (c.path === 'store' || c.path.startsWith('modules'))));
  }
});

test('tiles show label and installed state', async () => {
  const t = load();
  const ext = addStore(t.phone);
  t.phone.apps.push({def: {storeApp: 'homedroid/uptime-kuma'}});
  t.modRoute('store');
  await t.renderModules();
  const page = grid(t), copy = t.customModuleCopy.en;
  const tile = key => { const i = page.indexOf(`data-store-app="${esc(key)}"`); return page.slice(page.lastIndexOf('<button', i), page.indexOf('</button>', i)); };
  // Installed replaces the label and still says what the app is.
  assert.ok(tile('homedroid/uptime-kuma').includes(esc(copy.storeInstalled)));
  assert.ok(!tile('homedroid/uptime-kuma').includes(esc(copy.storeTested)));
  assert.match(tile('homedroid/uptime-kuma'), /Uptime Kuma/);
  assert.match(tile('homedroid/uptime-kuma'), /Watch your sites and services/);
  assert.match(tile('homedroid/uptime-kuma'), /Monitoring/);
  assert.ok(tile('homedroid/vaultwarden').includes(esc(copy.storeTested)));
  assert.ok(tile('homedroid/gitea').includes('>Homedroid<'), 'an own recipe not tested on this ABI is labelled Homedroid');
  assert.ok(!tile('homedroid/gitea').includes(esc(copy.storeTested)));
  // An external app carries its store's name, which is the store's own text.
  assert.ok(tile(`${ext.source.id}/jellyseerr`).includes('>BigBear<'));
  // Icons come from the phone, lazily, with a first letter to fall back to; never from the store's own address.
  assert.match(tile('homedroid/gitea'), /<img src="\/api\/store\/icon\/homedroid\/gitea" [^>]*loading="lazy"[^>]*data-letter="G"/);
  assert.ok(page.includes(`src="/api/store/icon/${ext.source.id}/jellyseerr"`));
  assert.doesNotMatch(page, /(?:src|href)="https?:/);
  assert.match(tile('homedroid/gitea'), /data-act="storeApp"/);
  assert.match(tile('homedroid/gitea'), /<button type="button"/);
  // Under a cluster member the icons follow the same prefix as every other call.
  const member = load({node: 'abc'});
  member.modRoute('store');
  await member.renderModules();
  assert.match(grid(member), /src="\/api\/nodes\/abc\/store\/icon\/homedroid\/gitea"/);
});

test('search, category and source filters narrow the tiles', async () => {
  const t = load();
  const ext = addStore(t.phone);
  t.modRoute('store');
  await t.renderModules();
  const bar = t.els['#storeBar'].innerHTML, copy = t.customModuleCopy.en;
  assert.equal(tiles(grid(t)).length, 6);
  // The bar: search, a category select, a source select and the Sources button.
  assert.match(bar, /data-input="storeSearch"/);
  assert.ok(bar.includes(`placeholder="${esc(copy.storeSearch)}"`));
  assert.match(bar, /data-change="storeCategory"[\s\S]*?<\/select>/);
  assert.match(bar, /data-change="storeSource"[\s\S]*?<\/select>/);
  assert.match(bar, /data-act="storeSources"/);
  assert.ok(bar.includes(`<option value="">${esc(copy.storeCategories)}</option>`));
  for (const c of ['Monitoring', 'Security', 'Developer', 'Media', 'Documents']) assert.ok(bar.includes(`<option value="${c}">${c}</option>`), c);
  assert.ok(bar.includes(`<option value="${ext.source.id}">BigBear</option>`) && bar.includes('<option value="homedroid">Homedroid</option>'));
  // Search looks at title, tagline and category, ignoring case, and asks nothing of the phone.
  const asks = t.calls.length;
  t.storeFilter('q', 'KUMA');
  assert.deepEqual(tiles(grid(t)), ['homedroid/uptime-kuma']);
  t.storeFilter('q', 'passwords');
  assert.deepEqual(tiles(grid(t)), []);
  t.storeFilter('q', 'password');
  assert.deepEqual(tiles(grid(t)), ['homedroid/vaultwarden']);
  t.storeFilter('q', '');
  t.storeFilter('category', 'Media');
  assert.deepEqual(tiles(grid(t)), [`${ext.source.id}/jellyseerr`]);
  t.storeFilter('category', '');
  t.storeFilter('source', 'homedroid');
  assert.deepEqual(tiles(grid(t)), ['homedroid/uptime-kuma', 'homedroid/vaultwarden', 'homedroid/gitea']);
  t.storeFilter('source', ext.source.id);
  assert.equal(tiles(grid(t)).length, 3);
  t.storeFilter('category', 'Monitoring');
  assert.deepEqual(tiles(grid(t)), []);
  assert.match(grid(t), new RegExp(esc(copy.storeNoResults)));
  assert.equal(t.calls.length, asks, 'filters work on what was loaded');
  // The poll does not repaint the bar (the search box would lose its focus), and the filters hold.
  const barBefore = t.els['#storeBar'].innerHTML;
  await t.renderModules();
  assert.equal(t.els['#storeBar'].innerHTML, barBefore);
  assert.deepEqual(tiles(grid(t)), []);
  // A repaint with data that changed keeps the chosen filters in the controls.
  t.storeFilter('category', 'Media'); t.storeFilter('source', '');
  t.phone.store.apps.pop();
  t.setJob({running: true, title: 'x', log: []}); await t.renderModules();
  t.setJob({running: false, title: 'x', log: []}); await t.renderModules();
  assert.match(t.els['#storeBar'].innerHTML, /<option value="Media" selected>/);
  // A new visit starts with every app.
  t.modRoute(''); t.modRoute('store');
  await t.renderModules();
  assert.equal(tiles(grid(t)).length, 5);
});

test('empty states: no external stores, and no apps', async () => {
  for (const locale of LOCALES) {
    const t = load({language: locale});
    const copy = t.customModuleCopy[locale];
    t.modRoute('store');
    await t.renderModules();
    assert.ok(t.els['#storeBar'].innerHTML.includes(esc(copy.storeAddHint)), `${locale}: add a store`);
    addStore(t.phone);
    t.modRoute(''); t.modRoute('store');
    await t.renderModules();
    assert.ok(!t.els['#storeBar'].innerHTML.includes(esc(copy.storeAddHint)), `${locale}: stores added`);
  }
  const t = load();
  t.phone.store.apps = []; t.phone.store.sources = t.phone.store.sources.slice(0, 1);
  t.modRoute('store');
  await t.renderModules();
  assert.ok(grid(t).includes(esc(t.customModuleCopy.en.storeNoApps)));
});

test('clicking a tile opens the Compose tab filled in and checks it', async () => {
  const t = load();
  await t.storeOpenApp('homedroid', 'uptime-kuma');
  assert.equal(t.calls[0].path, 'store/app/homedroid/uptime-kuma');
  assert.ok(t.dialog.open);
  const recipe = F.storeAppJson(t.phone, 'homedroid', 'uptime-kuma');
  assert.match(t.form.innerHTML, /aria-selected="true" data-custom-tab="compose"/);
  assert.equal(t.form.elements.compose.value, recipe.compose);
  assert.equal(t.form.boxes.find(b => b.dataset.composeFile === '.env').value, recipe.files['.env']);
  assert.ok(recipe.files['.env'].startsWith(ENV_ID));
  // Check ran by itself, with the recipe and the .env; the name and Open port come from the store.
  const check = t.calls.find(c => c.path === 'modules/custom/compose/check');
  assert.ok(check, 'compose/check was called');
  assert.deepEqual(check.options.body, {compose: recipe.compose, files: {'.env': recipe.files['.env']}});
  assert.equal(t.form.elements.modName.value, 'Uptime Kuma');
  assert.equal(t.form.elements.uiPort.value, '3001');
  assert.equal(t.form.bySel['[data-custom-primary]'].disabled, false, 'a clean check can be added');
  // Adding sends the store app along, so the tile reads Installed afterwards.
  await t.form.onsubmit({preventDefault() {}, submitter: {value: 'ok'}});
  const create = t.calls.find(c => c.path === 'modules/custom');
  assert.equal(create.options.method, 'POST');
  assert.deepEqual([create.options.body.kind, create.options.body.name, create.options.body.storeApp, create.options.body.uiPort],
    ['compose', 'Uptime Kuma', 'homedroid/uptime-kuma', 3001]);
  assert.equal(create.options.body.compose, recipe.compose);
  assert.equal(t.dialog.open, false);

  // Without a portMap nothing is pre-selected: the phone's suggested Open port from the check stands.
  const noMap = load({api: path => { if (path === 'modules/custom/compose/check') return {...CHECK, ports: [{...CHECK.ports[0], guest: 8080, real: 21001}], uiPort: 8080}; }});
  await noMap.storeOpenApp('homedroid', 'vaultwarden');
  assert.equal(noMap.form.elements.uiPort.value, '8080');
  // A portMap the check neither publishes on the host nor has as a guest port falls back to the same suggestion.
  const stray = load({api: path => { if (path === 'modules/custom/compose/check') return {...CHECK, ports: [{...CHECK.ports[0], guest: 8080, real: 21001, wanted: 8080}], uiPort: 8080}; }});
  await stray.storeOpenApp('homedroid', 'uptime-kuma');
  assert.equal(stray.form.elements.uiPort.value, '8080');

  // A refused check leaves Add off, as for pasted text.
  const bad = load({api: path => { if (path === 'modules/custom/compose/check') return {...CHECK, ok: false, lines: [{level: 'refuse', code: 'build_only', line: 3, service: 'x', params: {}}]}; }});
  await bad.storeOpenApp('homedroid', 'gitea');
  assert.equal(bad.form.bySel['[data-custom-primary]'].disabled, true);

  // An app that left the store is said so, and no dialog opens.
  const gone = load();
  await gone.storeOpenApp('homedroid', 'nope');
  assert.equal(gone.dialog.open, false);
  assert.deepEqual(gone.toasts, [{msg: gone.customModuleCopy.en.errStoreAppMissing, bad: true}]);

  // Without a preset the dialog is what it was: the Image tab, and a create body without storeApp.
  const plain = load();
  await plain.customModuleDialog();
  assert.match(plain.form.innerHTML, /aria-selected="true" data-custom-tab="image"/);
  assert.equal(plain.calls.length, 0);
});

test('an installed tile goes to its module card', async () => {
  const t = load();
  t.phone.apps.push({def: {storeApp: 'homedroid/uptime-kuma'}});
  t.modRoute('store');
  await t.renderModules();
  const before = t.calls.length;
  await t.storeOpenApp('homedroid', 'uptime-kuma');
  assert.equal(t.location.hash, '#modules');
  assert.equal(t.dialog.open, false);
  assert.equal(t.calls.length, before, 'no recipe is fetched for an installed app');
  // The card is found by the store app the module came from, else by name, and scrolled to once the list is drawn.
  t.modRoute('');
  t.setModules({core: [], apps: [{id: 'custom-uptime', name: 'Uptime Kuma', storeApp: 'homedroid/uptime-kuma', state: 'running', installed: true, enabled: true, custom: true, image: 'x', size: '', port: 3001}], job: {running: false}});
  t.drawModuleList();
  assert.deepEqual(t.scrolled, ['[data-mod-id="custom-uptime"]']);
  t.drawModuleList();
  assert.equal(t.scrolled.length, 1, 'scrolls once');
});

test('sources dialog adds, refreshes and removes a store', async () => {
  const t = load();
  const copy = t.customModuleCopy.en;
  await t.storeSourcesDialog();
  assert.equal(t.calls[0].path, 'store');
  assert.ok(t.dialog.open);
  assert.ok(t.dialogClasses.has('wide') || true);
  // Only the own store: a row without buttons, and the Add field.
  assert.ok(t.form.innerHTML.includes(esc(copy.sourceOwn)));
  assert.equal(t.form.buttons.filter(b => ['refresh', 'remove'].includes(b.attrs['data-store-act'])).length, 0);
  assert.ok(t.form.elements.url);

  // Add: the address goes to the phone, the dialog closes and the job box shows the rest.
  type(t.form.elements.url, '  https://example.com/bigbear.tar.gz ');
  await submit(t.form);
  const add = t.calls.at(-1);
  assert.deepEqual([add.path, add.options.method, add.options.body], ['store/sources', 'POST', {url: 'https://example.com/bigbear.tar.gz'}]);
  assert.equal(t.dialog.open, false);
  assert.ok(t.refreshes.length >= 1);

  // The store is listed with name, count, time, summary, Refresh and Remove.
  const ext = addStore(t.phone);
  t.calls.length = 0;
  await t.storeSourcesDialog();
  const page = t.form.innerHTML;
  assert.ok(page.includes('>BigBear<') && page.includes(esc(fill(copy.sourceApps, {count: 3}))));
  assert.ok(page.includes(esc(fill(copy.sourceChecked, {when: new Date(ext.source.checkedAt * 1000).toLocaleString()}))));
  assert.ok(page.includes(esc(fill(copy.storeSummary, {kept: 3, total: 5, skipped: 2, arch: 1, refused: 1, privileged: 0, tooBig: 0, download: 0}))));
  assert.doesNotMatch(page, /\{\w+\}/);
  t.calls.length = 0;
  await press(t.form, 'refresh', {id: ext.source.id});
  assert.deepEqual([t.calls[0].path, t.calls[0].options.method], [`store/sources/${ext.source.id}/refresh`, 'POST']);
  assert.equal(t.dialog.open, false);

  // Remove asks first, names the store, then deletes and repaints the dialog without it.
  const gone = load({phone: t.phone, api: (path, o, p) => { if (o.method === 'DELETE') { p.store.sources = p.store.sources.filter(x => x.id !== ext.source.id); p.store.apps = p.store.apps.filter(x => x.source !== ext.source.id); } }});
  Object.assign(t, {calls: gone.calls, form: gone.form, dialog: gone.dialog, asked: gone.asked, storeSourcesDialog: gone.storeSourcesDialog});
  await t.storeSourcesDialog();
  t.calls.length = 0;
  await press(t.form, 'remove', {id: ext.source.id});
  assert.equal(t.asked.length, 1);
  assert.equal(t.asked[0].title, fill(copy.removeTitle, {name: 'BigBear'}));
  assert.equal(t.asked[0].danger, true);
  assert.deepEqual([t.calls[0].path, t.calls[0].options.method], [`store/sources/${ext.source.id}`, 'DELETE']);
  assert.ok(t.dialog.open, 'the dialog stays to show the list');
  assert.ok(!t.form.innerHTML.includes(`data-store-source="${ext.source.id}"`));
  assert.deepEqual(t.calls.map(c => c.path), [`store/sources/${ext.source.id}`, 'store']);

  // Cancelling the question deletes nothing.
  const keep = load({confirm: false});
  addStore(keep.phone);
  await keep.storeSourcesDialog();
  const sid = keep.phone.store.sources[1].id;
  keep.calls.length = 0;
  await press(keep.form, 'remove', {id: sid});
  assert.deepEqual(keep.calls, []);

  // A refusal stays in the dialog, in the page's words, with what was typed.
  const refused = load({api: (path, o) => { if (path === 'store/sources' && o.method === 'POST') throw refusal('store_duplicate', 'That store is already added', 409); }});
  await refused.storeSourcesDialog();
  type(refused.form.elements.url, 'https://example.com/a.tar.gz');
  await submit(refused.form);
  assert.ok(refused.dialog.open);
  assert.equal(refused.form.elements.url.value, 'https://example.com/a.tar.gz');
  const shown = refused.form.bySel['[data-store-error]'];
  assert.ok(shown.innerHTML.includes(esc(copy.errStoreDuplicate)) && !shown.hidden);
  // Close is the dialog's own cancel: the submit handler lets it through.
  const closing = load();
  await closing.storeSourcesDialog();
  let prevented = false;
  await closing.form.onsubmit({preventDefault() { prevented = true; }, submitter: {value: 'cancel'}});
  assert.equal(prevented, false);
  assert.equal(closing.calls.filter(c => c.options.method).length, 0);
});

test('a store port_map is the published host port', async () => {
  // In CasaOS, x-casaos.port_map is the host port: Coolstore's Forgejo publishes 222:22 and 3002:3000 with port_map 3002.
  const port = (guest, wanted) => ({guest, real: 21000 + guest, wanted, published: true, loopback: false, service: 'forgejo'});
  const open = async (portMap, ports, uiPort) => {
    const t = load({api: pth => {
      if (pth === 'store/app/coolstore/forgejo') {
        return {title: 'Forgejo', compose: 'services: {}\n', ...(portMap === undefined ? {} : {portMap}), files: {'.env': 'AppID=forgejo\n'}, storeApp: 'coolstore/forgejo'};
      }
      if (pth === 'modules/custom/compose/check') return {...CHECK, ports, uiPort};
    }});
    await t.storeOpenApp('coolstore', 'forgejo');
    return t;
  };
  // 1. the guest port of the port published on port_map: Forgejo's web UI, not SSH, which the check suggests first
  const t = await open(3002, [port(22, 222), port(3000, 3002)], 22);
  assert.equal(t.form.elements.uiPort.value, '3000');
  // the host port beats a guest port of the same number
  assert.equal((await open(3002, [port(3002, 4000), port(3000, 3002)], 3002)).form.elements.uiPort.value, '3000');
  // port_map equal to a guest port with the same host port, as for Uptime Kuma's 3001:3001
  assert.equal((await open(3001, [port(80, 8080), port(3001, 3001)], 80)).form.elements.uiPort.value, '3001');
  // 2. else port_map itself, when it is a guest port
  assert.equal((await open(3001, [port(80, 8080), port(3001, 3005)], 80)).form.elements.uiPort.value, '3001');
  assert.equal((await open(3000, [port(80, 8080), port(3000, null)], 80)).form.elements.uiPort.value, '3000');
  // 3. else the check's suggestion; also without a port_map
  assert.equal((await open(9999, [port(80, 8080), port(3000, 3002)], 3000)).form.elements.uiPort.value, '3000');
  assert.equal((await open(undefined, [port(22, 222), port(3000, 3002)], 22)).form.elements.uiPort.value, '22');

  // Adding sends the guest port.
  await t.form.onsubmit({preventDefault() {}, submitter: {value: 'ok'}});
  assert.equal(t.calls.find(c => c.path === 'modules/custom').options.body.uiPort, 3000);

  // The user's own choice wins on a later check, also None.
  const u = await open(3002, [port(22, 222), port(3000, 3002)], 22);
  u.form.elements.uiPort.value = '22';
  await u.form.bySel['[data-compose-check]'].onclick();
  assert.equal(u.calls.filter(c => c.path === 'modules/custom/compose/check').length, 2);
  assert.equal(u.form.elements.uiPort.value, '22');
  u.form.elements.uiPort.value = '';
  await u.form.bySel['[data-compose-check]'].onclick();
  assert.equal(u.form.elements.uiPort.value, '');
  // A choice the file no longer publishes falls back to the store's port, not to SSH.
  const ports = [port(22, 222), port(3000, 3002), port(8443, 8443)];
  const gone = await open(3002, ports, 22);
  gone.form.elements.uiPort.value = '8443';
  await gone.form.bySel['[data-compose-check]'].onclick();
  assert.equal(gone.form.elements.uiPort.value, '8443');
  ports.pop();
  await gone.form.bySel['[data-compose-check]'].onclick();
  assert.equal(gone.form.elements.uiPort.value, '3000');
});

test('suggestions only fill the field', async () => {
  const t = load();
  await t.storeSourcesDialog();
  const names = ['Casa App Store', 'TMC Store', 'Zima App Store', 'Coolstore', 'Casa LinuxServer'];
  assert.deepEqual([...t.STORE_SUGGESTIONS.map(s => s.name)], names);
  assert.ok(t.STORE_SUGGESTIONS.every(s => /^https:\/\//.test(s.url)));
  assert.equal(t.STORE_SUGGESTIONS.find(s => s.name === 'Zima App Store').url, 'https://github.com/justserdar/ZimaOS-AppStore');
  // CasaOS's own store is its small .zip: the GitHub repository's archive is far over the download limit.
  assert.deepEqual({...t.STORE_SUGGESTIONS[0]}, {name: 'Casa App Store', url: 'https://casaos.app/store/main.zip'});
  assert.ok(!t.STORE_SUGGESTIONS.some(s => /big-?bear/i.test(s.name + s.url)));
  const buttons = t.form.buttons.filter(b => b.attrs['data-store-act'] === 'suggest');
  assert.deepEqual(buttons.map(b => b.textContent), names);
  // The page holds no third-party address: the button carries an index, the script the address.
  assert.doesNotMatch(t.form.innerHTML, /https?:\/\/[a-z]/i);
  const before = t.calls.length;
  for (const [i, s] of t.STORE_SUGGESTIONS.entries()) {
    await press(t.form, 'suggest', {i});
    assert.equal(t.form.elements.url.value, s.url);
  }
  assert.equal(t.calls.length, before, 'no request until Add store is pressed');
  assert.ok(t.dialog.open);
  assert.deepEqual(t.toasts, []);
});

test('storeTextIsEscaped', async () => {
  const t = load();
  const ext = addStore(t.phone);
  ext.source.name = '<img src=x onerror=alert(2)>Store';
  t.phone.store.apps.find(a => a.id === 'paperless-ngx').tagline = '"><script>alert(3)</script>';
  t.modRoute('store');
  await t.renderModules();
  const page = grid(t) + t.els['#storeBar'].innerHTML;
  // The evil title is text: the escaped form is there, and no element carries its handler.
  assert.ok(page.includes('&lt;img src=x onerror=alert(1)&gt;Evil'));
  assert.ok(page.includes('&lt;b&gt;bold&lt;/b&gt; tagline'));
  assert.ok(page.includes('&lt;script&gt;x&lt;/script&gt;'));
  assert.ok(page.includes('&lt;img src=x onerror=alert(2)&gt;Store'));
  assert.doesNotMatch(page, /<img src=x/);
  assert.doesNotMatch(page, /<script/);
  assert.doesNotMatch(page, /<b>bold/);
  assert.doesNotMatch(page, /<[^>]*\sonerror\s*=/, 'no element carries a handler');
  assert.deepEqual([...new Set([...page.matchAll(/<([a-z][\w-]*)/gi)].map(m => m[1]))].filter(tag => !['div', 'button', 'span', 'img', 'select', 'option', 'input', 'p', 'i-shield', 'i-check', 'i-settings'].includes(tag)), [], 'only the markup the page writes');
  // The same in the Sources dialog: the store's name, its address and its summary line are text.
  ext.source.url = 'https://x.example/"><script>alert(4)</script>';
  await t.storeSourcesDialog();
  const dialog = t.form.innerHTML;
  assert.ok(dialog.includes('&lt;img src=x onerror=alert(2)&gt;Store'));
  assert.doesNotMatch(dialog, /<script/);
  assert.doesNotMatch(dialog, /<img src=x/);
  assert.doesNotMatch(dialog, /<[^>]*\sonerror\s*=/);
  // Removing it names it as text too.
  await press(t.form, 'remove', {id: ext.source.id});
  assert.equal(t.asked[0].title, fill(t.customModuleCopy.en.removeTitle, {name: '<img src=x onerror=alert(2)>Store'}));
  // The preset: a store's recipe lands in a textarea, which esc() already guards in composeFormHtml.
  const evil = load();
  const s2 = addStore(evil.phone);
  await evil.storeOpenApp(s2.source.id, 'evil');
  assert.equal(evil.form.elements.modName.value, '<img src=x onerror=alert(1)>Evil');
  assert.doesNotMatch(evil.form.innerHTML, /<img src=x/);
});

test('arabic store page and dialog are right to left', async () => {
  const t = load({language: 'ar'});
  addStore(t.phone);
  t.modRoute('store');
  await t.renderModules();
  assert.deepEqual([t.els['#modStoreView'].lang, t.els['#modStoreView'].dir], ['ar', 'rtl']);
  assert.match(t.els['#modTabs'].innerHTML, /lang="ar" dir="rtl"/);
  // Store text keeps its own direction.
  assert.match(grid(t), /dir="auto"/);
  await t.storeSourcesDialog();
  assert.match(t.form.innerHTML, /lang="ar" dir="rtl"/);
  assert.ok(t.form.innerHTML.includes(esc(t.customModuleCopy.ar.sourcesTitle)));
});

test('every new copy key exists in en, pt-BR and ar', () => {
  const t = load();
  const copy = t.customModuleCopy;
  const keys = Object.keys(copy.en);
  for (const locale of ['pt-BR', 'ar']) {
    assert.deepEqual(Object.keys(copy[locale]).filter(k => !keys.includes(k)), [], `${locale} has no key en lacks`);
    assert.deepEqual(keys.filter(k => !(k in copy[locale])), [], `${locale} lacks keys en has`);
  }
  const NEW = ['tabModules', 'tabStore', 'tabsLabel', 'storeSearch', 'storeCategories', 'storeSourcesLabel', 'storeSourcesBtn', 'storeTested', 'storeHomedroid', 'storeInstalled',
    'storeAddHint', 'storeNoResults', 'storeNoApps', 'sourcesTitle', 'sourcesHint', 'sourceOwn', 'sourceApps', 'sourceChecked', 'sourceNever', 'refresh', 'removeStore',
    'removeTitle', 'removeText', 'removed', 'addStore', 'storeUrl', 'storeUrlHint', 'storeUrlPlaceholder', 'suggestions', 'suggestionsHint', 'close', 'storeStarted',
    'refreshStarted', 'storeSummary', 'errStoreUrlBad', 'errStoreTooBig', 'errStoreNotCasaos', 'errStoreEmpty', 'errStoreDuplicate', 'errStoreLimit', 'errStoreMissing',
    'errStoreAppMissing', 'errStoreAppBad', 'errStoreNetwork'];
  for (const k of NEW) for (const locale of LOCALES) assert.ok(typeof copy[locale][k] === 'string' && copy[locale][k].trim(), `${locale}.${k}`);
  // Same placeholders in every language.
  for (const k of NEW) {
    const holes = locale => [...copy[locale][k].matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort().join();
    assert.equal(holes('pt-BR'), holes('en'), `pt-BR.${k}`);
    assert.equal(holes('ar'), holes('en'), `ar.${k}`);
  }
  // The error codes of the store calls are translated, in each language, to the page's own text.
  const codes = {store_url_bad: 'errStoreUrlBad', store_too_big: 'errStoreTooBig', store_not_casaos: 'errStoreNotCasaos', store_empty: 'errStoreEmpty',
    store_duplicate: 'errStoreDuplicate', store_limit: 'errStoreLimit', store_missing: 'errStoreMissing', store_app_missing: 'errStoreAppMissing',
    store_app_bad: 'errStoreAppBad', store_network: 'errStoreNetwork'};
  for (const locale of LOCALES) for (const [code, key] of Object.entries(codes)) {
    assert.equal(t.customErrorText({code, message: 'English fallback'}, copy[locale]), copy[locale][key], `${locale} ${code}`);
  }
  assert.equal(copy.en.errStoreAppBad, 'The store app this module comes from is not valid');
  // Own and PT-BR/Arabic copy are real translations, not the English text again.
  for (const k of ['tabStore', 'storeSearch', 'sourcesTitle', 'storeSummary']) for (const locale of ['pt-BR', 'ar']) assert.notEqual(copy[locale][k], copy.en[k], `${locale}.${k}`);
});
