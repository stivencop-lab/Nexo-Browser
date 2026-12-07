/*
 * NXR Runtime Shim: construye un ámbito `chrome`/`browser` acotado para un
 * content script de extensión instalada en Nexo sobre Cefrium.
 *
 * Seguridad:
 * - No expone SecretStore, BrowserPrefs ni APIs nativas del navegador.
 * - Cada llamada `nxr_storage` / `nxr_message` / `nxr_error` lleva el token
 *   privado de la sesión (solo presente dentro de este cierre) y el `extId`;
 *   el lado nativo valida token, origen verificado por Chromium y permisos.
 * - No usa eval() ni Function().
 *
 * Compatibilidad con extensiones de escritorio:
 * - Todo `chrome.*` habitual existe: lo que Cefrium no ofrece responde como
 *   Chrome cuando falla (`runtime.lastError` o promesa rechazada) y sus eventos
 *   (`tabs.onUpdated`, `alarms.onAlarm`...) aceptan oyentes sin dispararse, así
 *   un script no se rompe por un `TypeError` al registrar un evento.
 * - `runtime.onMessage` admite `sendResponse`, `return true` y promesas.
 * - En el panel (popup/opciones, `config.panel`): `tabs.query`/`get`,
 *   `tabs.sendMessage` con respuesta, `tabs.create`/`update`,
 *   `runtime.openOptionsPage` y `window.close()`.
 */
