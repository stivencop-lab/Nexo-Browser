/*
 * Nexo Dark Engine — motor oscuro temprano e híbrido para páginas web.
 *
 * - Corre desde `document_start`: si Chromium anuncia `prefers-color-scheme: dark`,
 *   pinta un lienzo oscuro temprano antes del primer render para minimizar el destello blanco.
 * - Detecta páginas con modo oscuro nativo (`color-scheme: dark`, atributos de tema oscuro
 *   o luminancia de fondo < 0.35) y evita forzar filtros innecesarios.
 * - Motor híbrido: CSS ligero de Nexo con exclusión segura de medios, canvas, SVG,
 *   editores de código/texto, PDF, formularios y marcos de autenticación/pago; con
 *   Dark Reader opcional bajo demanda si la estrategia lo permite.
 * - Sin `eval`, sin duplicación de `<style>` en SPA, reversible sin recargar la página.
 */
(function (rootScope) {
  "use strict";

  const EARLY_STYLE_ID = "nexo-dark-early";
  const ENGINE_STYLE_ID = "nexo-dark-engine";
  const SHIELD_STYLE_ID = "nexo-dark-shield";
  const META_ATTR = "data-nexo-dark-meta";
  // Política síncrona que Nexo inyecta en document_start (ver DarkEngine.bootScript).
  const BOOT_KEY = "__nexoDarkBoot";
  const BOOT_HOOK = "__nexoDarkBootHook";
  const DR_HANDOFF_MAX_MS = 450;

  const SAFE_BACKGROUND = /^#[0-9a-f]{6}$/i;
  const DARK_CLASSES = ["dark", "dark-mode", "darkmode", "dark-theme", "theme-dark", "night-mode", "nightmode"];
  const MEDIA_EXCLUSION = "img,picture,video,canvas,svg,iframe,embed,object,[contenteditable=\"true\"],.monaco-editor,.CodeMirror,.cm-editor,.ProseMirror,.ql-editor,.StripeElement,[data-payment],embed[type=\"application/pdf\"]";

  function parseColor(value) {
    const match = /rgba?\(([^)]+)\)/.exec(String(value || ""));
    if (!match) return null;
    const parts = match[1].split(/[ ,/]+/).filter(Boolean).map(Number);
    if (parts.length < 3 || parts.slice(0, 3).some(n => !Number.isFinite(n))) return null;
    const a = parts.length > 3 && Number.isFinite(parts[3]) ? parts[3] : 1;
    return { r: parts[0], g: parts[1], b: parts[2], a };
  }

  function luminance(color) {
    if (!color) return 1;
    return (0.2126 * color.r + 0.7152 * color.g + 0.0722 * color.b) / 255;
  }

  function isPdfDocument(doc) {
    try {
      if (!doc) return false;
      if (String(doc.contentType || "").toLowerCase().includes("pdf")) return true;
      const body = doc.body;
      if (body && body.children && body.children.length === 1) {
        const first = body.children[0];
        if (first && String(first.tagName || "").toUpperCase() === "EMBED" &&
            String(first.type || "").toLowerCase().includes("pdf")) {
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  function hasExternalStylesheets(doc) {
    try {
      if (!doc || typeof doc.querySelectorAll !== "function") return false;
      const links = doc.querySelectorAll('link[rel~="stylesheet"][href]');
      return Boolean(links && links.length > 0);
    } catch (_) {
      return false;
    }
  }

  function hasDarkReaderOutput(doc) {
    try {
      if (!doc || typeof doc.querySelectorAll !== "function") return false;
      const nodes = doc.querySelectorAll("style.darkreader--sync,style.darkreader--cors,style.darkreader--inline");
      if (!nodes || !nodes.length) return false;
      for (let i = 0; i < nodes.length; i++) {
        if (String(nodes[i].textContent || "").trim().length > 40) return true;
      }
    } catch (_) {}
    return false;
  }

  /** Detecta si la página ya declara o dibuja un tema oscuro nativo. */
  function detectNativeDark(doc, win, suspendOwn) {
    try {
      if (!doc) return false;
      const root = doc.documentElement;
      const meta = doc.querySelector && doc.querySelector('meta[name="color-scheme"]');
      const scheme = String((meta && !meta.hasAttribute(META_ATTR) && meta.content) || "").toLowerCase();
      if (/\bdark\b/.test(scheme) && !/\blight\b/.test(scheme)) return true;

      if (root) {
        const themeAttr = (
          String(root.getAttribute && (root.getAttribute("data-theme") || root.getAttribute("data-color-mode") || root.getAttribute("data-bs-theme")) || "")
        ).toLowerCase();
        if (themeAttr === "dark" || themeAttr === "night" || themeAttr === "dim") return true;
      }
      // Clases de tema oscuro activas (Tailwind `html.dark`, `body.dark-mode`, `theme-dark`…), solo tokens exactos.
      for (const el of [root, doc.body]) {
        const list = el && el.classList;
        if (!list || typeof list.contains !== "function") continue;
        if (DARK_CLASSES.some(name => list.contains(name))) return true;
      }

      const getStyle = (win && typeof win.getComputedStyle === "function") ? win.getComputedStyle : globalThis.getComputedStyle;
      if (typeof getStyle === "function") {
        // Suspender temporalmente nuestras propias capas (adoptedStyleSheets + <style> + atributos)
        // en el mismo turno síncrono de JS para que el compositor jamás pinte blanco ni haya falsos positivos.
        const earlyEl = doc.getElementById ? doc.getElementById(EARLY_STYLE_ID) : null;
        const engineEl = doc.getElementById ? doc.getElementById(ENGINE_STYLE_ID) : null;
        const shieldEl = doc.getElementById ? doc.getElementById(SHIELD_STYLE_ID) : null;
        const hadEarlyAttr = Boolean(root && root.getAttribute && root.getAttribute("data-nexo-dark-early") !== null);
        const hadCssAttr = Boolean(root && root.getAttribute && root.getAttribute("data-nexo-dark-css") !== null);
        const prevEarlyDisabled = earlyEl ? earlyEl.disabled : undefined;
        const prevEngineDisabled = engineEl ? engineEl.disabled : undefined;
        const prevShieldDisabled = shieldEl ? shieldEl.disabled : undefined;
        const restoreOwn = typeof suspendOwn === "function" ? suspendOwn(true) : null;
        try {
          if (earlyEl) earlyEl.disabled = true;
          if (engineEl) engineEl.disabled = true;
          if (shieldEl) shieldEl.disabled = true;
          if (hadEarlyAttr && root.removeAttribute) root.removeAttribute("data-nexo-dark-early");
          if (hadCssAttr && root.removeAttribute) root.removeAttribute("data-nexo-dark-css");
          const candidates = [doc.body, root];
          if (doc.querySelector) {
            const appRoot = doc.querySelector("main,#app,#root,#__next,[role=\"main\"]");
            if (appRoot) candidates.push(appRoot);
          }
          for (const el of candidates) {
            if (!el) continue;
            const computed = getStyle(el);
            if (!computed) continue;
            const color = parseColor(computed.backgroundColor);
            if (!color || color.a < 0.5) continue;
            return luminance(color) < 0.35;
          }
        } finally {
          if (hadEarlyAttr && root.setAttribute) root.setAttribute("data-nexo-dark-early", "true");
          if (hadCssAttr && root.setAttribute) root.setAttribute("data-nexo-dark-css", "true");
          if (earlyEl && prevEarlyDisabled !== undefined) earlyEl.disabled = prevEarlyDisabled;
          else if (earlyEl) earlyEl.disabled = false;
          if (engineEl && prevEngineDisabled !== undefined) engineEl.disabled = prevEngineDisabled;
          else if (engineEl) engineEl.disabled = false;
          if (shieldEl && prevShieldDisabled !== undefined) shieldEl.disabled = prevShieldDisabled;
          else if (shieldEl) shieldEl.disabled = false;
          if (typeof restoreOwn === "function") restoreOwn();
        }
      }
    } catch (_) {}
    return false;
  }

  function buildEarlyCss(bg, text) {
    return [
      `:root,html,html[data-nexo-dark-early="true"]{color-scheme:dark !important;background-color:${bg} !important;color:${text} !important;}`,
      `body,html[data-nexo-dark-early="true"] body{background-color:${bg} !important;color:${text} !important;}`
    ].join("\n");
  }

  /**
   * Escudo anti-destello desde el milisegundo 0 (antes del primer pintado y durante la carga
   * de hojas externas de Dark Reader): neutraliza fondos blancos en contenedores estructurales
   * usando `background-color` (sin borrar `background-image` ni invertir medios/canvas/SVG).
   */
  function buildShieldCss(bg, surface, text) {
    const border = bg === "#000000" ? "#262626" : "#273248";
    const linkColor = "#8ab4f8";
    return [
      `:root,html,body{color-scheme:dark !important;background-color:${bg} !important;color:${text} !important;}`,
      `:where(main,article,section,header,footer,nav,aside,div,ul,ol,li,dl,dd,dt,table,thead,tbody,tfoot,tr,td,th,form,fieldset,dialog):not(${MEDIA_EXCLUSION}){background-color:${bg} !important;color:${text} !important;border-color:${border} !important;}`,
      `:where(p,span,h1,h2,h3,h4,h5,h6,label,blockquote,small,strong,em,b,i,figcaption,summary){color:${text} !important;}`,
      `:where(a[href]){color:${linkColor} !important;}`,
      `:where(input,textarea,select,button):not([type="checkbox"]):not([type="radio"]):not([type="color"]){background-color:${surface} !important;color:${text} !important;border-color:${border} !important;}`,
      `:where(${MEDIA_EXCLUSION}){filter:none !important;}`
    ].join("\n");
  }

  function buildNexoCss(bg, surface, text) {
    const border = bg === "#000000" ? "#262626" : "#273248";
    const inputBg = bg === "#000000" ? "#111111" : "#182235";
    const linkColor = "#8ab4f8";
    const visitedColor = "#c58af9";
    return [
      `html[data-nexo-dark-css="true"]{color-scheme:dark !important;background-color:${bg} !important;color:${text} !important;}`,
      `html[data-nexo-dark-css="true"] body{background-color:${bg} !important;color:${text} !important;}`,
      `html[data-nexo-dark-css="true"] :where(main,article,section,header,footer,nav,aside,div,p,ul,ol,li,table,tr,td,th,blockquote,dd,dt,dl){border-color:${border};}`,
      `html[data-nexo-dark-css="true"] :where(main,article,section,header,footer,nav,aside,table,tr,td,th,dialog){background-color:transparent !important;color:inherit;}`,
      `html[data-nexo-dark-css="true"] :where(a[href]){color:${linkColor};}`,
      `html[data-nexo-dark-css="true"] :where(a[href]:visited){color:${visitedColor};}`,
      `html[data-nexo-dark-css="true"] :where(input,textarea,select,button):not([type="checkbox"]):not([type="radio"]):not([type="color"]){background-color:${inputBg};color:${text};border-color:${border};}`,
      `html[data-nexo-dark-css="true"] :where(pre,code){background-color:${surface};color:${text};border-color:${border};}`,
      /* Exclusiones seguras: nunca invertir ni romper medios, canvas, SVG, editores, PDF ni widgets de pago/auth. */
      `html[data-nexo-dark-css="true"] :where(${MEDIA_EXCLUSION}){filter:none !important;}`
    ].join("\n");
  }

  /**
   * ¿Basta la capa CSS ligera o hace falta Dark Reader? Se mide con la capa CSS
   * ligera puesta (suspendiendo el escudo temprano para ver los colores reales
   * de los contenedores): si quedan bloques grandes con fondo claro opaco
   * (tarjetas, cabeceras, tablas) o mucho texto oscuro explícito (ilegible sobre
   * fondo oscuro), la página necesita la adaptación profunda.
   */
  function needsDeepAdaptation(doc, win, suspendShield) {
    const restoreShield = typeof suspendShield === "function" ? suspendShield() : null;
    try {
      const body = doc && doc.body;
      if (!body || typeof body.querySelectorAll !== "function") return false;
      const getStyle = (win && typeof win.getComputedStyle === "function") ? win.getComputedStyle.bind(win) : null;
      if (!getStyle) return false;
      const vw = Number(win.innerWidth) || 0;
      const vh = Number(win.innerHeight) || 0;
      const viewportArea = Math.max(1, vw * vh);
      const nodes = body.querySelectorAll(DEEP_SAMPLE_SELECTOR);
      const limit = Math.min(nodes.length || 0, DEEP_SAMPLE_LIMIT);
      let lightArea = 0;
      let textSamples = 0;
      let darkText = 0;
      for (let i = 0; i < limit; i++) {
        const el = nodes[i];
        const computed = getStyle(el);
        if (!computed) continue;
        const bg = parseColor(computed.backgroundColor);
        if (bg && bg.a >= 0.8 && luminance(bg) > 0.75 && typeof el.getBoundingClientRect === "function" && vw && vh) {
          const r = el.getBoundingClientRect();
          const w = Math.max(0, Math.min(r.right, vw) - Math.max(r.left, 0));
          const h = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
          lightArea += w * h;
          if (lightArea / viewportArea > 0.12) return true;
        }
        if (textSamples < 160 && !el.childElementCount && String(el.textContent || "").trim().length > 2) {
          textSamples++;
          const fg = parseColor(computed.color);
          if (fg && fg.a > 0.5 && luminance(fg) < 0.3) darkText++;
        }
      }
      return textSamples >= 8 && darkText / textSamples > 0.25;
    } catch (_) {
      // Ante la duda, la adaptación completa: mejor legible que rápido.
      return true;
    } finally {
      if (typeof restoreShield === "function") restoreShield();
    }
  }

  const DEEP_SAMPLE_SELECTOR = "main,article,section,header,nav,aside,footer,div,table,form,ul,li,p,span,a,h1,h2,h3,h4,td,label,button";
  const DEEP_SAMPLE_LIMIT = 600;
  // Atributos con los que los sitios cambian su propio tema (los de Nexo no están: no se autoactiva).
  const THEME_ATTRIBUTES = ["class", "style", "data-theme", "data-color-mode", "data-bs-theme", "data-mode", "theme", "dark"];
  const MAX_THEME_REASSESS = 12;

  function createController(env) {
    const doc = (env && env.document) || (typeof document !== "undefined" ? document : null);
    const win = (env && env.window) || (typeof window !== "undefined" ? window : globalThis);
    const loadDarkReader = (env && env.loadDarkReader) || null;
    const getDarkReader = (env && env.getDarkReader) || (() => (typeof DarkReader !== "undefined" ? DarkReader : null));

    const state = {
      want: false,
      background: "#0c1222",
      surface: "#151d30",
      text: "#e8e6e3",
      oled: false,
      strategy: "hybrid",
      mode: "auto",
      excluded: false,
      activeEngine: "none", // "none" | "native" | "css" | "dark_reader"
      earlyActive: false,
      shieldActive: false,
      domHooked: false,
      // Configuración síncrona de Nexo (document_start): ya no hace falta adivinar con prefers-color-scheme.
      booted: false,
      signature: "",
      // La decisión «página ya oscura» se toma sin capas propias y sin Dark Reader activo.
      assessed: false,
      deep: false,
      reassessments: 0
    };
    let themeObserver = null;
    let themeTimer = 0;
    let rootObserver = null;
    let handoffTimer = 0;
    let handoffChecks = 0;
    let configRevision = 0;
    let darkReaderLoad = null;
    let scheduledRevision = -1;

    // Hojas construidas (adoptedStyleSheets): funcionan antes de que exista `<html>` y sortean cualquier CSP.
    const adoptedSheets = { early: null, shield: null, engine: null };

    function supportsAdoptedSheets() {
      try {
        const Ctor = (win && win.CSSStyleSheet) || (typeof CSSStyleSheet === "function" ? CSSStyleSheet : null);
        return Boolean(Ctor && doc && Array.isArray(doc.adoptedStyleSheets));
      } catch (_) {
        return false;
      }
    }

    function setAdoptedSheet(slot, css) {
      if (!supportsAdoptedSheets()) return false;
      try {
        const Ctor = (win && win.CSSStyleSheet) || CSSStyleSheet;
        let sheet = adoptedSheets[slot];
        if (!css) {
          if (sheet) {
            doc.adoptedStyleSheets = doc.adoptedStyleSheets.filter(item => item !== sheet);
          }
          return true;
        }
        if (!sheet) {
          sheet = new Ctor();
          adoptedSheets[slot] = sheet;
        }
        if (sheet.__nexoCss !== css) {
          sheet.replaceSync(css);
          sheet.__nexoCss = css;
        }
        // Mantener al final de adoptedStyleSheets para prevalecer en la cascada sin duplicar entradas.
        const current = doc.adoptedStyleSheets;
        if (current[current.length - 1] !== sheet) {
          doc.adoptedStyleSheets = current.filter(item => item !== sheet).concat([sheet]);
        }
        return true;
      } catch (_) {
        return false;
      }
    }

    function suspendAdoptedSheets(includeAll) {
      if (!supportsAdoptedSheets()) return null;
      const slots = includeAll ? ["early", "shield", "engine"] : ["shield"];
      const removed = [];
      try {
        const active = slots.map(slot => adoptedSheets[slot]).filter(Boolean);
        if (!active.length) return null;
        const before = doc.adoptedStyleSheets;
        const filtered = before.filter(item => {
          if (active.includes(item)) {
            removed.push(item);
            return false;
          }
          return true;
        });
        if (!removed.length) return null;
        doc.adoptedStyleSheets = filtered;
        return () => {
          try {
            const cur = doc.adoptedStyleSheets.filter(item => !removed.includes(item));
            doc.adoptedStyleSheets = cur.concat(removed);
          } catch (_) {}
        };
      } catch (_) {
        return null;
      }
    }

    function removeStyle(id) {
      try {
        const existing = doc && doc.getElementById ? doc.getElementById(id) : null;
        if (existing && typeof existing.remove === "function") existing.remove();
      } catch (_) {}
    }

    function upsertStyle(id, css) {
      if (!doc || !doc.documentElement) return null;
      try {
        let el = doc.getElementById ? doc.getElementById(id) : null;
        if (!el) {
          el = doc.createElement("style");
          el.id = id;
          const parent = doc.head || doc.documentElement;
          parent.appendChild(el);
        }
        if (el.textContent !== css) el.textContent = css;
        return el;
      } catch (_) {
        return null;
      }
    }

    function setMetaColorScheme(enabled) {
      if (!doc || !doc.documentElement) return;
      try {
        const existing = doc.querySelector && doc.querySelector('meta[name="color-scheme"]');
        if (enabled) {
          if (!existing && doc.head) {
            const meta = doc.createElement("meta");
            meta.name = "color-scheme";
            meta.content = "dark";
            meta.setAttribute(META_ATTR, "true");
            doc.head.appendChild(meta);
          }
        } else if (existing && existing.hasAttribute && existing.hasAttribute(META_ATTR)) {
          existing.remove();
        }
      } catch (_) {}
    }

    function stopRootWatch() {
      if (rootObserver) {
        try { rootObserver.disconnect(); } catch (_) {}
        rootObserver = null;
      }
    }

    /**
     * En Chromium `addDocumentStartJavaScript` corre antes de que el parser cree `<html>`.
     * `adoptedStyleSheets` ya pinta oscuro al instante; este observador sella además los
     * atributos, el `<meta color-scheme>` y los `<style>` de respaldo en cuanto nace `<html>`.
     */
    function watchRootCreation() {
      if (rootObserver || !doc || typeof win.MutationObserver !== "function") return;
      if (doc.documentElement && doc.head) return;
      try {
        rootObserver = new win.MutationObserver(() => {
          if (!state.want || state.excluded) {
            stopRootWatch();
            return;
          }
          if (doc.documentElement) {
            syncDomNodesForCurrentState();
            if (doc.head) stopRootWatch();
          }
        });
        rootObserver.observe(doc, { childList: true, subtree: true });
      } catch (_) {
        rootObserver = null;
      }
    }

    function syncDomNodesForCurrentState() {
      if (!doc || !doc.documentElement) return;
      if (state.earlyActive) {
        try {
          doc.documentElement.setAttribute("data-nexo-dark-early", "true");
          upsertStyle(EARLY_STYLE_ID, buildEarlyCss(state.background, state.text));
          setMetaColorScheme(true);
        } catch (_) {}
      }
      if (state.shieldActive) {
        try {
          if (!supportsAdoptedSheets()) {
            upsertStyle(SHIELD_STYLE_ID, buildShieldCss(state.background, state.surface, state.text));
          }
        } catch (_) {}
      }
      if (state.activeEngine === "css") {
        try {
          doc.documentElement.setAttribute("data-nexo-dark-css", "true");
          upsertStyle(ENGINE_STYLE_ID, buildNexoCss(state.background, state.surface, state.text));
        } catch (_) {}
      }
    }

    function applyEarly(enabled) {
      state.earlyActive = Boolean(enabled);
      const css = enabled ? buildEarlyCss(state.background, state.text) : null;
      setAdoptedSheet("early", css);
      if (!doc || !doc.documentElement) {
        if (enabled) watchRootCreation();
        return;
      }
      try {
        if (enabled) {
          doc.documentElement.setAttribute("data-nexo-dark-early", "true");
          upsertStyle(EARLY_STYLE_ID, css);
          setMetaColorScheme(true);
          if (!doc.head) watchRootCreation();
        } else {
          doc.documentElement.removeAttribute("data-nexo-dark-early");
          removeStyle(EARLY_STYLE_ID);
          setMetaColorScheme(false);
        }
      } catch (_) {}
    }

    function applyShield(enabled) {
      state.shieldActive = Boolean(enabled);
      const css = enabled ? buildShieldCss(state.background, state.surface, state.text) : null;
      const adopted = setAdoptedSheet("shield", css);
      if (!enabled) {
        removeStyle(SHIELD_STYLE_ID);
        return;
      }
      if (!adopted) {
        if (doc && doc.documentElement) upsertStyle(SHIELD_STYLE_ID, css);
        else watchRootCreation();
      }
    }

    function stopHandoff() {
      if (handoffTimer) clearTimeout(handoffTimer);
      handoffTimer = 0;
      handoffChecks = 0;
    }

    function darkReaderActive() {
      return state.activeEngine === "dark_reader";
    }

    function disableDarkReader() {
      stopHandoff();
      try {
        const dr = getDarkReader();
        if (dr && typeof dr.disable === "function") dr.disable();
      } catch (_) {}
    }

    function disableCss() {
      setAdoptedSheet("engine", null);
      try {
        if (doc && doc.documentElement) doc.documentElement.removeAttribute("data-nexo-dark-css");
        removeStyle(ENGINE_STYLE_ID);
      } catch (_) {}
    }

    function stopThemeWatch() {
      if (themeObserver) { try { themeObserver.disconnect(); } catch (_) {} }
      themeObserver = null;
      if (themeTimer) clearTimeout(themeTimer);
      themeTimer = 0;
    }

    function disable() {
      configRevision++;
      state.want = false;
      state.activeEngine = "none";
      state.assessed = false;
      stopHandoff();
      stopRootWatch();
      applyShield(false);
      applyEarly(false);
      disableCss();
      disableDarkReader();
      stopThemeWatch();
    }

    function applyCssLayer() {
      if (darkReaderActive()) disableDarkReader();
      const css = buildNexoCss(state.background, state.surface, state.text);
      setAdoptedSheet("engine", css);
      state.activeEngine = "css";
      if (!doc || !doc.documentElement) {
        watchRootCreation();
        return;
      }
      try {
        doc.documentElement.setAttribute("data-nexo-dark-css", "true");
        upsertStyle(ENGINE_STYLE_ID, css);
      } catch (_) {}
    }

    function goNative() {
      stopHandoff();
      stopRootWatch();
      applyShield(false);
      applyEarly(false);
      disableCss();
      if (darkReaderActive()) disableDarkReader();
      state.activeEngine = "native";
    }

    function preloadDarkReaderIfNeeded() {
      if (typeof loadDarkReader !== "function" || getDarkReader() || darkReaderLoad) return;
      darkReaderLoad = Promise.resolve().then(loadDarkReader).catch(() => false)
        .finally(() => { darkReaderLoad = null; });
    }

    function releaseShieldAfterDarkReader() {
      stopHandoff();
      if (!state.shieldActive) return;
      if (!hasExternalStylesheets(doc) || hasDarkReaderOutput(doc)) {
        applyShield(false);
        return;
      }
      const revision = configRevision;
      const poll = () => {
        handoffTimer = 0;
        if (revision !== configRevision || !darkReaderActive()) return;
        handoffChecks++;
        if (hasDarkReaderOutput(doc) || handoffChecks * 50 >= DR_HANDOFF_MAX_MS) {
          applyShield(false);
          return;
        }
        handoffTimer = setTimeout(poll, 50);
      };
      handoffTimer = setTimeout(poll, 50);
    }

    function enableDarkReaderLayer() {
      const dr = getDarkReader();
      const runEnable = reader => {
        if (!state.want || state.excluded || isPdfDocument(doc)) return false;
        try {
          if (typeof reader.setFetchMethod === "function" && typeof fetch === "function") {
            reader.setFetchMethod(url => fetch(url, { credentials: "omit" }));
          }
          // Mantener el escudo oscuro mientras Dark Reader descarga y transforma CSS externos.
          const externalCss = hasExternalStylesheets(doc);
          if (externalCss) applyShield(true);
          reader.enable({
            brightness: 100,
            contrast: 95,
            sepia: 0,
            darkSchemeBackgroundColor: state.background,
            darkSchemeTextColor: state.text
          });
          disableCss();
          state.activeEngine = "dark_reader";
          if (externalCss) releaseShieldAfterDarkReader();
          else applyShield(false);
          return true;
        } catch (_) {
          return false;
        }
      };

      if (dr && typeof dr.enable === "function") {
        if (!runEnable(dr) && state.activeEngine !== "native") {
          applyShield(false);
          applyCssLayer();
        }
        return;
      }
      if (typeof loadDarkReader === "function") {
        // Mientras llega Dark Reader, el escudo + capa CSS mantienen la página oscura sin destello.
        applyShield(true);
        if (state.activeEngine === "none") applyCssLayer();
        const revision = configRevision;
        if (scheduledRevision === revision) return;
        scheduledRevision = revision;
        if (!darkReaderLoad) {
          darkReaderLoad = Promise.resolve().then(loadDarkReader).catch(() => false)
            .finally(() => { darkReaderLoad = null; });
        }
        darkReaderLoad.then(ok => {
          if (scheduledRevision === revision) scheduledRevision = -1;
          if (revision !== configRevision || !state.want || state.excluded || state.activeEngine === "native" ||
              !(state.strategy === "dark_reader" || (state.strategy === "hybrid" && state.deep))) return;
          const loaded = getDarkReader();
          if (ok && loaded && typeof loaded.enable === "function") {
            if (!runEnable(loaded)) {
              applyShield(false);
              applyCssLayer();
            }
          } else {
            applyShield(false);
            if (state.activeEngine !== "css") applyCssLayer();
          }
        });
      } else {
        applyShield(false);
        applyCssLayer();
      }
    }

    function domReady() {
      return Boolean(doc && doc.readyState !== "loading" && doc.body);
    }

    /**
     * Decisión con el documento ya analizado: oscuro nativo, CSS ligero o
     * Dark Reader. Nunca mide con Dark Reader activo (sus colores harían
     * creer que la página ya era oscura y apagarían el modo a media carga).
     */
    function assess() {
      if (!state.want || state.excluded) return state.activeEngine;
      if (isPdfDocument(doc)) {
        stopHandoff();
        applyShield(false);
        applyEarly(false);
        disableCss();
        disableDarkReader();
        state.activeEngine = "none";
        return state.activeEngine;
      }
      if (darkReaderActive()) return state.activeEngine;
      if (!state.oled && detectNativeDark(doc, win, suspendAdoptedSheets)) {
        goNative();
        state.assessed = true;
        return state.activeEngine;
      }
      state.assessed = true;
      if (state.strategy === "css") {
        applyEarly(true);
        applyCssLayer();
        applyShield(false);
        return state.activeEngine;
      }
      if (state.strategy === "dark_reader") {
        applyEarly(true);
        enableDarkReaderLayer();
        return state.activeEngine;
      }
      // Híbrido: CSS ligero y, solo si la página lo necesita, Dark Reader.
      applyEarly(true);
      applyCssLayer();
      const suspendShield = () => {
        const shieldEl = doc && doc.getElementById ? doc.getElementById(SHIELD_STYLE_ID) : null;
        const prevDisabled = shieldEl ? shieldEl.disabled : undefined;
        if (shieldEl) shieldEl.disabled = true;
        const restoreAdopted = suspendAdoptedSheets(false);
        return () => {
          if (shieldEl && prevDisabled !== undefined) shieldEl.disabled = prevDisabled;
          else if (shieldEl) shieldEl.disabled = false;
          if (typeof restoreAdopted === "function") restoreAdopted();
        };
      };
      state.deep = needsDeepAdaptation(doc, win, suspendShield);
      if (state.deep && typeof loadDarkReader === "function") {
        enableDarkReaderLayer();
      } else {
        applyShield(false);
      }
      return state.activeEngine;
    }

    function evaluate() {
      if (!state.want || state.excluded) {
        disable();
        return state.activeEngine;
      }
      if (isPdfDocument(doc)) return assess();
      if (!domReady()) {
        // document_start / carga: escudo oscuro instantáneo (adoptedStyleSheets + capa CSS)
        // desde el milisegundo 0, antes del primer pintado; la decisión fina llega con el DOM.
        applyEarly(true);
        applyShield(true);
        if (!darkReaderActive()) applyCssLayer();
        if (state.strategy === "dark_reader") preloadDarkReaderIfNeeded();
        return state.activeEngine;
      }
      return assess();
    }

    /** El sitio cambió su propio tema (clase, data-theme…): se vuelve a decidir, sin bucles. */
    function watchTheme() {
      if (themeObserver || typeof win.MutationObserver !== "function" || !doc || !doc.documentElement) return;
      try {
        themeObserver = new win.MutationObserver(() => {
          if (themeTimer || state.reassessments >= MAX_THEME_REASSESS) return;
          themeTimer = setTimeout(() => {
            themeTimer = 0;
            if (!state.want || state.excluded || darkReaderActive()) return;
            state.reassessments++;
            assess();
          }, 400);
        });
        const options = { attributes: true, attributeFilter: THEME_ATTRIBUTES };
        themeObserver.observe(doc.documentElement, options);
        if (doc.body) themeObserver.observe(doc.body, options);
      } catch (_) { themeObserver = null; }
    }

    const onDomReady = () => {
      stopRootWatch();
      if (!state.want || state.excluded) return;
      assess();
      watchTheme();
    };
    // Hojas tardías o temas aplicados al hidratar: una revisión más al terminar de cargar.
    const onLoad = () => { if (state.want && !state.excluded && !darkReaderActive()) assess(); };
    const onPageShow = event => { if (event && event.persisted && state.want && !state.excluded) assess(); };

    function hookLifecycle() {
      if (state.domHooked || !doc || typeof doc.addEventListener !== "function") return;
      state.domHooked = true;
      if (doc.readyState === "loading") {
        doc.addEventListener("DOMContentLoaded", onDomReady, { once: true });
      } else {
        watchTheme();
      }
      if (win && typeof win.addEventListener === "function") {
        if (doc.readyState !== "complete") win.addEventListener("load", onLoad, { once: true, passive: true });
        win.addEventListener("pageshow", onPageShow, { passive: true });
      }
    }

    function applyConfig(config) {
      if (!config || typeof config !== "object") return state.activeEngine;
      if (typeof config.background === "string" && SAFE_BACKGROUND.test(config.background)) {
        state.background = config.background;
        state.oled = config.background.toLowerCase() === "#000000";
        state.surface = state.oled ? "#0a0a0a" : "#151d30";
      }
      if (typeof config.oled === "boolean") {
        state.oled = config.oled;
        if (state.oled) { state.background = "#000000"; state.surface = "#0a0a0a"; }
      }
      if (typeof config.strategy === "string" && (config.strategy === "hybrid" || config.strategy === "css" || config.strategy === "dark_reader")) {
        state.strategy = config.strategy;
      }
      if (typeof config.excluded === "boolean") state.excluded = config.excluded;
      if (typeof config.enabled === "boolean") state.want = config.enabled;

      if (!state.want || state.excluded) {
        state.signature = "";
        disable();
        return state.activeEngine;
      }
      // El mismo ajuste otra vez (arranque + puente, reconexiones): nada que rehacer.
      const signature = [state.background, state.oled, state.strategy].join("|");
      const same = signature === state.signature && state.activeEngine !== "none";
      state.signature = signature;
      hookLifecycle();
      if (domReady()) watchTheme();
      if (same && (state.assessed || !domReady())) return state.activeEngine;
      if (!same) {
        configRevision++;
        state.deep = false;
        state.reassessments = 0;
      }
      if (!same && darkReaderActive()) {
        // Otros colores o estrategia: Dark Reader se reinicia con ellos.
        disableDarkReader();
        state.activeEngine = "none";
      }
      return evaluate();
    }

    function consumeBoot() {
      try {
        const boot = win && win[BOOT_KEY];
        if (boot && typeof boot === "object") {
          try { delete win[BOOT_KEY]; } catch (_) {}
          return boot;
        }
      } catch (_) {}
      return null;
    }

    function onBoot(config) {
      if (!config || typeof config !== "object") return;
      state.booted = true;
      applyConfig(config);
    }

    /**
     * Arranque en document_start. Nexo inyecta antes (o justo después) la
     * política de este sitio (`__nexoDarkBoot`): modo, colores, estrategia y
     * excepción. Con ella el escudo oscuro instantáneo está desde el primer
     * pintado (incluso antes de que exista `<html>`) y un sitio excluido no
     * parpadea en oscuro. Sin ella (marcos, pruebas) se usa `prefers-color-scheme`.
     */
    function bootstrapEarly() {
      const boot = consumeBoot();
      if (boot) {
        onBoot(boot);
      } else {
        try {
          Object.defineProperty(win, BOOT_HOOK, {
            value: config => { if (doc && doc.readyState === "loading") onBoot(config); },
            configurable: true
          });
          if (doc && typeof doc.addEventListener === "function") {
            doc.addEventListener("DOMContentLoaded", () => { try { delete win[BOOT_HOOK]; } catch (_) {} }, { once: true });
          }
        } catch (_) {}
      }
      if (state.booted) return state.want && !state.excluded;
      try {
        if (!win || typeof win.matchMedia !== "function") return false;
        if (win.matchMedia("(prefers-color-scheme: dark)").matches) {
          applyEarly(true);
          if (!domReady()) applyShield(true);
          return true;
        }
      } catch (_) {}
      return false;
    }

    return {
      state,
      applyConfig,
      evaluate,
      assess,
      disable,
      bootstrapEarly,
      detectNativeDark: () => detectNativeDark(doc, win, suspendAdoptedSheets),
      needsDeepAdaptation: () => needsDeepAdaptation(doc, win),
      isPdfDocument: () => isPdfDocument(doc)
    };
  }

  const api = Object.freeze({
    EARLY_STYLE_ID,
    ENGINE_STYLE_ID,
    SHIELD_STYLE_ID,
    parseColor,
    luminance,
    detectNativeDark,
    isPdfDocument,
    buildEarlyCss,
    buildShieldCss,
    buildNexoCss,
    needsDeepAdaptation,
    BOOT_KEY,
    BOOT_HOOK,
    createController
  });

  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  } else {
    rootScope.nexoDarkEngine = api;
  }
})(typeof globalThis !== "undefined" ? globalThis : this);
