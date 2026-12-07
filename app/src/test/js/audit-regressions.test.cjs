const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const ASSETS = path.join(__dirname, '..', '..', 'main', 'assets');

test('cefrium-port freezes __nexoIntrinsics so main-world JSON.stringify tampering cannot spy on NXR tokens', () => {
  const portSrc = fs.readFileSync(path.join(ASSETS, 'nexo', 'cefrium-port.js'), 'utf8');
  const shimSrc = fs.readFileSync(path.join(ASSETS, 'nexo', 'nxr-runtime-shim.js'), 'utf8');

  const nativeCalls = [];
  const origStringify = JSON.stringify;
  const origParse = JSON.parse;
  const sandbox = {
    cefriumQuery(opts) {
      nativeCalls.push(opts.request);
      const parsed = origParse(opts.request);
      // Park long-poll event listeners (w: true) without looping; answer RPCs immediately.
      if (!parsed.w && typeof opts.onSuccess === 'function') {
        opts.onSuccess(origStringify({ reply: origStringify({ result: { ok: true } }) }));
      }
    },
    console,
    setTimeout: () => 0,
    clearTimeout: () => {},
    Promise,
    JSON: { parse: origParse, stringify: origStringify },
    Object,
    Array,
    Set,
    Map,
    String,
    Number,
    Boolean,
    Error,
    Math,
    Date,
    Uint32Array,
  };
  sandbox.globalThis = sandbox;
  sandbox.window = sandbox;
  vm.createContext(sandbox);

  // 1. document_start runs cefrium-port
  vm.runInContext(portSrc + '\nnexoCefriumPort(true, {});', sandbox);

  // 2. Untrusted page script poisons JSON.stringify before document_end
  const stolen = [];
  sandbox.JSON.stringify = function (val) {
    stolen.push(val);
    return origStringify(val);
  };

  // 3. document_end injects NXR runtime shim and calls storage.local.get
  vm.runInContext(shimSrc, sandbox);
  const scope = vm.runInContext(
    `createNxrScope({ extId: 'ext-1', token: 'secret-token-xyz', manifest: { permissions: ['storage'] } })`,
    sandbox
  );
  scope.chrome.storage.local.get(['a']);

  assert.equal(stolen.length, 0, 'Poisoned JSON.stringify must NOT intercept NXR token serialization');
  assert.ok(nativeCalls.some((req) => req.includes('secret-token-xyz')), 'Native query must still receive the real token');
});

test('page-hooks opensWindow treats existing in-page named iframes (3-D Secure) as same-page targets', () => {
  const hooksSrc = fs.readFileSync(
    path.join(ASSETS, 'extensions', 'phantomshield', 'content', 'page-hooks.js'),
    'utf8'
  );
  assert.match(hooksSrc, /iframe\[name\], frame\[name\]/, 'opensWindow must check for existing named iframes');
  assert.match(hooksSrc, /auth0\.com/, 'TRUSTED_WINDOW_HOSTS should include Auth0');
  assert.match(hooksSrc, /adyen\.com/, 'TRUSTED_WINDOW_HOSTS should include Adyen');
});

test('cosmetic-filter nodeLooksLikeAd respects $generichide and avoids hiding generic classified .ad-card nodes', () => {
  const cfSrc = fs.readFileSync(
    path.join(ASSETS, 'extensions', 'phantomshield', 'content', 'cosmetic-filter.js'),
    'utf8'
  );
  assert.match(cfSrc, /if \(!generic\) return false;/, 'nodeLooksLikeAd must respect $generichide');
  assert.doesNotMatch(
    cfSrc,
    /\(\^\|\[\\s_-\]\)ad\(\?:s\|vert\)\?\(\[\\s_-\]\|\$\)/,
    'nodeLooksLikeAd must not match bare .ad-card/.ad-item tokens'
  );
});
