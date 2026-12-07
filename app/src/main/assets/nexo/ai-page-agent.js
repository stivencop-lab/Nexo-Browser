/*
 * Nexo AI Page Agent: extracción segura de contexto de página, indexación de
 * elementos interactivos ([e1], [e2]…) y acciones asistidas acotadas.
 *
 * Seguridad estricta:
 * - Excluye contraseñas, tarjetas (cc-*), OTP, campos hidden y cualquier
 *   valor de formulario sensible.
 * - Nunca lee cookies, localStorage ni tokens en URL.
 * - Acota el tamaño total de contexto enviado al proveedor.
 */
(function(root) {
  'use strict';

  const SENSITIVE_AUTOCOMPLETE = /(password|cc-|credit|card|cvv|cvc|otp|one-time|secret|token)/i;
  const SENSITIVE_NAME = /(pass|pwd|secret|token|csrf|credit|card|cvv|cvc|ssn|pin|otp)/i;
  const SENSITIVE_QUERY_KEYS = new Set([
    'token', 'access_token', 'id_token', 'auth', 'key', 'api_key', 'apikey',
    'password', 'pwd', 'secret', 'session', 'sid', 'code', 'signature', 'sig'
  ]);
  const SKIP_TEXT_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'SVG', 'CANVAS', 'TEMPLATE']);
  const SECRET_PATTERNS = [
    /\bBearer\s+[A-Za-z0-9._~+/=-]{12,}/gi,
    /\bsk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{16,}\b/g,
    /\bAIza[0-9A-Za-z_-]{20,}\b/g,
    /\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b/g
  ];

  // Mapa persistente de referencias [e1..e55] en la página para sobrevivir re-inyecciones del script entre pasos.
  const indexedRefs = (root && root.__nexoAiPageAgentRefs instanceof Map)
    ? root.__nexoAiPageAgentRefs
    : new Map();
  if (root && typeof root === 'object') {
    try {
      if (!(root.__nexoAiPageAgentRefs instanceof Map)) {
        Object.defineProperty(root, '__nexoAiPageAgentRefs', {
          value: indexedRefs,
          writable: false,
          configurable: true
        });
      }
    } catch (_) {
      try { root.__nexoAiPageAgentRefs = indexedRefs; } catch (__) {}
    }
  }

  function redactInlineSecrets(text) {
    let out = String(text || '');
    for (let i = 0; i < SECRET_PATTERNS.length; i++) {
      out = out.replace(SECRET_PATTERNS[i], '[REDACTADO]');
    }
    return out;
  }

  function isHiddenElement(el, win) {
    if (!el || el.nodeType !== 1) return false;
    if (el.hidden === true) return true;
    const getAttr = typeof el.getAttribute === 'function' ? function(k) { return el.getAttribute(k); } : function() { return null; };
    if (getAttr('hidden') !== null) return true;
    if (String(getAttr('aria-hidden') || '').toLowerCase() === 'true') return true;
    if (getAttr('inert') !== null) return true;

    const inline = el.style || {};
    const computed = (win && typeof win.getComputedStyle === 'function')
      ? (function() { try { return win.getComputedStyle(el) || {}; } catch (_) { return {}; } })()
      : {};

    const display = String(computed.display || inline.display || '').toLowerCase().trim();
    if (display === 'none') return true;
    const visibility = String(computed.visibility || inline.visibility || '').toLowerCase().trim();
    if (visibility === 'hidden' || visibility === 'collapse') return true;
    const opacityRaw = computed.opacity !== undefined && computed.opacity !== '' ? computed.opacity : inline.opacity;
    if (opacityRaw !== undefined && opacityRaw !== '' && Number(opacityRaw) === 0) return true;
    const fontSize = String(computed.fontSize || inline.fontSize || '').toLowerCase().trim();
    if (fontSize === '0' || fontSize === '0px') return true;

    // Detectar técnicas sr-only / off-screen usadas en ataques de prompt injection ocultos.
    const clip = String(computed.clip || inline.clip || '').replace(/\s+/g, '').toLowerCase();
    if (clip === 'rect(0px,0px,0px,0px)' || clip === 'rect(0,0,0,0)') return true;
    const clipPath = String(computed.clipPath || inline.clipPath || '').replace(/\s+/g, '').toLowerCase();
    if (clipPath.includes('inset(50%)') || clipPath.includes('inset(100%)')) return true;
    const overflow = String(computed.overflow || inline.overflow || '').toLowerCase().trim();
    const width = String(computed.width || inline.width || '').toLowerCase().trim();
    const height = String(computed.height || inline.height || '').toLowerCase().trim();
    if (overflow === 'hidden' && (width === '0px' || width === '1px') && (height === '0px' || height === '1px')) {
      return true;
    }
    const leftVal = parseFloat(String(computed.left || inline.left || ''));
    const textIndentVal = parseFloat(String(computed.textIndent || inline.textIndent || ''));
    if ((!isNaN(leftVal) && leftVal <= -1000) || (!isNaN(textIndentVal) && textIndentVal <= -1000)) {
      return true;
    }
    return false;
  }

  function hasHiddenAncestor(el, win) {
    let cur = el;
    let depth = 0;
    while (cur && cur.nodeType === 1 && depth < 32) {
      if (isHiddenElement(cur, win)) return true;
      cur = cur.parentElement;
      depth++;
    }
    return false;
  }

  function sanitizeUrl(rawUrl, baseUrl) {
    try {
      const raw = String(rawUrl || '').trim();
      if (!raw) return '';
      let u = baseUrl ? new URL(raw, String(baseUrl)) : new URL(raw);
      if (u.protocol !== 'http:' && u.protocol !== 'https:') return '';
      // Desenvolver redirecciones limpias de Google Search (/url?q=https://... o /url?url=https://...)
      if ((u.hostname === 'google.com' || u.hostname.endsWith('.google.com')) && u.pathname === '/url') {
        const inner = u.searchParams.get('q') || u.searchParams.get('url');
        if (inner && /^https?:\/\//i.test(inner)) {
          u = new URL(inner);
          if (u.protocol !== 'http:' && u.protocol !== 'https:') return '';
        }
      }
      u.username = '';
      u.password = '';
      const cleanParams = [];
      u.searchParams.forEach(function(val, key) {
        if (!SENSITIVE_QUERY_KEYS.has(String(key).toLowerCase())) {
          cleanParams.push([key, val.slice(0, 120)]);
        }
      });
      u.search = '';
      cleanParams.forEach(function(pair) { u.searchParams.append(pair[0], pair[1]); });
      return u.toString().slice(0, 400);
    } catch (_) {
      return '';
    }
  }

  function normalizeMatchText(text) {
    let s = String(text || '').toLowerCase().replace(/\s+/g, ' ').trim();
    try {
      if (typeof s.normalize === 'function') {
        s = s.normalize('NFD').replace(/[\u0300-\u036f]/g, '');
      }
    } catch (_) {}
    return s;
  }

  function isInsideChromeLandmark(el) {
    let cur = el;
    let depth = 0;
    while (cur && cur.nodeType === 1 && depth < 14) {
      const tag = String(cur.tagName || '').toUpperCase();
      if (tag === 'HEADER' || tag === 'NAV' || tag === 'FOOTER') return true;
      const role = String((cur.getAttribute && cur.getAttribute('role')) || '').toLowerCase();
      if (role === 'navigation' || role === 'banner' || role === 'contentinfo') return true;
      cur = cur.parentElement;
      depth++;
    }
    return false;
  }

  function isPriorityResultNode(el, href) {
    if (href && (/\/watch\b|youtu\.be\/|\/shorts\/|\/track\/|\/album\/|\/playlist\b/i.test(href))) return true;
    let cur = el;
    let depth = 0;
    while (cur && cur.nodeType === 1 && depth < 10) {
      const tag = String(cur.tagName || '').toLowerCase();
      if (tag === 'main' || tag === 'article' || tag.indexOf('video-renderer') !== -1 ||
          tag.indexOf('video-with-context') !== -1 || tag.indexOf('compact-video') !== -1) {
        return true;
      }
      const id = String((cur.getAttribute && cur.getAttribute('id')) || '').toLowerCase();
      if (id === 'search' || id === 'rso' || id === 'contents' || id === 'main') return true;
      const role = String((cur.getAttribute && cur.getAttribute('role')) || '').toLowerCase();
      if (role === 'main') return true;
      cur = cur.parentElement;
      depth++;
    }
    return false;
  }

  function inspectMediaState(doc) {
    try {
      const nodes = doc && doc.querySelectorAll ? doc.querySelectorAll('video, audio') : [];
      if (!nodes || !nodes.length) return null;
      let best = null;
      for (let i = 0; i < nodes.length; i++) {
        const m = nodes[i];
        if (!m) continue;
        const isVideo = String(m.tagName || '').toUpperCase() === 'VIDEO';
        if (!best || (!m.paused && best.paused) || (isVideo && String(best.tagName || '').toUpperCase() !== 'VIDEO')) {
          best = m;
        }
      }
      if (!best) return null;
      return {
        count: nodes.length,
        tag: String(best.tagName || 'video').toLowerCase(),
        playing: best.paused === false && best.ended !== true,
        paused: best.paused !== false,
        muted: Boolean(best.muted),
        currentTime: isFinite(Number(best.currentTime)) ? Math.round(Number(best.currentTime)) : 0,
        duration: isFinite(Number(best.duration)) ? Math.round(Number(best.duration)) : 0
      };
    } catch (_) {
      return null;
    }
  }

  function isSensitiveField(el) {
    if (!el || el.nodeType !== 1) return true;
    const type = String((el.getAttribute && el.getAttribute('type')) || el.type || '').toLowerCase();
    if (type === 'password' || type === 'hidden' || type === 'file') return true;
    const ac = String((el.getAttribute && el.getAttribute('autocomplete')) || '');
    if (SENSITIVE_AUTOCOMPLETE.test(ac)) return true;
    const nameId = String((el.getAttribute && el.getAttribute('name')) || '') + ' ' +
      String((el.getAttribute && el.getAttribute('id')) || '') + ' ' +
      String((el.getAttribute && el.getAttribute('aria-label')) || '');
    if (SENSITIVE_NAME.test(nameId)) return true;
    return false;
  }

  function formHasSensitiveFields(el) {
    try {
      const form = el && el.form ? el.form : (el && typeof el.closest === 'function' ? el.closest('form') : null);
      if (!form || !form.querySelectorAll) return false;
      const inputs = form.querySelectorAll('input');
      for (let i = 0; i < inputs.length; i++) {
        if (isSensitiveField(inputs[i])) return true;
      }
    } catch (_) {}
    return false;
  }

  function collectVisibleText(node, chunks, state, win) {
    if (!node || state.chars >= state.budget) return;
    if (node.nodeType === 3) {
      const parent = node.parentElement;
      if (parent && SKIP_TEXT_TAGS.has(String(parent.tagName || '').toUpperCase())) return;
      const t = redactInlineSecrets(String(node.nodeValue || '').replace(/\s+/g, ' ').trim());
      if (!t) return;
      const room = state.budget - state.chars;
      const piece = t.slice(0, room);
      chunks.push(piece);
      state.chars += piece.length + 1;
      return;
    }
    if (node.nodeType === 1) {
      const tag = String(node.tagName || '').toUpperCase();
      if (SKIP_TEXT_TAGS.has(tag)) return;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      if (isHiddenElement(node, win)) return;
      const children = node.childNodes || [];
      for (let i = 0; i < children.length && state.chars < state.budget; i++) {
        collectVisibleText(children[i], chunks, state, win);
      }
    }
  }

  function visibleSubtreeText(el, win, maxLen) {
    const parts = [];
    collectVisibleText(el, parts, { chars: 0, budget: maxLen }, win);
    return parts.join(' ').slice(0, maxLen).trim();
  }

  function computeScrollInfo(doc, win) {
    try {
      const el = doc && (doc.documentElement || doc.body);
      const scrollY = Math.max(0, Math.round((win && win.scrollY) || (el && el.scrollTop) || 0));
      const viewportHeight = Math.max(1, Math.round((win && win.innerHeight) || (el && el.clientHeight) || 800));
      const scrollHeight = Math.max(viewportHeight, Math.round((el && el.scrollHeight) || viewportHeight));
      const maxScroll = Math.max(1, scrollHeight - viewportHeight);
      const percent = Math.min(100, Math.max(0, Math.round((scrollY / maxScroll) * 100)));
      return { scrollY, viewportHeight, scrollHeight, percent };
    } catch (_) {
      return { scrollY: 0, viewportHeight: 800, scrollHeight: 800, percent: 0 };
    }
  }

  function queryAllDeep(doc, selector, maxNodes) {
    const cap = maxNodes || 400;
    const out = [];
    const seen = new Set();
    function collect(rootNode) {
      if (!rootNode || out.length >= cap) return;
      try {
        if (typeof rootNode.querySelectorAll === 'function') {
          const matched = rootNode.querySelectorAll(selector);
          for (let i = 0; i < matched.length && out.length < cap; i++) {
            const m = matched[i];
            if (m && !seen.has(m)) {
              seen.add(m);
              out.push(m);
            }
          }
          // También explorar Shadow DOM abierto (p. ej. componentes web de YouTube móvil)
          const all = rootNode.querySelectorAll('*');
          for (let i = 0; i < all.length && out.length < cap; i++) {
            const sr = all[i] && all[i].shadowRoot;
            if (sr) collect(sr);
          }
        }
      } catch (_) {}
    }
    collect(doc);
    return out;
  }

  function cardHeadingForLink(el, win) {
    try {
      let cur = el && el.parentElement;
      let depth = 0;
      while (cur && cur.nodeType === 1 && depth < 6) {
        const tag = String(cur.tagName || '').toLowerCase();
        if (tag.indexOf('video') !== -1 || tag === 'article' || tag === 'li') {
          const h = cur.querySelector ? cur.querySelector('h1, h2, h3, h4, [aria-label]') : null;
          if (h) {
            const t = visibleSubtreeText(h, win, 100) || String((h.getAttribute && h.getAttribute('aria-label')) || '');
            if (t.trim()) return t.trim();
          }
          break;
        }
        cur = cur.parentElement;
        depth++;
      }
    } catch (_) {}
    return '';
  }

  function extractSafeSnapshot(doc, win, maxChars) {
    const budget = Math.max(1000, Math.min(16000, Number(maxChars) || 8000));
    const title = redactInlineSecrets(String((doc && doc.title) || '').replace(/\s+/g, ' ').trim()).slice(0, 200);
    const baseHref = doc && doc.location ? String(doc.location.href || '') : '';
    const url = sanitizeUrl(baseHref);

    let selection = '';
    try {
      const sel = win && typeof win.getSelection === 'function' ? win.getSelection() : null;
      selection = redactInlineSecrets(String(sel ? sel.toString() : '').replace(/\s+/g, ' ').trim()).slice(0, 2000);
    } catch (_) {}

    const headings = [];
    try {
      const hs = doc.querySelectorAll ? doc.querySelectorAll('h1, h2, h3') : [];
      for (let i = 0; i < hs.length && headings.length < 20; i++) {
        if (hasHiddenAncestor(hs[i], win)) continue;
        const text = visibleSubtreeText(hs[i], win, 140);
        if (text) headings.push(text);
      }
    } catch (_) {}

    const links = [];
    try {
      const as = doc.querySelectorAll ? doc.querySelectorAll('a[href]') : [];
      for (let i = 0; i < as.length && links.length < 20; i++) {
        if (hasHiddenAncestor(as[i], win)) continue;
        const href = sanitizeUrl(as[i].href || (as[i].getAttribute && as[i].getAttribute('href')), baseHref);
        const text = visibleSubtreeText(as[i], win, 100);
        if (href && text) links.push({ text, href });
      }
    } catch (_) {}

    const tables = [];
    try {
      const tbls = doc.querySelectorAll ? doc.querySelectorAll('table') : [];
      for (let i = 0; i < tbls.length && tables.length < 4; i++) {
        if (hasHiddenAncestor(tbls[i], win)) continue;
        const rows = [];
        const trs = tbls[i].querySelectorAll ? tbls[i].querySelectorAll('tr') : [];
        for (let r = 0; r < trs.length && rows.length < 10; r++) {
          if (isHiddenElement(trs[r], win)) continue;
          const cells = [];
          const tds = trs[r].querySelectorAll ? trs[r].querySelectorAll('th, td') : [];
          for (let c = 0; c < tds.length && cells.length < 8; c++) {
            if (isHiddenElement(tds[c], win)) continue;
            cells.push(visibleSubtreeText(tds[c], win, 80));
          }
          if (cells.some(Boolean)) rows.push(cells);
        }
        if (rows.length) tables.push(rows);
      }
    } catch (_) {}

    const forms = [];
    try {
      const fields = doc.querySelectorAll ? doc.querySelectorAll('input, textarea, select') : [];
      for (let i = 0; i < fields.length && forms.length < 15; i++) {
        const el = fields[i];
        if (isSensitiveField(el) || hasHiddenAncestor(el, win)) continue;
        const name = String((el.getAttribute && el.getAttribute('name')) || (el.getAttribute && el.getAttribute('id')) || '').trim();
        const type = String((el.getAttribute && el.getAttribute('type')) || el.tagName || 'text').toLowerCase();
        const placeholder = redactInlineSecrets(String((el.getAttribute && el.getAttribute('placeholder')) || '').trim()).slice(0, 80);
        if (name || placeholder) forms.push({ name: name.slice(0, 80), type: type.slice(0, 24), placeholder });
      }
    } catch (_) {}

    // Indexar elementos interactivos seguros [e1..e55] priorizando contenido principal y resultados de video/búsqueda.
    indexedRefs.clear();
    const interactives = [];
    try {
      const nodes = queryAllDeep(doc, 'a[href], button, input, textarea, select, [role="link"], [role="button"]', 420);
      const primaryCandidates = [];
      const secondaryCandidates = [];
      const chromeCandidates = [];
      const seenElements = new Set();
      const seenHrefText = new Set();

      for (let i = 0; i < nodes.length && (primaryCandidates.length + secondaryCandidates.length + chromeCandidates.length) < 220; i++) {
        const el = nodes[i];
        if (!el || seenElements.has(el) || hasHiddenAncestor(el, win)) continue;
        seenElements.add(el);
        const tag = String(el.tagName || '').toLowerCase();
        if ((tag === 'input' || tag === 'textarea' || tag === 'select') && isSensitiveField(el)) continue;
        const href = (tag === 'a' || String((el.getAttribute && el.getAttribute('role')) || '').toLowerCase() === 'link')
          ? sanitizeUrl(el.href || (el.getAttribute && el.getAttribute('href')), baseHref)
          : '';
        const text = redactInlineSecrets(
          visibleSubtreeText(el, win, 100) ||
          String((el.getAttribute && el.getAttribute('aria-label')) || '') ||
          String((el.getAttribute && el.getAttribute('placeholder')) || '') ||
          String((el.getAttribute && el.getAttribute('title')) || '') ||
          (href ? cardHeadingForLink(el, win) : '')
        ).replace(/\s+/g, ' ').trim().slice(0, 100);
        const fieldName = String((el.getAttribute && el.getAttribute('name')) || (el.getAttribute && el.getAttribute('id')) || '').trim().slice(0, 60);
        if (!text && !fieldName && !href) continue;
        const dedupKey = href ? ('href:' + href) : (tag + ':' + fieldName + '|' + text.toLowerCase());
        if (seenHrefText.has(dedupKey)) continue;
        seenHrefText.add(dedupKey);
        const item = { el, tag, text: text || fieldName || href, href, fieldName };
        if (isPriorityResultNode(el, href)) {
          primaryCandidates.push(item);
        } else if (isInsideChromeLandmark(el)) {
          chromeCandidates.push(item);
        } else {
          secondaryCandidates.push(item);
        }
      }

      const ordered = primaryCandidates
        .concat(secondaryCandidates)
        .concat(chromeCandidates.slice(0, 12))
        .slice(0, 55);
      for (let i = 0; i < ordered.length; i++) {
        const item = ordered[i];
        const refId = 'e' + (i + 1);
        indexedRefs.set(refId, item.el);
        interactives.push({
          ref: refId,
          tag: item.tag,
          text: item.text,
          href: item.href,
          fieldName: item.fieldName
        });
      }
    } catch (_) {}

    const media = inspectMediaState(doc);

    const textChunks = [];
    const textBudget = Math.max(800, budget - 2000);
    const body = doc && (doc.body || doc.documentElement);
    if (body) collectVisibleText(body, textChunks, { chars: 0, budget: textBudget }, win);
    const bodyText = textChunks.join(' ').slice(0, textBudget);

    return {
      title,
      url,
      selection,
      headings,
      links,
      tables,
      forms,
      interactives,
      media,
      scroll: computeScrollInfo(doc, win),
      text: bodyText
    };
  }

  /** Acción segura de solo lectura: resalta y desplaza hasta la primera coincidencia de texto. */
  function highlightText(doc, query) {
    const term = String(query || '').trim().toLowerCase();
    if (!term || !doc || !doc.querySelectorAll) return { ok: false, found: false };
    const candidates = doc.querySelectorAll('p, li, h1, h2, h3, h4, td, span, div');
    for (let i = 0; i < candidates.length; i++) {
      const el = candidates[i];
      if (!el || SKIP_TEXT_TAGS.has(String(el.tagName || '').toUpperCase())) continue;
      const text = String(el.textContent || '').toLowerCase();
      if (text.includes(term) && text.length < 800) {
        try {
          if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'smooth', block: 'center' });
          if (el.style) {
            el.style.outline = '2px solid #f59e0b';
            el.style.outlineOffset = '2px';
          }
        } catch (_) {}
        return { ok: true, found: true };
      }
    }
    return { ok: true, found: false };
  }

  function setNativeValue(el, value) {
    try {
      const proto = el.tagName && String(el.tagName).toUpperCase() === 'TEXTAREA'
        ? (typeof HTMLTextAreaElement !== 'undefined' ? HTMLTextAreaElement.prototype : null)
        : (typeof HTMLInputElement !== 'undefined' ? HTMLInputElement.prototype : null);
      const desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
      if (desc && typeof desc.set === 'function') {
        desc.set.call(el, value);
        return;
      }
    } catch (_) {}
    el.value = value;
  }

  /** Acción asistida que requiere confirmación explícita del usuario antes de ejecutarse. */
  function fillDraftField(doc, fieldName, draftValue) {
    const targetName = String(fieldName || '').trim();
    if (!targetName || !doc || !doc.querySelectorAll) return { ok: false, error: 'Campo no indicado.' };

    // 1. Buscar por referencia indexada [eN] si existe
    const byRef = indexedRefs.get(targetName.toLowerCase());
    if (byRef && !isSensitiveField(byRef)) {
      const val = String(draftValue || '').slice(0, 2000);
      setNativeValue(byRef, val);
      try { byRef.dispatchEvent(new Event('input', { bubbles: true })); } catch (_) {}
      try { byRef.dispatchEvent(new Event('change', { bubbles: true })); } catch (_) {}
      return { ok: true, field: targetName };
    }

    const fields = doc.querySelectorAll('input, textarea');
    const lowerTarget = targetName.toLowerCase();
    for (let i = 0; i < fields.length; i++) {
      const el = fields[i];
      if (isSensitiveField(el)) continue;
      const name = String((el.getAttribute && el.getAttribute('name')) || '');
      const id = String((el.getAttribute && el.getAttribute('id')) || '');
      const placeholder = String((el.getAttribute && el.getAttribute('placeholder')) || '');
      const aria = String((el.getAttribute && el.getAttribute('aria-label')) || '');
      if (name === targetName || id === targetName ||
          placeholder.toLowerCase() === lowerTarget || aria.toLowerCase() === lowerTarget) {
        const val = String(draftValue || '').slice(0, 2000);
        setNativeValue(el, val);
        try { el.dispatchEvent(new Event('input', { bubbles: true })); } catch (_) {}
        try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (_) {}
        return { ok: true, field: targetName };
      }
    }
    return { ok: false, error: 'Campo no encontrado o protegido.' };
  }

  /** Selecciona una opción en un <select> no sensible (requiere confirmación). */
  function selectOption(doc, fieldName, optionText) {
    const target = String(fieldName || '').trim().toLowerCase();
    const wanted = String(optionText || '').trim().toLowerCase();
    if (!target || !wanted || !doc || !doc.querySelectorAll) return { ok: false, error: 'Parámetros incompletos.' };
    const selects = doc.querySelectorAll('select');
    for (let i = 0; i < selects.length; i++) {
      const sel = selects[i];
      if (isSensitiveField(sel)) continue;
      const name = String((sel.getAttribute && sel.getAttribute('name')) || '').toLowerCase();
      const id = String((sel.getAttribute && sel.getAttribute('id')) || '').toLowerCase();
      const refEl = indexedRefs.get(target);
      if (sel === refEl || name === target || id === target) {
        const opts = sel.options || [];
        for (let j = 0; j < opts.length; j++) {
          const txt = String(opts[j].text || opts[j].textContent || '').trim().toLowerCase();
          const val = String(opts[j].value || '').trim().toLowerCase();
          if (txt.includes(wanted) || val === wanted) {
            sel.selectedIndex = j;
            try { sel.dispatchEvent(new Event('change', { bubbles: true })); } catch (_) {}
            return { ok: true, selected: opts[j].text || opts[j].value };
          }
        }
      }
    }
    return { ok: false, error: 'Selector u opción no encontrada.' };
  }

  /** Resalta brevemente el elemento sobre el que actúa el agente en vivo. */
  function flashAgentTarget(doc, win, el) {
    try {
      if (!doc || !doc.createElement || !doc.body || typeof el.getBoundingClientRect !== 'function') return;
      const rect = el.getBoundingClientRect();
      if (!rect || (rect.width <= 0 && rect.height <= 0)) return;
      const ring = doc.createElement('div');
      ring.setAttribute('data-nexo-agent-pulse', '1');
      ring.style.cssText = [
        'position:fixed',
        'left:' + Math.max(0, rect.left - 4) + 'px',
        'top:' + Math.max(0, rect.top - 4) + 'px',
        'width:' + Math.max(16, rect.width + 8) + 'px',
        'height:' + Math.max(16, rect.height + 8) + 'px',
        'border:2px solid #2563EB',
        'background:rgba(37,99,235,0.14)',
        'border-radius:10px',
        'box-sizing:border-box',
        'pointer-events:none',
        'z-index:2147483647',
        'transition:opacity 0.35s ease'
      ].join(';');
      doc.body.appendChild(ring);
      if (win && typeof win.setTimeout === 'function') {
        win.setTimeout(function () {
          try { ring.style.opacity = '0'; } catch (_) {}
          win.setTimeout(function () {
            try { if (ring.parentNode) ring.parentNode.removeChild(ring); } catch (_) {}
          }, 360);
        }, 480);
      }
    } catch (_) {}
  }

  /** Pulsa de forma segura un enlace o botón visible (rechaza formularios sensibles y controles ocultos). */
  function clickElement(doc, win, target) {
    const raw = String(target || '').trim();
    if (!raw || !doc) return { ok: false, error: 'Elemento no indicado.' };
    const baseHref = doc && doc.location ? String(doc.location.href || '') : '';
    let el = indexedRefs.get(raw.toLowerCase()) || null;
    if (el && typeof doc.contains === 'function') {
      try { if (!doc.contains(el)) el = null; } catch (_) {}
    }
    if (!el && doc.querySelectorAll) {
      const normTarget = normalizeMatchText(raw);
      const nodes = doc.querySelectorAll('a[href], button, input, [role="link"], [role="button"]');
      let partialMatch = null;
      for (let i = 0; i < nodes.length; i++) {
        const n = nodes[i];
        if (!n || hasHiddenAncestor(n, win)) continue;
        const txt = normalizeMatchText(
          visibleSubtreeText(n, win, 120) ||
          String((n.getAttribute && n.getAttribute('aria-label')) || '') ||
          String((n.getAttribute && n.getAttribute('title')) || '')
        );
        const href = sanitizeUrl(n.href || (n.getAttribute && n.getAttribute('href')), baseHref);
        if (txt && txt === normTarget) {
          el = n;
          break;
        }
        if (!partialMatch && ((txt && txt.includes(normTarget)) || (href && normTarget.length >= 8 && href.toLowerCase().includes(normTarget)))) {
          partialMatch = n;
        }
      }
      if (!el) el = partialMatch;
    }
    if (!el || hasHiddenAncestor(el, win)) return { ok: false, error: 'Elemento no visible o no encontrado.' };
    const tag = String(el.tagName || '').toLowerCase();
    if (tag === 'input' && isSensitiveField(el)) return { ok: false, error: 'Elemento protegido.' };
    const type = String((el.getAttribute && el.getAttribute('type')) || '').toLowerCase();
    if ((type === 'submit' || tag === 'button') && formHasSensitiveFields(el)) {
      return { ok: false, error: 'Acción bloqueada sobre formulario con datos sensibles.' };
    }
    const anchor = tag === 'a'
      ? el
      : (typeof el.closest === 'function' ? el.closest('a[href]') : null);
    const href = anchor ? sanitizeUrl(anchor.href || (anchor.getAttribute && anchor.getAttribute('href')), baseHref) : '';
    try {
      if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      flashAgentTarget(doc, win, el);
      if (typeof el.click === 'function') el.click();
      return {
        ok: true,
        clicked: (visibleSubtreeText(el, win, 80) || raw).slice(0, 80),
        href: href
      };
    } catch (_) {
      return { ok: false, error: 'No se pudo activar el elemento.' };
    }
  }

  /** Desplaza la página y devuelve la nueva posición de scroll. */
  function scrollPage(doc, win, direction) {
    const dir = String(direction || 'down').toLowerCase();
    const info = computeScrollInfo(doc, win);
    const step = Math.round(info.viewportHeight * 0.78);
    try {
      if (win && typeof win.scrollTo === 'function') {
        if (dir === 'top') win.scrollTo({ top: 0, behavior: 'smooth' });
        else if (dir === 'bottom') win.scrollTo({ top: info.scrollHeight, behavior: 'smooth' });
        else if (dir === 'up') win.scrollBy({ top: -step, behavior: 'smooth' });
        else win.scrollBy({ top: step, behavior: 'smooth' });
      }
    } catch (_) {
      try {
        if (win && typeof win.scrollTo === 'function') {
          if (dir === 'top') win.scrollTo(0, 0);
          else if (dir === 'bottom') win.scrollTo(0, info.scrollHeight);
          else win.scrollBy(0, dir === 'up' ? -step : step);
        }
      } catch (_) {}
    }
    return { ok: true, scroll: computeScrollInfo(doc, win) };
  }

  /** Extrae texto detallado alrededor de un encabezado o término concreto. */
  function extractSection(doc, win, query, maxChars) {
    const q = String(query || '').trim().toLowerCase();
    const limit = Math.max(400, Math.min(4000, Number(maxChars) || 2400));
    if (!q || !doc || !doc.querySelectorAll) return { ok: false, text: '' };
    const candidates = doc.querySelectorAll('h1, h2, h3, h4, section, article, p');
    for (let i = 0; i < candidates.length; i++) {
      const el = candidates[i];
      if (!el || hasHiddenAncestor(el, win)) continue;
      const t = visibleSubtreeText(el, win, 300).toLowerCase();
      if (!t.includes(q)) continue;
      const container = el.parentElement || el;
      const extracted = visibleSubtreeText(container, win, limit);
      if (extracted) return { ok: true, text: extracted };
    }
    return { ok: true, text: '' };
  }

  /** Controla reproducción directa sobre <video>/<audio> y botones nativos de reproductores (YouTube, etc.). */
  function controlMedia(doc, win, action) {
    const act = String(action || '').toLowerCase();
    if (!doc || !doc.querySelectorAll) return { ok: false, found: false, playing: false };
    const media = doc.querySelectorAll('video, audio');
    let target = null;
    for (let i = 0; i < media.length; i++) {
      const m = media[i];
      if (!m) continue;
      if (!target || (!m.paused && target.paused) || (String(m.tagName || '').toUpperCase() === 'VIDEO' && String(target.tagName || '').toUpperCase() !== 'VIDEO')) {
        target = m;
      }
    }
    let clickedButton = false;
    function tryClickPlayButton() {
      const selectors = [
        '.ytp-large-play-button',
        '.ytp-play-button',
        'button[aria-label*="Play" i]',
        'button[aria-label*="Reproducir" i]',
        '[role="button"][aria-label*="Play" i]',
        '[role="button"][aria-label*="Reproducir" i]'
      ];
      for (let i = 0; i < selectors.length; i++) {
        try {
          const btn = doc.querySelector ? doc.querySelector(selectors[i]) : null;
          if (btn && !hasHiddenAncestor(btn, win) && typeof btn.click === 'function') {
            btn.click();
            clickedButton = true;
            return true;
          }
        } catch (_) {}
      }
      return false;
    }

    if (act === 'play') {
      if (target) {
        try {
          if (target.muted) target.muted = false;
          if (typeof target.play === 'function') {
            const p = target.play();
            if (p && typeof p.catch === 'function') {
              p.catch(function() {
                try {
                  target.muted = true;
                  const p2 = target.play();
                  if (p2 && typeof p2.catch === 'function') p2.catch(function() {});
                } catch (_) {}
              });
            }
          }
        } catch (_) {}
        if (target.paused !== false) tryClickPlayButton();
        return {
          ok: true,
          found: true,
          playing: target.paused === false,
          muted: Boolean(target.muted),
          clickedButton: clickedButton
        };
      }
      if (tryClickPlayButton()) {
        return { ok: true, found: true, playing: true, muted: false, clickedButton: true };
      }
      return { ok: false, found: false, playing: false, clickedButton: false };
    }

    if (!target) return { ok: false, found: false, playing: false };
    try {
      if (act === 'pause' && typeof target.pause === 'function') {
        target.pause();
      } else if (act === 'seek_forward') {
        target.currentTime = Number(target.currentTime || 0) + 10;
      } else if (act === 'seek_backward') {
        target.currentTime = Math.max(0, Number(target.currentTime || 0) - 10);
      }
      return {
        ok: true,
        found: true,
        playing: target.paused === false,
        muted: Boolean(target.muted),
        currentTime: Math.round(Number(target.currentTime || 0))
      };
    } catch (_) {
      return { ok: false, found: true, playing: target.paused === false };
    }
  }

  /** Ajusta la velocidad de reproducción (0.5x–2.5x) de los elementos <video>/<audio> visibles. */
  function setMediaSpeed(doc, speed) {
    const rate = Math.max(0.5, Math.min(2.5, Number(speed) || 1.0));
    if (!doc || !doc.querySelectorAll) return { ok: false, count: 0 };
    const media = doc.querySelectorAll('video, audio');
    let count = 0;
    for (let i = 0; i < media.length; i++) {
      try {
        media[i].playbackRate = rate;
        count++;
      } catch (_) {}
    }
    return { ok: count > 0, count: count, rate: rate };
  }

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = {
      extractSafeSnapshot,
      highlightText,
      fillDraftField,
      selectOption,
      clickElement,
      scrollPage,
      extractSection,
      controlMedia,
      setMediaSpeed,
      sanitizeUrl,
      isSensitiveField,
      isHiddenElement,
      redactInlineSecrets
    };
  } else if (root) {
    root.__nexoAiPageAgent = Object.freeze({
      extractSafeSnapshot,
      highlightText,
      fillDraftField,
      selectOption,
      clickElement,
      scrollPage,
      extractSection,
      controlMedia,
      setMediaSpeed,
      sanitizeUrl
    });
  }
})(typeof globalThis !== 'undefined' ? globalThis : this);
