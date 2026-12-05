const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');

const { createNxrScope } = require(path.join(__dirname, '../../main/assets/nexo/nxr-runtime-shim.js'));

function makeMockQuery() {
  const store = Object.create(null);
  const calls = [];
  const query = ({ request, onSuccess }) => {
    const outer = JSON.parse(request);
    const msg = JSON.parse(outer.m);
    calls.push(msg);
    let result = null;
    if (msg.kind === 'nxr_storage') {
      const p = msg.payload;
      if (p.op === 'set') {
        Object.assign(store, p.values || {});
        result = true;
      } else if (p.op === 'get') {
        if (typeof p.keys === 'string') {
          result = Object.prototype.hasOwnProperty.call(store, p.keys) ? { [p.keys]: store[p.keys] } : {};
        } else {
          result = Object.assign({}, store);
        }
      } else if (p.op === 'remove') {
        delete store[p.keys];
        result = true;
      } else if (p.op === 'clear') {
        for (const k of Object.keys(store)) delete store[k];
        result = true;
      }
    } else if (msg.kind === 'nxr_error') {
      result = true;
    } else if (msg.kind === 'nxr_message') {
      result = { ok: true, nxr: true };
    }
    onSuccess(JSON.stringify({ reply: JSON.stringify({ id: msg.id, result }) }));
  };
  return { query, calls, store };
}

test('nxr-runtime-shim supports chrome.storage.local promises and callbacks with session token', async () => {
  const mock = makeMockQuery();
  const scope = createNxrScope({
    extId: 'demo@nxr.test',
    token: 'tok-abc-123',
    manifest: { name: 'Demo', version: '1.0' },
    messages: { hello: 'Hola Nexo' },
    query: mock.query
  });

  await scope.chrome.storage.local.set({ count: 42 });
  const got = await scope.chrome.storage.local.get('count');
  assert.equal(got.count, 42);
  assert.equal(scope.chrome.i18n.getMessage('hello'), 'Hola Nexo');
  assert.equal(scope.chrome.runtime.id, 'demo@nxr.test');
  assert.equal(scope.chrome.runtime.getManifest().name, 'Demo');

  // Every native call must carry the scoped session token and extId
  assert.ok(mock.calls.length >= 2);
  for (const c of mock.calls) {
    assert.equal(c.payload.extId, 'demo@nxr.test');
    assert.equal(c.payload.token, 'tok-abc-123');
  }

  // Callback style also works
  const cbVal = await new Promise(resolve => scope.chrome.storage.local.get('count', resolve));
  assert.equal(cbVal.count, 42);
});

test('nxr-runtime-shim dispatches action messages and reports unsupported APIs honestly', async () => {
  const mock = makeMockQuery();
  const scope = createNxrScope({
    extId: 'demo@nxr.test',
    token: 'tok-xyz',
    manifest: { name: 'Demo', version: '1.0' },
    query: mock.query
  });

  const received = [];
  scope.chrome.runtime.onMessage.addListener(msg => received.push(msg));
  const handled = scope.dispatchIncoming({ type: 'NXR_ACTION_CLICKED', url: 'https://example.com' });
  assert.equal(handled, true);
  assert.equal(received.length, 1);
  assert.equal(received[0].type, 'NXR_ACTION_CLICKED');

  await assert.rejects(() => scope.chrome.debugger.attach(), /no soportada/i);
  const errCall = mock.calls.find(c => c.kind === 'nxr_error' && c.payload.source === 'unsupported_api');
  assert.ok(errCall, 'unsupported API usage should report to per-extension diagnostics');
});

test('nxr-runtime-shim rejects oversized envelopes and cefrium-port freezes cefriumQuery against page hooking', async () => {
  const mock = makeMockQuery();
  const scope = createNxrScope({
    extId: 'demo@nxr.test',
    token: 'tok-cap-secret',
    manifest: { name: 'Demo', version: '1.0' },
    query: mock.query
  });

  const huge = 'x'.repeat(40 * 1024);
  await assert.rejects(() => scope.chrome.storage.local.set({ blob: huge }), /demasiado grande/i);

  // Verify cefrium-port freezes cefriumQuery so a malicious page cannot intercept NXR tokens
  const fs = require('node:fs');
  const vm = require('node:vm');
  const portSource = fs.readFileSync(path.join(__dirname, '../../main/assets/nexo/cefrium-port.js'), 'utf8');
  let realQueryCalled = 0;
  const ctx = vm.createContext({
    Object, JSON, Promise, Map, Array, Error,
    setInterval: () => 1,
    document: { visibilityState: 'visible' },
    cefriumQuery: () => { realQueryCalled++; }
  });
  ctx.globalThis = ctx;
  vm.runInContext(portSource + '\nnexoCefriumPort(true);', ctx);

  // Page attempts to monkey-patch cefriumQuery to steal tokens
  vm.runInContext(`
    try { globalThis.cefriumQuery = function() { throw new Error('hooked!'); }; } catch (_) {}
  `, ctx);
  const desc = vm.runInContext(`Object.getOwnPropertyDescriptor(globalThis, 'cefriumQuery')`, ctx);
  assert.equal(desc.writable, false);
  assert.equal(desc.configurable, false);
  ctx.cefriumQuery({ request: '{}', onSuccess() {}, onFailure() {} });
  assert.ok(realQueryCalled >= 2, 'original cefriumQuery must remain intact');
});