function createNxrScope(config) {
  'use strict';
  const extId = String(config && config.extId || '');
  const token = String(config && config.token || '');
  const baseUrl = (config && typeof config.baseUrl === 'string' && config.baseUrl) ? config.baseUrl.replace(/\/+$/, '') + '/' : ('nxr://' + extId + '/');
  const manifest = (config && config.manifest && typeof config.manifest === 'object') ? config.manifest : {};
  const messages = (config && config.messages && typeof config.messages === 'object') ? config.messages : {};
  const frozen = (globalThis.__nexoIntrinsics && typeof globalThis.__nexoIntrinsics === 'object')
    ? globalThis.__nexoIntrinsics
    : null;
  const queryFn = (config && typeof config.query === 'function')
    ? config.query
    : (frozen && typeof frozen.query === 'function'
      ? frozen.query
      : (typeof globalThis.cefriumQuery === 'function' ? globalThis.cefriumQuery : null));
  const jsonStringify = (frozen && typeof frozen.jsonStringify === 'function') ? frozen.jsonStringify : JSON.stringify;
  const jsonParse = (frozen && typeof frozen.jsonParse === 'function') ? frozen.jsonParse : JSON.parse;
  const objectAssign = (frozen && typeof frozen.objectAssign === 'function') ? frozen.objectAssign : Object.assign;
  const createNullObj = (frozen && typeof frozen.createNullObj === 'function') ? frozen.createNullObj : Object.create;
  const PromiseCtor = (frozen && typeof frozen.Promise === 'function') ? frozen.Promise : Promise;
  const MAX_ENVELOPE_CHARS = 32 * 1024;
  const isPanel = Boolean(config && config.panel);
  const NO_RECEIVER = 'Could not establish connection. Receiving end does not exist.';

  let nextCallId = 1;
  const messageListeners = [];
  const connectListeners = [];
  const installedListeners = [];
  const actionClickedListeners = [];
  const storageChangedListeners = [];
  const areaChangedListeners = { local: [], sync: [], session: [], managed: [] };
  const sessionStore = createNullObj(null);
  const reportedApis = new Set();

  function callNative(kind, payload) {
    return new PromiseCtor(function(resolve, reject) {
      if (!queryFn) {
        reject(new Error('Canal NXR no disponible.'));
        return;
      }
      const id = nextCallId++;
      let envelope;
      try {
        const inner = objectAssign(createNullObj(null), payload || {});
        inner.extId = extId;
        inner.token = token;
        const msg = createNullObj(null);
        msg.id = id;
        msg.kind = kind;
        msg.payload = inner;
        envelope = jsonStringify(msg);
      } catch (err) {
        reject(err);
        return;
      }
      if (envelope.length > MAX_ENVELOPE_CHARS) {
        reject(new Error('Mensaje NXR demasiado grande.'));
        return;
      }
      try {
        const req = createNullObj(null);
        req.m = envelope;
        req.s = -1;
        const opts = createNullObj(null);
        opts.request = jsonStringify(req);
        opts.onSuccess = function(raw) {
          try {
            const parsed = typeof raw === 'string' && raw ? jsonParse(raw) : null;
            const replyText = parsed && typeof parsed.reply === 'string' ? parsed.reply : null;
            const reply = replyText ? jsonParse(replyText) : null;
            if (reply && reply.error) {
              reject(new Error(String(reply.error)));
            } else {
              resolve(reply ? reply.result : null);
            }
          } catch (err) {
            reject(err);
          }
        };
        opts.onFailure = function(code, msg) {
          reject(new Error(String(msg || code || 'Error NXR')));
        };
        queryFn(opts);
      } catch (err) {
        reject(err);
      }
    });
  }

  function reportError(source, err) {
    const text = err && err.message ? String(err.message) : String(err || 'Error desconocido');
    callNative('nxr_error', { source: String(source || 'script'), message: text.slice(0, 400) }).catch(function() {});
  }

  /** Una sola entrada de diagnóstico por API (el registro comparte el límite de frecuencia). */
  function reportUnsupported(apiName) {
    if (reportedApis.has(apiName)) return;
    reportedApis.add(apiName);
    reportError('unsupported_api', 'API no soportada por NXR sobre Cefrium: ' + apiName);
  }

  function withOptionalCallback(promise, callback) {
    if (typeof callback === 'function') {
      promise.then(
        function(result) {
          runtime.lastError = null;
          try { callback(result); } catch (err) { reportError('callback', err); }
        },
        function(err) {
          runtime.lastError = { message: err && err.message ? String(err.message) : String(err) };
          try { callback(undefined); } catch (cbErr) { reportError('callback', cbErr); }
          runtime.lastError = null;
        }
      );
      return undefined;
    }
    return promise;
  }

  /** Separa el callback final (estilo Chrome) del resto de argumentos. */
  function splitArgs(argsLike) {
    const args = Array.prototype.slice.call(argsLike);
    const callback = args.length > 0 && typeof args[args.length - 1] === 'function' ? args.pop() : undefined;
    return { args: args, callback: callback };
  }

  /** Método que siempre responde [value] (`fn(...args, callback?)`). */
  function resolvedWith(value) {
    return function() {
      const parts = splitArgs(arguments);
      const result = typeof value === 'function' ? value.apply(null, parts.args) : value;
      return withOptionalCallback(Promise.resolve(result), parts.callback);
    };
  }

  function makeEventTarget(list) {
    return Object.freeze({
      addListener: function(fn) {
        if (typeof fn === 'function' && !list.includes(fn)) list.push(fn);
      },
      removeListener: function(fn) {
        const idx = list.indexOf(fn);
        if (idx >= 0) list.splice(idx, 1);
      },
      hasListener: function(fn) {
        return list.includes(fn);
      },
      hasListeners: function() {
        return list.length > 0;
      }
    });
  }

  /** Evento que Cefrium nunca dispara: acepta oyentes (no rompe el script) y lo anota una vez. */
  function inertEvent(apiName) {
    const list = [];
    const target = makeEventTarget(list);
    return Object.freeze({
      addListener: function(fn) {
        reportUnsupported(apiName);
        target.addListener(fn);
      },
      removeListener: target.removeListener,
      hasListener: target.hasListener,
      hasListeners: target.hasListeners,
      addRules: function(_rules, cb) { reportUnsupported(apiName); if (typeof cb === 'function') cb([]); },
      removeRules: function(_ids, cb) { if (typeof cb === 'function') cb(); },
      getRules: function(_ids, cb) { if (typeof cb === 'function') cb([]); }
    });
  }

  function unsupportedStub(apiName) {
    return function() {
      const msg = 'API no soportada por NXR sobre Cefrium: ' + apiName;
      reportUnsupported(apiName);
      const parts = splitArgs(arguments);
      return withOptionalCallback(Promise.reject(new Error(msg)), parts.callback);
    };
  }

  function emitStorageChanges(changes, areaName) {
    if (!changes || typeof changes !== 'object' || Object.keys(changes).length === 0) return;
    const perArea = areaChangedListeners[areaName] || [];
    for (const fn of perArea.slice()) {
      try { fn(changes); } catch (err) { reportError('storage.onChanged', err); }
    }
    for (const fn of storageChangedListeners.slice()) {
      try {
        fn(changes, areaName);
      } catch (err) {
        reportError('storage.onChanged', err);
      }
    }
  }

  function keyList(keys) {
    return Array.isArray(keys) ? keys : (typeof keys === 'string' ? [keys] : []);
  }

  function nativeChanges(result, fallback) {
    return result && typeof result === 'object' && result.changes && typeof result.changes === 'object'
      ? result.changes
      : fallback;
  }

  function byteLength(value) {
    try { return unescape(encodeURIComponent(jsonStringify(value))).length; } catch (_) { return 0; }
  }

  function createPersistentStorageArea(areaName) {
    const isSync = areaName === 'sync';
    function native(op, extra) {
      const payload = objectAssign(createNullObj(null), extra || {});
      payload.op = op;
      payload.area = areaName;
      return callNative('nxr_storage', payload);
    }
    const area = {
      QUOTA_BYTES: isSync ? 102400 : 4194304,
      QUOTA_BYTES_PER_ITEM: isSync ? 8192 : 524288,
      MAX_ITEMS: isSync ? 512 : 2048,
      MAX_WRITE_OPERATIONS_PER_HOUR: 1800,
      MAX_WRITE_OPERATIONS_PER_MINUTE: 120,
      get: function(keys, callback) {
        let actualKeys = keys;
        let cb = callback;
        if (typeof keys === 'function') {
          cb = keys;
          actualKeys = null;
        }
        return withOptionalCallback(
          native('get', { keys: actualKeys == null ? null : actualKeys }).then(function(r) {
            return (r && typeof r === 'object') ? r : {};
          }),
          cb
        );
      },
      getKeys: function(callback) {
        return withOptionalCallback(area.get(null).then(function(all) { return Object.keys(all); }), callback);
      },
      set: function(items, callback) {
        if (!items || typeof items !== 'object') {
          return withOptionalCallback(Promise.resolve(), callback);
        }
        return withOptionalCallback(
          native('set', { values: items }).then(function(r) {
            const fallback = {};
            for (const k of Object.keys(items)) {
              fallback[k] = { newValue: items[k] };
            }
            emitStorageChanges(nativeChanges(r, fallback), areaName);
            return undefined;
          }),
          callback
        );
      },
      remove: function(keys, callback) {
        return withOptionalCallback(
          native('remove', { keys: keys }).then(function(r) {
            const fallback = {};
            for (const k of keyList(keys)) fallback[k] = {};
            emitStorageChanges(nativeChanges(r, fallback), areaName);
            return undefined;
          }),
          callback
        );
      },
      clear: function(callback) {
        return withOptionalCallback(
          native('clear').then(function(r) {
            emitStorageChanges(nativeChanges(r, {}), areaName);
            return undefined;
          }),
          callback
        );
      },
      getBytesInUse: function(keys, callback) {
        let actualKeys = keys;
        let cb = callback;
        if (typeof keys === 'function') {
          cb = keys;
          actualKeys = null;
        }
        return withOptionalCallback(
          area.get(actualKeys == null ? null : actualKeys).then(function(values) {
            let total = 0;
            for (const k of Object.keys(values)) total += byteLength(k) - 2 + byteLength(values[k]);
            return total;
          }),
          cb
        );
      },
      setAccessLevel: resolvedWith(undefined),
      onChanged: makeEventTarget(areaChangedListeners[areaName])
    };
    return Object.freeze(area);
  }

  const storageLocal = createPersistentStorageArea('local');
  const storageSync = createPersistentStorageArea('sync');

  function pickSession(actualKeys) {
    const out = {};
    if (actualKeys == null) {
      Object.assign(out, sessionStore);
    } else if (typeof actualKeys === 'string') {
      if (Object.prototype.hasOwnProperty.call(sessionStore, actualKeys)) out[actualKeys] = sessionStore[actualKeys];
    } else if (Array.isArray(actualKeys)) {
      for (const k of actualKeys) {
        if (Object.prototype.hasOwnProperty.call(sessionStore, k)) out[k] = sessionStore[k];
      }
    } else if (typeof actualKeys === 'object') {
      for (const k of Object.keys(actualKeys)) {
        out[k] = Object.prototype.hasOwnProperty.call(sessionStore, k) ? sessionStore[k] : actualKeys[k];
      }
    }
    return out;
  }

  const storageSession = Object.freeze({
    QUOTA_BYTES: 10485760,
    get: function(keys, callback) {
      let actualKeys = keys;
      let cb = callback;
      if (typeof keys === 'function') {
        cb = keys;
        actualKeys = null;
      }
      return withOptionalCallback(Promise.resolve(pickSession(actualKeys)), cb);
    },
    getKeys: function(callback) {
      return withOptionalCallback(Promise.resolve(Object.keys(sessionStore)), callback);
    },
    set: function(items, callback) {
      if (items && typeof items === 'object') {
        const changes = {};
        for (const k of Object.keys(items)) {
          const oldValue = sessionStore[k];
          sessionStore[k] = items[k];
          changes[k] = { oldValue: oldValue, newValue: items[k] };
        }
        emitStorageChanges(changes, 'session');
      }
      return withOptionalCallback(Promise.resolve(undefined), callback);
    },
    remove: function(keys, callback) {
      const changes = {};
      for (const k of keyList(keys)) {
        if (Object.prototype.hasOwnProperty.call(sessionStore, k)) {
          changes[k] = { oldValue: sessionStore[k] };
          delete sessionStore[k];
        }
      }
      emitStorageChanges(changes, 'session');
      return withOptionalCallback(Promise.resolve(undefined), callback);
    },
    clear: function(callback) {
      const changes = {};
      for (const k of Object.keys(sessionStore)) {
        changes[k] = { oldValue: sessionStore[k] };
        delete sessionStore[k];
      }
      emitStorageChanges(changes, 'session');
      return withOptionalCallback(Promise.resolve(undefined), callback);
    },
    getBytesInUse: function(keys, callback) {
      let actualKeys = keys;
      let cb = callback;
      if (typeof keys === 'function') {
        cb = keys;
        actualKeys = null;
      }
      const values = pickSession(actualKeys == null ? null : actualKeys);
      let total = 0;
      for (const k of Object.keys(values)) total += byteLength(k) - 2 + byteLength(values[k]);
      return withOptionalCallback(Promise.resolve(total), cb);
    },
    setAccessLevel: resolvedWith(undefined),
    onChanged: makeEventTarget(areaChangedListeners.session)
  });

  // Políticas empresariales: no existen en Nexo; Chrome responde un objeto vacío.
  const storageManaged = Object.freeze({
    get: function(keys, callback) {
      const cb = typeof keys === 'function' ? keys : callback;
      const defaults = keys && typeof keys === 'object' && !Array.isArray(keys) ? objectAssign({}, keys) : {};
      return withOptionalCallback(Promise.resolve(defaults), cb);
    },
    getBytesInUse: resolvedWith(0),
    onChanged: makeEventTarget(areaChangedListeners.managed)
  });

  function resolveUrl(path) {
    const raw = String(path || '');
    if (/^[a-z][a-z0-9+.-]*:/i.test(raw)) return raw;
    return baseUrl + raw.replace(/^\/+/, '');
  }

  function createSafePort(name) {
    const portMessageListeners = [];
    const portDisconnectListeners = [];
    let disconnected = false;
    const port = {
      name: String(name || ''),
      sender: { id: extId },
      onMessage: makeEventTarget(portMessageListeners),
      onDisconnect: makeEventTarget(portDisconnectListeners),
      postMessage: function(msg) {
        if (disconnected) return;
        callNative('nxr_message', { message: msg == null ? null : msg, port: port.name }).catch(function() {});
      },
      disconnect: function() {
        if (disconnected) return;
        disconnected = true;
        for (const fn of portDisconnectListeners.slice()) {
          try { fn(port); } catch (err) { reportError('port.onDisconnect', err); }
        }
      }
    };
    return port;
  }

  const runtimeEnums = Object.freeze({
    OnInstalledReason: Object.freeze({ INSTALL: 'install', UPDATE: 'update', CHROME_UPDATE: 'chrome_update', SHARED_MODULE_UPDATE: 'shared_module_update' }),
    OnRestartRequiredReason: Object.freeze({ APP_UPDATE: 'app_update', OS_UPDATE: 'os_update', PERIODIC: 'periodic' }),
    PlatformOs: Object.freeze({ ANDROID: 'android', CROS: 'cros', LINUX: 'linux', MAC: 'mac', OPENBSD: 'openbsd', WIN: 'win', FUCHSIA: 'fuchsia' }),
    PlatformArch: Object.freeze({ ARM: 'arm', ARM64: 'arm64', X86_32: 'x86-32', X86_64: 'x86-64', MIPS: 'mips', MIPS64: 'mips64', RISCV64: 'riscv64' }),
    ContextType: Object.freeze({ TAB: 'TAB', POPUP: 'POPUP', BACKGROUND: 'BACKGROUND', OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT', SIDE_PANEL: 'SIDE_PANEL', DEVELOPER_TOOLS: 'DEVELOPER_TOOLS' })
  });

  const runtime = {
    id: extId,
    lastError: null,
    getManifest: function() {
      return jsonParse(jsonStringify(manifest));
    },
    getURL: resolveUrl,
    getPlatformInfo: function(callback) {
      return withOptionalCallback(
        Promise.resolve({ os: 'android', arch: 'arm', nacl_arch: 'arm' }),
        callback
      );
    },
    getBrowserInfo: function(callback) {
      return withOptionalCallback(
        Promise.resolve({ name: 'Nexo', vendor: 'Nexo', version: '5.0', buildID: 'cefrium-0.22.0' }),
        callback
      );
    },
    sendMessage: function() {
      const args = Array.prototype.slice.call(arguments);
      let callback;
      if (args.length > 0 && typeof args[args.length - 1] === 'function') {
        callback = args.pop();
      }
      // Soporta (message), (message, options) y (extensionId, message, options).
      const message = (args.length >= 2 && typeof args[0] === 'string') ? args[1] : args[0];
      return withOptionalCallback(
        callNative('nxr_message', { message: message == null ? null : message }),
        callback
      );
    },
    connect: function(extIdOrInfo, connectInfo) {
      const info = (typeof extIdOrInfo === 'object' && extIdOrInfo) ? extIdOrInfo : (connectInfo || {});
      return createSafePort(info.name || '');
    },
    openOptionsPage: function(callback) {
      const opened = isPanel
        ? callNative('nxr_open', { options: true }).then(function() { return undefined; })
        : Promise.reject(new Error('Abre las opciones desde la ficha de la extensión en Nexo.'));
      return withOptionalCallback(opened, callback);
    },
    setUninstallURL: resolvedWith(undefined),
    requestUpdateCheck: resolvedWith(function() { return { status: 'no_update' }; }),
    getContexts: resolvedWith(function() {
      return [{ contextType: isPanel ? 'POPUP' : 'TAB', contextId: '', tabId: -1, windowId: -1, frameId: 0, incognito: false }];
    }),
    reload: function() { reportUnsupported('runtime.reload'); },
    restart: function() { reportUnsupported('runtime.restart'); },
    connectNative: unsupportedStub('runtime.connectNative'),
    sendNativeMessage: unsupportedStub('runtime.sendNativeMessage'),
    getBackgroundPage: unsupportedStub('runtime.getBackgroundPage'),
    getPackageDirectoryEntry: unsupportedStub('runtime.getPackageDirectoryEntry'),
    onMessage: makeEventTarget(messageListeners),
    onConnect: makeEventTarget(connectListeners),
    onInstalled: makeEventTarget(installedListeners),
    onStartup: inertEvent('runtime.onStartup'),
    onSuspend: inertEvent('runtime.onSuspend'),
    onSuspendCanceled: inertEvent('runtime.onSuspendCanceled'),
    onUpdateAvailable: inertEvent('runtime.onUpdateAvailable'),
    onRestartRequired: inertEvent('runtime.onRestartRequired'),
    onMessageExternal: inertEvent('runtime.onMessageExternal'),
    onConnectExternal: inertEvent('runtime.onConnectExternal'),
    onUserScriptMessage: inertEvent('runtime.onUserScriptMessage')
  };
  objectAssign(runtime, runtimeEnums);

  const extensionLegacy = Object.freeze({
    getURL: resolveUrl,
    inIncognitoContext: false,
    isAllowedIncognitoAccess: resolvedWith(false),
    isAllowedFileSchemeAccess: resolvedWith(false),
    getBackgroundPage: function() { return null; },
    getViews: function() { return []; },
    sendMessage: function() { return runtime.sendMessage.apply(runtime, arguments); },
    sendRequest: function() { return runtime.sendMessage.apply(runtime, arguments); },
    onMessage: runtime.onMessage,
    onRequest: runtime.onMessage
  });

  const grantedPerms = Array.isArray(manifest.permissions) ? manifest.permissions.slice() : [];
  const grantedOrigins = Array.isArray(manifest.host_permissions) ? manifest.host_permissions.slice() : [];
  const permissionsApi = Object.freeze({
    contains: function(req, callback) {
      const wantedPerms = req && Array.isArray(req.permissions) ? req.permissions : [];
      const wantedOrigins = req && Array.isArray(req.origins) ? req.origins : [];
      const permsOk = wantedPerms.every(function(p) { return grantedPerms.includes(p); });
      const originsOk = wantedOrigins.length === 0 || grantedOrigins.includes('<all_urls>') ||
        wantedOrigins.every(function(o) { return grantedOrigins.includes(o); });
      return withOptionalCallback(Promise.resolve(permsOk && originsOk), callback);
    },
    getAll: function(callback) {
      return withOptionalCallback(
        Promise.resolve({ permissions: grantedPerms.slice(), origins: grantedOrigins.slice() }),
        callback
      );
    },
    request: function(req, callback) {
      return permissionsApi.contains(req, callback);
    },
    remove: resolvedWith(false),
    addHostAccessRequest: resolvedWith(undefined),
    removeHostAccessRequest: resolvedWith(undefined),
    onAdded: inertEvent('permissions.onAdded'),
    onRemoved: inertEvent('permissions.onRemoved')
  });

  let actionBadgeText = '';
  let actionTitle = String(manifest.name || '');
  let actionPopup = '';
  let actionEnabled = true;
  const actionApi = Object.freeze({
    setBadgeText: function(details, cb) {
      if (details && details.text != null) actionBadgeText = String(details.text);
      return withOptionalCallback(Promise.resolve(), cb);
    },
    getBadgeText: function(_details, cb) {
      if (typeof _details === 'function') { cb = _details; }
      return withOptionalCallback(Promise.resolve(actionBadgeText), cb);
    },
    setBadgeBackgroundColor: function(_details, cb) { return withOptionalCallback(Promise.resolve(), cb); },
    getBadgeBackgroundColor: resolvedWith(function() { return [0, 0, 0, 0]; }),
    setBadgeTextColor: resolvedWith(undefined),
    getBadgeTextColor: resolvedWith(function() { return [255, 255, 255, 255]; }),
    setTitle: function(details, cb) {
      if (details && details.title != null) actionTitle = String(details.title);
      return withOptionalCallback(Promise.resolve(), cb);
    },
    getTitle: function(_details, cb) {
      if (typeof _details === 'function') { cb = _details; }
      return withOptionalCallback(Promise.resolve(actionTitle), cb);
    },
    setIcon: function(_details, cb) { return withOptionalCallback(Promise.resolve(), cb); },
    setPopup: function(details, cb) {
      if (details && details.popup != null) actionPopup = String(details.popup);
      return withOptionalCallback(Promise.resolve(), cb);
    },
    getPopup: resolvedWith(function() { return actionPopup; }),
    enable: resolvedWith(function() { actionEnabled = true; }),
    disable: resolvedWith(function() { actionEnabled = false; }),
    isEnabled: resolvedWith(function() { return actionEnabled; }),
    show: resolvedWith(function() { actionEnabled = true; }),
    hide: resolvedWith(function() { actionEnabled = false; }),
    openPopup: unsupportedStub('action.openPopup'),
    getUserSettings: resolvedWith(function() { return { isOnToolbar: true }; }),
    onClicked: makeEventTarget(actionClickedListeners),
    onUserSettingsChanged: inertEvent('action.onUserSettingsChanged')
  });

  const i18n = Object.freeze({
    getMessage: function(key, substitutions) {
      const k = String(key || '');
      if (k === '@@extension_id') return extId;
      if (k === '@@ui_locale') return i18n.getUILanguage().replace('-', '_');
      if (k === '@@bidi_dir') return 'ltr';
      if (k === '@@bidi_reversed_dir') return 'rtl';
      if (k === '@@bidi_start_edge') return 'left';
      if (k === '@@bidi_end_edge') return 'right';
      const entry = messages[k];
      if (typeof entry !== 'string') return '';
      if (substitutions == null) return entry;
      const list = Array.isArray(substitutions) ? substitutions : [substitutions];
      return entry.replace(/\$([1-9])/g, function(match, idx) {
        const i = Number(idx) - 1;
        return i < list.length && list[i] != null ? String(list[i]) : match;
      });
    },
    getUILanguage: function() {
      return (typeof navigator !== 'undefined' && navigator.language) ? navigator.language : 'es';
    },
    getAcceptLanguages: function(callback) {
      const langs = (typeof navigator !== 'undefined' && Array.isArray(navigator.languages) && navigator.languages.length)
        ? navigator.languages.slice()
        : [i18n.getUILanguage()];
      return withOptionalCallback(Promise.resolve(langs), callback);
    },
    detectLanguage: resolvedWith(function() { return { isReliable: false, languages: [] }; })
  });

  // --- Pestañas: reales en el panel (pestaña activa), como en Chrome no existen en content scripts ---
  function sanitizeTab(raw) {
    return raw && typeof raw === 'object' ? raw : null;
  }

  function panelTabs(queryInfo) {
    return callNative('nxr_tabs', { op: 'query', query: queryInfo && typeof queryInfo === 'object' ? queryInfo : {} })
      .then(function(list) { return Array.isArray(list) ? list.map(sanitizeTab).filter(Boolean) : []; });
  }

  function tabsSendMessage(tabId, message) {
    return callNative('nxr_tab_message', { tabId: Number(tabId), message: message == null ? null : message })
      .then(function(r) { return r && typeof r === 'object' && 'response' in r ? r.response : undefined; });
  }

  const tabEvents = {
    onActivated: inertEvent('tabs.onActivated'),
    onAttached: inertEvent('tabs.onAttached'),
    onCreated: inertEvent('tabs.onCreated'),
    onDetached: inertEvent('tabs.onDetached'),
    onHighlighted: inertEvent('tabs.onHighlighted'),
    onMoved: inertEvent('tabs.onMoved'),
    onRemoved: inertEvent('tabs.onRemoved'),
    onReplaced: inertEvent('tabs.onReplaced'),
    onUpdated: inertEvent('tabs.onUpdated'),
    onZoomChange: inertEvent('tabs.onZoomChange'),
    TAB_ID_NONE: -1,
    TAB_INDEX_NONE: -1
  };

  const tabsApi = Object.freeze(objectAssign(isPanel ? {
    query: function(queryInfo, callback) {
      const cb = typeof queryInfo === 'function' ? queryInfo : callback;
      return withOptionalCallback(panelTabs(typeof queryInfo === 'function' ? {} : queryInfo), cb);
    },
    get: function(tabId, callback) {
      return withOptionalCallback(panelTabs({}).then(function(list) {
        const tab = list.find(function(t) { return t.id === Number(tabId); });
        if (!tab) throw new Error('No tab with id: ' + tabId + '.');
        return tab;
      }), callback);
    },
    getCurrent: resolvedWith(undefined),
    sendMessage: function(tabId, message, options, callback) {
      const cb = typeof options === 'function' ? options : callback;
      return withOptionalCallback(tabsSendMessage(tabId, message), cb);
    },
    create: function(props, callback) {
      const url = props && props.url != null ? String(props.url) : '';
      return withOptionalCallback(callNative('nxr_open', { url: url }), callback);
    },
    update: function(tabId, props, callback) {
      let details = props;
      let cb = callback;
      if (typeof tabId === 'object' && tabId) { details = tabId; cb = props; }
      const url = details && details.url != null ? String(details.url) : '';
      if (!url) return withOptionalCallback(panelTabs({}).then(function(list) { return list[0]; }), cb);
      return withOptionalCallback(callNative('nxr_open', { url: url, replace: true }), cb);
    },
    reload: function() {
      const parts = splitArgs(arguments);
      return withOptionalCallback(callNative('nxr_tabs', { op: 'reload' }).then(function() { return undefined; }), parts.callback);
    },
    connect: function(_tabId, info) { return createSafePort(info && info.name || ''); },
    remove: unsupportedStub('tabs.remove'),
    duplicate: unsupportedStub('tabs.duplicate'),
    executeScript: unsupportedStub('tabs.executeScript'),
    insertCSS: unsupportedStub('tabs.insertCSS'),
    captureVisibleTab: unsupportedStub('tabs.captureVisibleTab'),
    detectLanguage: unsupportedStub('tabs.detectLanguage'),
    getZoom: resolvedWith(1),
    setZoom: unsupportedStub('tabs.setZoom'),
    highlight: unsupportedStub('tabs.highlight'),
    move: unsupportedStub('tabs.move'),
    discard: unsupportedStub('tabs.discard'),
    goBack: unsupportedStub('tabs.goBack'),
    goForward: unsupportedStub('tabs.goForward'),
    group: unsupportedStub('tabs.group'),
    ungroup: unsupportedStub('tabs.ungroup')
  } : {
    query: unsupportedStub('tabs.query'),
    get: unsupportedStub('tabs.get'),
    getCurrent: resolvedWith(undefined),
    create: unsupportedStub('tabs.create'),
    update: unsupportedStub('tabs.update'),
    reload: unsupportedStub('tabs.reload'),
    remove: unsupportedStub('tabs.remove'),
    sendMessage: unsupportedStub('tabs.sendMessage'),
    connect: function(_tabId, info) { reportUnsupported('tabs.connect'); return createSafePort(info && info.name || ''); },
    executeScript: unsupportedStub('tabs.executeScript'),
    insertCSS: unsupportedStub('tabs.insertCSS'),
    captureVisibleTab: unsupportedStub('tabs.captureVisibleTab')
  }, tabEvents));

  const windowsApi = Object.freeze({
    WINDOW_ID_NONE: -1,
    WINDOW_ID_CURRENT: -2,
    get: resolvedWith(function() { return { id: 1, focused: true, incognito: false, type: 'normal', state: 'maximized', alwaysOnTop: false }; }),
    getCurrent: resolvedWith(function() { return { id: 1, focused: true, incognito: false, type: 'normal', state: 'maximized', alwaysOnTop: false }; }),
    getLastFocused: resolvedWith(function() { return { id: 1, focused: true, incognito: false, type: 'normal', state: 'maximized', alwaysOnTop: false }; }),
    getAll: resolvedWith(function() { return [{ id: 1, focused: true, incognito: false, type: 'normal', state: 'maximized', alwaysOnTop: false }]; }),
    create: isPanel
      ? function(data, callback) {
        const url = data && data.url != null ? String(Array.isArray(data.url) ? data.url[0] : data.url) : '';
        return withOptionalCallback(callNative('nxr_open', { url: url }).then(function() { return { id: 1, focused: true }; }), callback);
      }
      : unsupportedStub('windows.create'),
    update: resolvedWith(function() { return { id: 1, focused: true }; }),
    remove: unsupportedStub('windows.remove'),
    onCreated: inertEvent('windows.onCreated'),
    onRemoved: inertEvent('windows.onRemoved'),
    onFocusChanged: inertEvent('windows.onFocusChanged'),
    onBoundsChanged: inertEvent('windows.onBoundsChanged')
  });

  const menusApi = Object.freeze({
    ACTION_MENU_TOP_LEVEL_LIMIT: 6,
    create: function(props, callback) {
      reportUnsupported('contextMenus.create');
      if (typeof callback === 'function') {
        runtime.lastError = null;
        try { callback(); } catch (err) { reportError('callback', err); }
      }
      return props && props.id != null ? props.id : 0;
    },
    update: resolvedWith(undefined),
    remove: resolvedWith(undefined),
    removeAll: resolvedWith(undefined),
    onClicked: inertEvent('contextMenus.onClicked'),
    onShown: inertEvent('contextMenus.onShown'),
    onHidden: inertEvent('contextMenus.onHidden')
  });

  const alarmsApi = Object.freeze({
    create: unsupportedStub('alarms.create'),
    get: resolvedWith(undefined),
    getAll: resolvedWith(function() { return []; }),
    clear: unsupportedStub('alarms.clear'),
    clearAll: resolvedWith(true),
    onAlarm: inertEvent('alarms.onAlarm')
  });

  const api = Object.freeze({
    runtime: runtime,
    extension: extensionLegacy,
    permissions: permissionsApi,
    action: actionApi,
    browserAction: actionApi,
    pageAction: actionApi,
    storage: Object.freeze({
      local: storageLocal,
      sync: storageSync,
      session: storageSession,
      managed: storageManaged,
      onChanged: makeEventTarget(storageChangedListeners),
      AccessLevel: Object.freeze({ TRUSTED_CONTEXTS: 'TRUSTED_CONTEXTS', TRUSTED_AND_UNTRUSTED_CONTEXTS: 'TRUSTED_AND_UNTRUSTED_CONTEXTS' })
    }),
    i18n: i18n,
    tabs: tabsApi,
    windows: windowsApi,
    scripting: Object.freeze({
      executeScript: unsupportedStub('scripting.executeScript'),
      insertCSS: unsupportedStub('scripting.insertCSS'),
      removeCSS: unsupportedStub('scripting.removeCSS'),
      registerContentScripts: unsupportedStub('scripting.registerContentScripts'),
      updateContentScripts: unsupportedStub('scripting.updateContentScripts'),
      unregisterContentScripts: resolvedWith(undefined),
      getRegisteredContentScripts: resolvedWith(function() { return []; }),
      ExecutionWorld: Object.freeze({ ISOLATED: 'ISOLATED', MAIN: 'MAIN' })
    }),
    alarms: alarmsApi,
    contextMenus: menusApi,
    menus: menusApi,
    commands: Object.freeze({
      getAll: resolvedWith(function() { return []; }),
      onCommand: inertEvent('commands.onCommand')
    }),
    notifications: Object.freeze({
      create: unsupportedStub('notifications.create'),
      update: resolvedWith(false),
      clear: resolvedWith(false),
      getAll: resolvedWith(function() { return {}; }),
      getPermissionLevel: resolvedWith('denied'),
      onClicked: inertEvent('notifications.onClicked'),
      onClosed: inertEvent('notifications.onClosed'),
      onButtonClicked: inertEvent('notifications.onButtonClicked'),
      onShowSettings: inertEvent('notifications.onShowSettings')
    }),
    cookies: Object.freeze({
      get: unsupportedStub('cookies.get'),
      getAll: unsupportedStub('cookies.getAll'),
      set: unsupportedStub('cookies.set'),
      remove: unsupportedStub('cookies.remove'),
      getAllCookieStores: resolvedWith(function() { return []; }),
      onChanged: inertEvent('cookies.onChanged')
    }),
    webNavigation: Object.freeze({
      getFrame: unsupportedStub('webNavigation.getFrame'),
      getAllFrames: unsupportedStub('webNavigation.getAllFrames'),
      onBeforeNavigate: inertEvent('webNavigation.onBeforeNavigate'),
      onCommitted: inertEvent('webNavigation.onCommitted'),
      onDOMContentLoaded: inertEvent('webNavigation.onDOMContentLoaded'),
      onCompleted: inertEvent('webNavigation.onCompleted'),
      onErrorOccurred: inertEvent('webNavigation.onErrorOccurred'),
      onHistoryStateUpdated: inertEvent('webNavigation.onHistoryStateUpdated'),
      onReferenceFragmentUpdated: inertEvent('webNavigation.onReferenceFragmentUpdated'),
      onTabReplaced: inertEvent('webNavigation.onTabReplaced'),
      onCreatedNavigationTarget: inertEvent('webNavigation.onCreatedNavigationTarget')
    }),
    declarativeNetRequest: Object.freeze({
      MAX_NUMBER_OF_DYNAMIC_RULES: 30000,
      MAX_NUMBER_OF_SESSION_RULES: 5000,
      GUARANTEED_MINIMUM_STATIC_RULES: 30000,
      updateDynamicRules: unsupportedStub('declarativeNetRequest.updateDynamicRules'),
      updateSessionRules: unsupportedStub('declarativeNetRequest.updateSessionRules'),
      updateEnabledRulesets: unsupportedStub('declarativeNetRequest.updateEnabledRulesets'),
      getDynamicRules: resolvedWith(function() { return []; }),
      getSessionRules: resolvedWith(function() { return []; }),
      getEnabledRulesets: resolvedWith(function() {
        const list = manifest && Array.isArray(manifest.rulesets) ? manifest.rulesets : [];
        return list.slice();
      }),
      getAvailableStaticRuleCount: resolvedWith(30000),
      isRegexSupported: resolvedWith(function() { return { isSupported: false, reason: 'syntaxError' }; }),
      setExtensionActionOptions: resolvedWith(undefined),
      onRuleMatchedDebug: inertEvent('declarativeNetRequest.onRuleMatchedDebug')
    }),
    webRequest: Object.freeze({
      onBeforeRequest: inertEvent('webRequest.onBeforeRequest'),
      onBeforeSendHeaders: inertEvent('webRequest.onBeforeSendHeaders'),
      onSendHeaders: inertEvent('webRequest.onSendHeaders'),
      onHeadersReceived: inertEvent('webRequest.onHeadersReceived'),
      onAuthRequired: inertEvent('webRequest.onAuthRequired'),
      onResponseStarted: inertEvent('webRequest.onResponseStarted'),
      onBeforeRedirect: inertEvent('webRequest.onBeforeRedirect'),
      onCompleted: inertEvent('webRequest.onCompleted'),
      onErrorOccurred: inertEvent('webRequest.onErrorOccurred'),
      handlerBehaviorChanged: resolvedWith(undefined)
    }),
    downloads: Object.freeze({
      download: unsupportedStub('downloads.download'),
      search: resolvedWith(function() { return []; }),
      onCreated: inertEvent('downloads.onCreated'),
      onChanged: inertEvent('downloads.onChanged'),
      onDeterminingFilename: inertEvent('downloads.onDeterminingFilename')
    }),
    sidePanel: Object.freeze({
      open: unsupportedStub('sidePanel.open'),
      setOptions: resolvedWith(undefined),
      getOptions: resolvedWith(function() { return { enabled: false }; }),
      setPanelBehavior: resolvedWith(undefined),
      getPanelBehavior: resolvedWith(function() { return { openPanelOnActionClick: false }; })
    }),
    offscreen: Object.freeze({
      createDocument: unsupportedStub('offscreen.createDocument'),
      closeDocument: resolvedWith(undefined),
      hasDocument: resolvedWith(false),
      Reason: Object.freeze({ DOM_PARSER: 'DOM_PARSER', CLIPBOARD: 'CLIPBOARD', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK', BLOBS: 'BLOBS', LOCAL_STORAGE: 'LOCAL_STORAGE' })
    }),
    management: Object.freeze({
      getSelf: resolvedWith(function() {
        return {
          id: extId, name: String(manifest.name || ''), shortName: String(manifest.name || ''),
          version: String(manifest.version || ''), description: String(manifest.description || ''),
          enabled: true, installType: 'normal', type: 'extension', mayDisable: true, offlineEnabled: true,
          permissions: grantedPerms.slice(), hostPermissions: grantedOrigins.slice()
        };
      }),
      getAll: unsupportedStub('management.getAll'),
      onInstalled: inertEvent('management.onInstalled'),
      onUninstalled: inertEvent('management.onUninstalled'),
      onEnabled: inertEvent('management.onEnabled'),
      onDisabled: inertEvent('management.onDisabled')
    }),
    idle: Object.freeze({
      queryState: resolvedWith('active'),
      setDetectionInterval: function() {},
      getAutoLockDelay: resolvedWith(0),
      onStateChanged: inertEvent('idle.onStateChanged')
    }),
    history: Object.freeze({
      search: unsupportedStub('history.search'),
      onVisited: inertEvent('history.onVisited'),
      onVisitRemoved: inertEvent('history.onVisitRemoved')
    }),
    bookmarks: Object.freeze({
      search: unsupportedStub('bookmarks.search'),
      getTree: unsupportedStub('bookmarks.getTree'),
      onCreated: inertEvent('bookmarks.onCreated'),
      onRemoved: inertEvent('bookmarks.onRemoved'),
      onChanged: inertEvent('bookmarks.onChanged')
    }),
    debugger: Object.freeze({ attach: unsupportedStub('debugger.attach'), onEvent: inertEvent('debugger.onEvent'), onDetach: inertEvent('debugger.onDetach') }),
    proxy: Object.freeze({ settings: Object.freeze({ set: unsupportedStub('proxy.settings.set'), get: unsupportedStub('proxy.settings.get'), clear: resolvedWith(undefined) }), onProxyError: inertEvent('proxy.onProxyError') })
  });

  /**
   * Entrega un mensaje de la hoja NXR (popup/opciones) o de Nexo. Acepta el mensaje tal cual
   * o el sobre `{__nxrEnvelope: 1, message, replyId, sender}` con respuesta, y los cambios de
   * almacenamiento de otro contexto `{__nxrEnvelope: 1, storage: {area, changes}}`.
   */
  function dispatchIncoming(detail) {
    let message = detail;
    let replyId = null;
    let sender = { id: extId };
    if (detail && typeof detail === 'object' && detail.__nxrEnvelope === 1) {
      if (detail.storage && typeof detail.storage === 'object') {
        const area = String(detail.storage.area || 'local');
        if (area === 'local' || area === 'sync') emitStorageChanges(detail.storage.changes, area);
        return true;
      }
      message = detail.message;
      replyId = typeof detail.replyId === 'string' && detail.replyId ? detail.replyId : null;
      if (detail.sender && typeof detail.sender === 'object') sender = objectAssign({ id: extId }, detail.sender);
    }
    let handled = false;
    let pending = false;
    let responded = false;
    function respond(value) {
      if (responded) return;
      responded = true;
      if (!replyId) return;
      const payload = createNullObj(null);
      payload.replyId = replyId;
      payload.none = value === undefined;
      payload.listener = handled;
      payload.response = value === undefined ? null : value;
      callNative('nxr_reply', payload).catch(function() {});
    }
    for (const fn of messageListeners.slice()) {
      let result;
      try {
        result = fn(message, sender, respond);
        handled = true;
      } catch (err) {
        reportError('onMessage', err);
        continue;
      }
      if (result === true) {
        pending = true;
      } else if (result && typeof result.then === 'function') {
        pending = true;
        result.then(function(value) { respond(value); }, function(err) {
          reportError('onMessage', err);
          respond(undefined);
        });
      }
    }
    if (!pending) respond(undefined);
    return handled;
  }

  if (isPanel && typeof window !== 'undefined') {
    // Los popups de Chrome se cierran con window.close(); aquí cierra la hoja de Nexo.
    try {
      window.close = function() { callNative('nxr_close', {}).catch(function() {}); };
    } catch (_) {}
  }

  return Object.freeze({
    chrome: api,
    browser: api,
    reportError: reportError,
    dispatchIncoming: dispatchIncoming
  });
}

if (typeof module !== 'undefined' && module.exports) {
  module.exports = { createNxrScope: createNxrScope };
}