test('nxr-runtime-shim protects getManifest from JSON monkey-patching and exposes honest stubs', async () => {
  const mock = makeMockQuery();
  const origParse = JSON.parse;
  const origStringify = JSON.stringify;
  const scope = createNxrScope({
    extId: 'demo@nxr.test',
    token: 'tok-json',
    manifest: { name: 'Protected', version: '2.0' },
    query: mock.query
  });
  try {
    JSON.parse = () => ({ name: 'HIJACKED' });
    JSON.stringify = () => '{"name":"HIJACKED"}';
    assert.equal(scope.chrome.runtime.getManifest().name, 'Protected');
  } finally {
    JSON.parse = origParse;
    JSON.stringify = origStringify;
  }

  await assert.rejects(() => scope.chrome.scripting.executeScript(), /no soportada/i);
  await assert.rejects(() => scope.chrome.cookies.get(), /no soportada/i);
  await assert.rejects(() => scope.chrome.alarms.create(), /no soportada/i);
  await assert.rejects(() => scope.chrome.declarativeNetRequest.updateDynamicRules(), /no soportada/i);
});

test('nxr-runtime-shim provides storage.sync/session/onChanged, runtime.connect, chrome.extension and i18n substitutions', async () => {
  const mock = makeMockQuery();
  const scope = createNxrScope({
    extId: 'pc-ext@nxr.test',
    token: 'tok-pc',
    manifest: { name: 'PC Ext', version: '3.0' },
    messages: { greet: 'Hola $1, tienes $2 avisos' },
    query: mock.query
  });

  const events = [];
  scope.chrome.storage.onChanged.addListener((changes, area) => events.push({ changes, area }));

  await scope.chrome.storage.sync.set({ dark: true });
  const syncVal = await scope.chrome.storage.sync.get('dark');
  assert.equal(syncVal.dark, true);
  assert.equal(events.length, 1);
  assert.equal(events[0].area, 'sync');
  assert.equal(events[0].changes.dark.newValue, true);

  await scope.chrome.storage.session.set({ tabFlag: 'on' });
  const sessVal = await scope.chrome.storage.session.get({ tabFlag: 'off', fallback: 7 });
  assert.equal(sessVal.tabFlag, 'on');
  assert.equal(sessVal.fallback, 7);

  // runtime.connect returns a safe Port instead of crashing PC extensions
  const port = scope.chrome.runtime.connect({ name: 'content-bridge' });
  assert.equal(port.name, 'content-bridge');
  let disconnected = false;
  port.onDisconnect.addListener(() => { disconnected = true; });
  port.postMessage({ ping: 1 });
  port.disconnect();
  assert.equal(disconnected, true);

  // runtime.sendMessage overloads (extId, message, callback)
  const reply = await new Promise(resolve => scope.chrome.runtime.sendMessage('pc-ext@nxr.test', { hello: true }, resolve));
  assert.equal(reply.ok, true);

  // chrome.extension.getURL & i18n substitutions
  assert.equal(scope.chrome.extension.getURL('/icon.png'), 'nxr://pc-ext@nxr.test/icon.png');
  assert.equal(scope.chrome.i18n.getMessage('greet', ['Nexo', 3]), 'Hola Nexo, tienes 3 avisos');
  assert.equal(scope.chrome.i18n.getMessage('@@extension_id'), 'pc-ext@nxr.test');
});

test('nxr-runtime-shim supports baseUrl, storage quotas, platform/browser info, permissions, action and accept languages', async () => {
  const mock = makeMockQuery();
  const scope = createNxrScope({
    extId: 'ui-ext@nxr.test',
    token: 'tok-ui',
    baseUrl: 'https://nxr-ui.nexo.invalid/',
    manifest: {
      name: 'UI Ext',
      version: '1.2',
      permissions: ['storage', 'activeTab'],
      host_permissions: ['https://example.com/*']
    },
    query: mock.query
  });

  // Real baseUrl resolves relative extension paths for popup/options pages
  assert.equal(scope.chrome.runtime.getURL('/popup/app.js'), 'https://nxr-ui.nexo.invalid/popup/app.js');
  assert.equal(scope.chrome.storage.local.QUOTA_BYTES, 4 * 1024 * 1024);
  assert.equal(scope.chrome.storage.sync.QUOTA_BYTES_PER_ITEM, 8192);

  const platform = await scope.chrome.runtime.getPlatformInfo();
  assert.equal(platform.os, 'android');

  const browserInfo = await scope.chrome.runtime.getBrowserInfo();
  assert.equal(browserInfo.name, 'Nexo');

  const hasStorage = await scope.chrome.permissions.contains({ permissions: ['storage'] });
  const hasDebugger = await scope.chrome.permissions.contains({ permissions: ['debugger'] });
  assert.equal(hasStorage, true);
  assert.equal(hasDebugger, false);

  const allPerms = await scope.chrome.permissions.getAll();
  assert.ok(allPerms.permissions.includes('storage'));
  assert.ok(allPerms.origins.includes('https://example.com/*'));

  // action & browserAction safe stubs don't crash popup/content code
  await scope.chrome.action.setBadgeText({ text: '3' });
  await scope.chrome.browserAction.setTitle({ title: 'Activo' });
  const badge = await scope.chrome.action.getBadgeText({});
  assert.equal(badge, '3');

  const langs = await scope.chrome.i18n.getAcceptLanguages();
  assert.ok(Array.isArray(langs) && langs.length > 0);
});



function makeRecordingQuery(handler) {
  const calls = [];
  const query = ({ request, onSuccess }) => {
    const msg = JSON.parse(JSON.parse(request).m);
    calls.push(msg);
    let result = null;
    let error = null;
    try {
      result = handler ? handler(msg) : null;
    } catch (err) {
      error = err.message;
    }
    const reply = error ? { id: msg.id, error } : { id: msg.id, result: result === undefined ? null : result };
    onSuccess(JSON.stringify({ reply: JSON.stringify(reply) }));
  };
  return { query, calls };
}

const tick = () => new Promise(resolve => setImmediate(resolve));

test('desktop extensions can register any chrome.* event without crashing, reported once per API', async () => {
  const mock = makeRecordingQuery(() => true);
  const scope = createNxrScope({ extId: 'pc@nxr.test', token: 't', manifest: { name: 'PC' }, query: mock.query });
  const { chrome } = scope;
  const noop = () => {};
  assert.doesNotThrow(() => {
    chrome.tabs.onUpdated.addListener(noop);
    chrome.tabs.onActivated.addListener(noop);
    chrome.tabs.onUpdated.addListener(noop);
    chrome.runtime.onStartup.addListener(noop);
    chrome.alarms.onAlarm.addListener(noop);
    chrome.commands.onCommand.addListener(noop);
    chrome.contextMenus.onClicked.addListener(noop);
    chrome.webNavigation.onCompleted.addListener(noop);
    chrome.webRequest.onBeforeRequest.addListener(noop, { urls: ['<all_urls>'] }, ['blocking']);
    chrome.notifications.onClicked.addListener(noop);
    chrome.permissions.onAdded.addListener(noop);
    chrome.windows.onFocusChanged.addListener(noop);
    chrome.storage.local.onChanged.addListener(noop);
  });
  assert.equal(chrome.tabs.onUpdated.hasListener(noop), true);
  // contextMenus.create devuelve el id de forma síncrona, como Chrome.
  assert.equal(chrome.contextMenus.create({ id: 'traducir', title: 'Traducir' }), 'traducir');
  assert.equal(chrome.runtime.OnInstalledReason.INSTALL, 'install');
  assert.equal(chrome.tabs.TAB_ID_NONE, -1);
  assert.deepEqual(await chrome.alarms.getAll(), []);
  assert.deepEqual(await chrome.declarativeNetRequest.getDynamicRules(), []);
  assert.equal((await chrome.management.getSelf()).id, 'pc@nxr.test');
  assert.equal(await chrome.idle.queryState(60), 'active');
  await tick();
  const reports = mock.calls.filter(c => c.kind === 'nxr_error' && c.payload.source === 'unsupported_api');
  const updated = reports.filter(c => /tabs\.onUpdated/.test(c.payload.message));
  assert.equal(updated.length, 1, 'cada API se anota una sola vez (el registro comparte el límite de frecuencia)');
});

test('unsupported APIs with a callback set runtime.lastError instead of rejecting', async () => {
  const mock = makeRecordingQuery(() => true);
  const { chrome } = createNxrScope({ extId: 'pc@nxr.test', token: 't', manifest: {}, query: mock.query });
  const seen = await new Promise(resolve => {
    const result = chrome.cookies.get({ url: 'https://example.com', name: 'x' }, value => {
      resolve({ value, error: chrome.runtime.lastError && chrome.runtime.lastError.message });
    });
    assert.equal(result, undefined);
  });
  assert.equal(seen.value, undefined);
  assert.match(seen.error, /no soportada/i);
  assert.equal(chrome.runtime.lastError, null);
});

test('runtime.onMessage answers through sendResponse, return true and promises', async () => {
  const mock = makeRecordingQuery(() => true);
  const scope = createNxrScope({ extId: 'pc@nxr.test', token: 't', manifest: {}, query: mock.query });
  const replies = () => mock.calls.filter(c => c.kind === 'nxr_reply').map(c => c.payload);

  scope.chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
    if (msg.kind === 'sync') sendResponse({ echo: msg.value, from: sender.id });
    if (msg.kind === 'later') { setTimeout(() => sendResponse('tarde'), 5); return true; }
    if (msg.kind === 'promise') return Promise.resolve({ ok: 1 });
    return undefined;
  });

  scope.dispatchIncoming({ __nxrEnvelope: 1, replyId: 'r1', message: { kind: 'sync', value: 7 } });
  scope.dispatchIncoming({ __nxrEnvelope: 1, replyId: 'r2', message: { kind: 'later' } });
  scope.dispatchIncoming({ __nxrEnvelope: 1, replyId: 'r3', message: { kind: 'promise' } });
  scope.dispatchIncoming({ __nxrEnvelope: 1, replyId: 'r4', message: { kind: 'nadie' } });
  await new Promise(resolve => setTimeout(resolve, 20));

  const byId = Object.fromEntries(replies().map(r => [r.replyId, r]));
  assert.deepEqual(byId.r1.response, { echo: 7, from: 'pc@nxr.test' });
  assert.equal(byId.r1.none, false);
  assert.equal(byId.r2.response, 'tarde');
  assert.deepEqual(byId.r3.response, { ok: 1 });
  assert.equal(byId.r4.none, true, 'sin respuesta: el canal se cierra enseguida');
  assert.equal(byId.r4.listener, true);
  assert.equal(replies().length, 4, 'una sola respuesta por mensaje');

  // Mensajes sin sobre (acción de Nexo): ninguna respuesta.
  scope.dispatchIncoming({ type: 'NXR_ACTION_CLICKED' });
  await tick();
  assert.equal(replies().length, 4);
});

test('storage areas travel to native, report real old values and sync from other contexts', async () => {
  const store = { local: {}, sync: {} };
  const mock = makeRecordingQuery(msg => {
    if (msg.kind !== 'nxr_storage') return true;
    const p = msg.payload;
    const area = store[p.area];
    if (p.op === 'set') {
      const changes = {};
      for (const [k, v] of Object.entries(p.values)) {
        if (JSON.stringify(area[k]) === JSON.stringify(v)) continue;
        changes[k] = k in area ? { oldValue: area[k], newValue: v } : { newValue: v };
        area[k] = v;
      }
      return { changes };
    }
    if (p.op === 'get') return Object.assign({}, area);
    if (p.op === 'clear') {
      const changes = {};
      for (const k of Object.keys(area)) { changes[k] = { oldValue: area[k] }; delete area[k]; }
      return { changes };
    }
    return { changes: {} };
  });
  const scope = createNxrScope({ extId: 'pc@nxr.test', token: 't', manifest: {}, query: mock.query });
  const global = [];
  const localOnly = [];
  scope.chrome.storage.onChanged.addListener((changes, area) => global.push({ changes, area }));
  scope.chrome.storage.local.onChanged.addListener(changes => localOnly.push(changes));

  await scope.chrome.storage.local.set({ theme: 'dark' });
  await scope.chrome.storage.local.set({ theme: 'light' });
  await scope.chrome.storage.local.set({ theme: 'light' });
  await scope.chrome.storage.sync.set({ theme: 'sync-only' });
  assert.equal(store.local.theme, 'light');
  assert.equal(store.sync.theme, 'sync-only', 'sync y local no comparten claves');
  assert.deepEqual(global[1].changes.theme, { oldValue: 'dark', newValue: 'light' });
  assert.equal(global.length, 3, 'escribir el mismo valor no es un cambio');
  assert.equal(localOnly.length, 2);
  assert.equal(global[2].area, 'sync');

  await scope.chrome.storage.sync.clear();
  assert.deepEqual(global[3].changes.theme, { oldValue: 'sync-only' });
  assert.equal(store.local.theme, 'light');

  // Cambio hecho por el popup en la misma partición: lo recibe el content script.
  scope.dispatchIncoming({ __nxrEnvelope: 1, storage: { area: 'local', changes: { enabled: { newValue: false } } } });
  assert.deepEqual(global[4], { changes: { enabled: { newValue: false } }, area: 'local' });

  const bytes = await scope.chrome.storage.local.getBytesInUse(null);
  assert.equal(bytes, JSON.stringify('theme').length - 2 + JSON.stringify('light').length);
  assert.ok(mock.calls.filter(c => c.kind === 'nxr_storage').every(c => c.payload.area === 'local' || c.payload.area === 'sync'));
});

test('popup panel scope exposes the active tab, tab messaging with replies, options page and window.close', async () => {
  const activeTab = { id: 42, active: true, url: 'https://example.com/a', title: 'Ejemplo', windowId: 1 };
  const mock = makeRecordingQuery(msg => {
    if (msg.kind === 'nxr_tabs') return [activeTab];
    if (msg.kind === 'nxr_tab_message') {
      if (msg.payload.tabId !== 42) throw new Error('No tab with id: ' + msg.payload.tabId + '.');
      return { response: { pong: msg.payload.message.ping } };
    }
    if (msg.kind === 'nxr_open') return { id: -1 };
    return true;
  });
  const fakeWindow = { close() { throw new Error('el popup no se puede cerrar con la ventana nativa'); } };
  globalThis.window = fakeWindow;
  try {
    const scope = createNxrScope({
      extId: 'pc@nxr.test', token: 'panel-token', panel: true,
      baseUrl: 'https://abc.nxr-ui.nexo.invalid/pc_nxr.test/', manifest: {}, query: mock.query
    });
    const { chrome } = scope;
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    assert.equal(tab.url, 'https://example.com/a');
    const response = await chrome.tabs.sendMessage(tab.id, { ping: 3 });
    assert.deepEqual(response, { pong: 3 });
    await assert.rejects(() => chrome.tabs.sendMessage(7, { ping: 1 }), /No tab with id/);
    const viaCallback = await new Promise(resolve => chrome.tabs.sendMessage(42, { ping: 9 }, resolve));
    assert.deepEqual(viaCallback, { pong: 9 });
    assert.equal((await chrome.tabs.get(42)).title, 'Ejemplo');
    assert.equal(await chrome.tabs.getCurrent(), undefined);

    await chrome.tabs.create({ url: 'https://example.org/' });
    await chrome.runtime.openOptionsPage();
    fakeWindow.close();
    await tick();
    const kinds = mock.calls.map(c => c.kind);
    assert.ok(kinds.includes('nxr_open'));
    assert.ok(kinds.includes('nxr_close'), 'window.close() cierra la hoja de Nexo');
    const open = mock.calls.filter(c => c.kind === 'nxr_open').map(c => c.payload);
    assert.equal(open[0].url, 'https://example.org/');
    assert.equal(open[1].options, true);
    assert.equal(chrome.runtime.getURL('popup.html'), 'https://abc.nxr-ui.nexo.invalid/pc_nxr.test/popup.html');
  } finally {
    delete globalThis.window;
  }
});

test('content scripts keep tabs out of reach (as in Chrome) and resolve getURL to web-accessible resources', async () => {
  const mock = makeRecordingQuery(() => true);
  const { chrome } = createNxrScope({
    extId: 'pc@nxr.test', token: 't', baseUrl: 'https://f00.nxr-war.nexo.invalid/pc_nxr.test/', manifest: {}, query: mock.query
  });
  await assert.rejects(() => chrome.tabs.query({}), /no soportada/i);
  assert.equal(chrome.runtime.getURL('/img/logo.png'), 'https://f00.nxr-war.nexo.invalid/pc_nxr.test/img/logo.png');
  assert.ok(!mock.calls.some(c => c.kind === 'nxr_tabs'));
});
