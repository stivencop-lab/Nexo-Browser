/** PhantomShield panel. Reads real counters; no polling or automatic AI requests. */
document.addEventListener('DOMContentLoaded', async () => {
  const field = id => document.getElementById(id);
  let currentTab = null;
  let host = '';
  let domain = '';
  let loaded = false;
  let busy = false;
  let scanAvailable = false;
  let refreshId = 0;
  field('version').textContent = 'v' + browser.runtime.getManifest().version;
  const normalizeHost = value => String(value || '').trim().toLowerCase().replace(/^www\./, '');
  const excludedBy = (site, exception) => site === exception || site.endsWith('.' + exception);
  function showMessage(text, error) {
    field('message').textContent = text;
    field('message').className = error ? 'message error' : 'message';
  }
  const views = ['overview', 'filters', 'ai'];
  for (const selected of views) {
    field('view-' + selected).addEventListener('click', () => {
      for (const view of views) {
        field('view-' + view).setAttribute('aria-pressed', String(view === selected));
        field('panel-' + view).hidden = view !== selected;
      }
      if (selected !== 'filters') field('reset-confirm').hidden = true;
      if (loaded && !busy) showMessage('');
    });
  }
  field('close-panel').addEventListener('click', () => window.close());
  function controls() {
    const adblockOn = field('adblock-toggle').checked;
    field('adblock-toggle').disabled = !loaded || busy;
    field('privacy-toggle').disabled = !loaded || busy;
    field('popup-block-toggle').disabled = !loaded || busy || !adblockOn;
    field('annoyances-toggle').disabled = !loaded || busy || !adblockOn;
    field('cryptominer-toggle').disabled = !loaded || busy || !adblockOn;
    field('anti-block-toggle').disabled = !loaded || busy;
    field('level-balanced').disabled = !loaded || busy;
    field('level-strict').disabled = !loaded || busy;
    field('level-aggressive').disabled = !loaded || busy;
    field('site-toggle').disabled = !loaded || busy || !domain || !adblockOn;
    field('start-zapper').disabled = !loaded || busy || !domain || !adblockOn || !field('site-toggle').checked;
    field('clear-zaps').disabled = !loaded || busy || !domain;
    field('scan-ai').disabled = !loaded || busy || !scanAvailable;
    field('exclude-ai').disabled = !loaded || busy;
    field('allow-ai').disabled = !loaded || busy;
    field('disable-ai').disabled = !loaded || busy;
    field('update-lists').disabled = !loaded || busy;
    field('reset-stats').disabled = !loaded || busy;
  }
  function userError(message) {
    const error = new Error(message);
    error.userFacing = true;
    return error;
  }
  const LEVEL_HINTS = {
    balanced: 'Prioriza la compatibilidad con los sitios.',
    strict: 'Refuerza la protección contra el rastreo.',
    aggressive: 'Puede afectar al funcionamiento de algunos sitios.'
  };
  const CAT_LABELS = { ad: 'Anuncio', tracker: 'Rastreador', popup: 'Popup', miner: 'Minero', threat: 'Amenaza', dnr: 'Regla' };
  const categories = { ads: 'accent', trackers: 'blue', popups: 'violet', miners: 'amber', threats: 'danger' };
  function renderCategories(counts) {
    const segments = [];
    let total = 0;
    for (const [key, color] of Object.entries(categories)) {
      const count = Number(counts && counts[key]);
      const value = Number.isSafeInteger(count) && count > 0 ? count : 0;
      field('cat-' + key).textContent = value.toLocaleString('es');
      if (key === 'threats') field('cat-threats-pill').hidden = !value;
      if (value) segments.push({ color, start: total, end: total + value });
      total += value;
    }
    const chart = field('chart');
    field('category-bar').hidden = chart.hidden = !domain || !total;
    chart.style.background = chart.hidden ? '' : 'conic-gradient(' + segments.map(({ color, start, end }) =>
      'var(--' + color + ') ' + (100 * start / total) + '% ' + (100 * end / total) + '%'
    ).join(', ') + ')';
  }
  let renderedLog = '';
  function renderActivityLog(entries, allowedDomains) {
    const card = field('activity-card');
    const listEl = field('activity-list');
    const countEl = field('activity-count');
    const items = Array.isArray(entries) ? entries : [];
    card.hidden = !domain || items.length === 0;
    countEl.textContent = items.length + (items.length === 1 ? ' bloqueo' : ' bloqueos');
    if (typeof document.createElement !== 'function' || !listEl || typeof listEl.appendChild !== 'function') return;
    const allowedSet = new Set(Array.isArray(allowedDomains) ? allowedDomains : []);
    const rows = items.slice(0, 25);
    // Keep scroll and keyboard focus when only the counters or AI status change.
    const signature = JSON.stringify(rows.map(item => item && [
      item.host, item.type, item.category, allowedSet.has(normalizeHost(item.host))
    ]));
    if (signature === renderedLog) return;
    renderedLog = signature;
    while (listEl.firstChild) listEl.removeChild(listEl.firstChild);
    for (const item of rows) {
      if (!item || !item.host) continue;
      const row = document.createElement('div');
      row.className = 'activity-row';
      const info = document.createElement('div');
      info.className = 'activity-info';
      const hostSpan = document.createElement('span');
      hostSpan.className = 'activity-host';
      hostSpan.textContent = String(item.host);
      const tag = document.createElement('span');
      tag.className = 'activity-tag ' + String(item.category || 'ad');
      tag.textContent = (CAT_LABELS[item.category] || 'Bloqueado') + (item.type ? ' · ' + item.type : '');
      info.appendChild(hostSpan);
      info.appendChild(tag);
      row.appendChild(info);
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'activity-allow';
      const cleanHost = normalizeHost(item.host);
      const isAllowed = allowedSet.has(cleanHost);
      btn.textContent = isAllowed ? 'Bloq.' : 'Permitir';
      btn.setAttribute('aria-label', (isAllowed ? 'Volver a bloquear ' : 'Permitir ') + cleanHost);
      btn.addEventListener('click', () => mutate(async () => {
        const result = await browser.runtime.sendMessage({ type: isAllowed ? 'UNALLOW_DOMAIN' : 'ALLOW_DOMAIN', domain: cleanHost });
        if (!result || !result.ok) throw userError('No se pudo cambiar la excepción para ' + cleanHost + '.');
        showMessage((isAllowed ? 'Bloqueo restaurado para ' : 'Permitido ') + cleanHost + '. Recarga para aplicar.');
      }));
      row.appendChild(btn);
      listEl.appendChild(row);
    }
  }
  async function refresh() {
    const id = ++refreshId;
    const [stats, stored] = await Promise.all([
      browser.runtime.sendMessage({ type: 'GET_STATS', tabId: currentTab ? currentTab.id : -1, host: domain }),
      browser.storage.local.get({ phantom_last_update: 0, phantom_update_results: [], disabled_domains: [], aiConfig: {}, aiStats: {}, aiStatus: null })
    ]);
    if (id !== refreshId) return;
    if (!stats || stats.ok !== true || !stats.settings) throw userError('No se pudo leer el estado de protección.');
    const globalOn = stats.settings.adblockEnabled === true;
    const siteOn = !stats.siteDisabled;
    field('adblock-toggle').checked = globalOn;
    field('privacy-toggle').checked = stats.settings.privacyEnabled === true;
    field('popup-block-toggle').checked = stats.settings.popupBlockEnabled !== false;
    field('annoyances-toggle').checked = stats.settings.annoyancesEnabled !== false;
    field('cryptominer-toggle').checked = stats.settings.cryptominerEnabled !== false;
    field('anti-block-toggle').checked = stats.settings.antiBlockEnabled === true;
    const level = ['balanced', 'strict', 'aggressive'].includes(stats.settings.protectionLevel) ? stats.settings.protectionLevel : 'balanced';
    for (const key of Object.keys(LEVEL_HINTS)) {
      const button = field('level-' + key);
      button.className = 'level-btn' + (level === key ? ' active' : '');
      button.setAttribute('aria-pressed', String(level === key));
    }
    field('level-hint').textContent = LEVEL_HINTS[level] || LEVEL_HINTS.balanced;
    field('site-toggle').checked = globalOn && siteOn;
    field('site-control').hidden = !domain;
    field('current-domain').textContent = domain || 'Página segura de Nexo';
    const inherited = (Array.isArray(stored.disabled_domains) ? stored.disabled_domains : [])
      .filter(value => typeof value === 'string').map(normalizeHost)
      .find(value => value !== domain && excludedBy(domain, value));
    field('site-hint').textContent = !domain
      ? 'Se activa al abrir un sitio web.'
      : !globalOn ? 'El bloqueo general está apagado.'
      : !siteOn && inherited ? 'Pausado por ' + inherited + '.'
      : siteOn ? 'Protección activa en este sitio.' : 'Protección pausada en este sitio.';
    field('site-blocks').textContent = domain ? Number(stats.tabBlocked || 0).toLocaleString('es') : '—';
    field('total-blocks').textContent = Number(stats.blockedCount || 0).toLocaleString('es');
    renderCategories(stats.categories);
    const zaps = Number(stats.userZaps) || 0;
    field('tools-card').hidden = !domain;
    field('clear-zaps').hidden = zaps <= 0;
    field('zaps-badge').textContent = zaps > 0 ? zaps + (zaps === 1 ? ' oculto' : ' ocultos') : 'Selector visual';
    renderActivityLog(stats.tabLog, stats.allowedDomains);
    const badge = field('shield-status');
    badge.textContent = !globalOn ? 'Apagado' : !domain ? 'Listo' : siteOn ? 'Activo' : 'Pausado aquí';
    badge.className = 'status-badge' + (!globalOn ? ' off' : siteOn && domain ? ' active' : '');
    const usage = stored.aiStats || {};
    const metric = key => Number.isSafeInteger(usage[key]) && usage[key] >= 0 ? usage[key] : 0;
    field('ai-tokens').textContent = metric('inputTokens') + metric('outputTokens') === 0 && metric('requests') && metric('requests') === metric('usageMissing') ? '—' : (metric('inputTokens') + metric('outputTokens')).toLocaleString('es');
    field('ai-detected').textContent = metric('detected').toLocaleString('es');
    field('ai-usage-note').textContent = metric('analyzed').toLocaleString('es') + ' analizados · ' +
      metric('requests').toLocaleString('es') + ' solicitudes' + (metric('local') ? ' · ' + metric('local').toLocaleString('es') + ' resueltos sin modelo' : '') +
      (function() {
        // Dominios publicitarios que la IA enseñó y que ya se bloquean en todas las páginas.
        const learned = stats.learnedDomains && typeof stats.learnedDomains === 'object' ? stats.learnedDomains : {};
        const blocked = Number(learned.blocked) || 0;
        const watching = Number(learned.watching) || 0;
        if (!blocked && !watching) return '';
        return ' · ' + blocked.toLocaleString('es') + (blocked === 1 ? ' dominio aprendido bloqueado' : ' dominios aprendidos bloqueados') +
          (watching ? ' (' + watching.toLocaleString('es') + ' en observación)' : '');
      })();
    const config = stored.aiConfig && typeof stored.aiConfig === 'object' ? stored.aiConfig : {};
    const authorized = globalThis.PhantomAIConfig.hostAllowed(config, host);
    const publicSite = globalThis.PhantomAIConfig.publicHost(host);
    const privateTab = Boolean(currentTab && currentTab.incognito);
    const inheritedAI = (config.excludedHosts || []).find(parent => parent !== host && excludedBy(host, parent));
    const hasBackup = Array.isArray(config.backups) && config.backups.some(backup =>
      backup && (backup.apiKey || backup.provider === 'custom')
    );
    const needsKey = Boolean(config.enabled && !config.apiKey && config.provider && config.provider !== 'custom' && !hasBackup);
    const canManage = config.enabled === true && config.consent === true && publicSite && !privateTab;
    scanAvailable = canManage && authorized && globalOn && siteOn && !needsKey;
    field('exclude-ai').hidden = !canManage || !authorized;
    field('allow-ai').hidden = !canManage || authorized || Boolean(inheritedAI);
    field('disable-ai').hidden = !config.enabled;
    field('ai-hint').textContent = privateTab ? 'Sin IA en pestañas privadas.'
      : !config.enabled ? 'La IA es opcional. Actívala en IA y memoria.'
      : !config.consent ? 'Revisa el consentimiento en IA y memoria.'
      : !publicSite ? 'El análisis solo está disponible en sitios web públicos.'
      : inheritedAI ? 'IA excluida por la regla de ' + inheritedAI + '. Revisa IA y memoria.'
      : !authorized ? 'Este sitio aún no tiene permiso para usar IA.'
      : !globalOn || !siteOn ? 'Activa la protección del sitio para analizarlo.'
      : '';
    field('ai-hint').hidden = !field('ai-hint').textContent;
    field('ai-mode').textContent = !config.enabled ? 'Apagada' : config.scope === 'public' ? 'Automática' : 'Sitios elegidos';
    // Resultado real de la última llamada: así se sabe si la IA funciona o por qué no.
    const aiState = stored.aiStatus && typeof stored.aiStatus === 'object' ? stored.aiStatus : null;
    const stateText = { ok: 'Conectada', auth: 'La API rechazó la clave', model: 'Modelo o dirección no encontrados',
      request: 'La API rechazó la solicitud', rate: 'Límite del proveedor o sin saldo', server: 'Fallo temporal del proveedor',
      timeout: 'El proveedor tardó demasiado', network: 'Sin conexión con el proveedor', format: 'Respuesta ilegible del modelo',
      refusal: 'El modelo declinó responder', unavailable: 'Ningún proveedor responde ahora' };
    const showState = Boolean(config.enabled && aiState && stateText[aiState.state]);
    field('ai-state').hidden = !showState;
    field('ai-state').textContent = showState
      ? (aiState.state === 'ok' ? '✓ ' : '✕ ') + stateText[aiState.state] + (aiState.http ? ' (HTTP ' + aiState.http + ')' : '') +
        // Quién respondió: si fue un respaldo, el principal está fallando.
        (aiState.label && aiState.via && aiState.via !== 'primary' ? ' · vía ' + aiState.label : '') +
        (aiState.state === 'ok' ? '' : '.')
      : '';
    field('ai-state').className = 'ai-state' + (showState ? (aiState.state === 'ok' ? ' good' : ' bad') : '');
    // Lo que la IA hizo en ESTA página: prueba visible de que trabaja.
    const page = stats.tabAi && typeof stats.tabAi === 'object' ? stats.tabAi : null;
    const pageNumber = key => page && Number.isSafeInteger(page[key]) && page[key] >= 0 ? page[key] : 0;
    let pageText = '';
    const sourceNames = { local: 'locales', model: 'del modelo', memory: 'de memoria', cache: 'de caché' };
    const sources = Object.keys(sourceNames).filter(key => pageNumber(key)).map(key => pageNumber(key) + ' ' + sourceNames[key]).join(' · ');
    if (needsKey) pageText = 'Falta la clave API. Añádela en IA y memoria.';
    else if(scanAvailable && page && page.code==='reset') pageText='Memoria borrada: contenido restaurado.';
    else if(scanAvailable && page && ['auth','model','request','network','timeout','format','server','rate'].includes(page.code)) pageText='Pendiente: '+(stateText[page.code]||'revisa la conexión')+'.';
    else if (scanAvailable && page && pageNumber('analyzed')) {
      pageText = 'Esta página: ' + pageNumber('analyzed') + ' revisados · ' + pageNumber('hidden') + ' ocultos' + (sources ? ' (' + sources + ')' : '') + '.';
    } else if (scanAvailable && page && page.code === 'idle') {
      pageText = 'Esta página: nada sospechoso por ahora.';
    } else if (scanAvailable && page && ['busy', 'budget', 'cooldown'].includes(page.code)) {
      pageText = 'Esta página: en espera por el límite de solicitudes.';
    } else if (scanAvailable && (!page || page.code !== 'limit')) {
      pageText = 'Sin análisis registrado en esta página.';
    }
    if(scanAvailable && page && pageNumber('analyzed') && ['busy','budget','cooldown'].includes(page.code))pageText+=' El resto, en espera.';
    if (scanAvailable && page && page.code === 'limit') pageText += ' Límite de análisis alcanzado.';
    if(page && page.memoryError)pageText+=' Error de memoria.';
    pageText = pageText.trim();
    field('ai-page').hidden = !pageText;
    field('ai-page').textContent = pageText;
    field('ai-page').className = 'ai-page' + (needsKey ? ' bad' : page && pageNumber('hidden') ? ' good' : '');
    const last = Number(stored.phantom_last_update) || 0;
    const results = Array.isArray(stored.phantom_update_results) ? stored.phantom_update_results : [];
    const rules = stats.rules && typeof stats.rules === 'object' ? stats.rules : {};
    const ruleTotal = (Number(rules.network) || 0) + (Number(rules.cosmetic) || 0);
    // Una lista opcional caída no es una actualización incompleta.
    field('last-update').textContent = (results.some(result => !result || (!result.ok && !result.optional))
      ? 'Listas: actualización parcial'
      : last ? 'Listas: ' + new Date(last).toLocaleDateString('es', { day: 'numeric', month: 'short' }) : 'Reglas incluidas') +
      (ruleTotal ? ' · ' + ruleTotal.toLocaleString('es') + ' reglas' : '');
    loaded = true;
    controls();
  }
  async function mutate(operation) {
    if (busy || !loaded) return;
    busy = true; controls();
    try { await operation(); await refresh(); }
    catch (error) {
      try { await refresh(); } catch (_) { loaded = false; }
      showMessage(error.userFacing ? error.message : 'No se pudo guardar el cambio. Inténtalo de nuevo.', true);
    } finally { busy = false; controls(); }
  }
  try {
    const tabs = await browser.tabs.query({ active: true, currentWindow: true });
    currentTab = tabs[0] || null;
    if (currentTab && currentTab.url) {
      const url = new URL(currentTab.url);
      if (url.protocol === 'http:' || url.protocol === 'https:') { host = url.hostname.toLowerCase(); domain = normalizeHost(host); }
    }
  } catch (_) { showMessage('No se pudo leer la pestaña. Abre el panel de nuevo desde una web.', true); }
  for (const [id, level, label] of [
    ['level-balanced', 'balanced', 'Estándar'],
    ['level-strict', 'strict', 'Estricto'],
    ['level-aggressive', 'aggressive', 'Máximo']
  ]) {
    field(id).addEventListener('click', () => mutate(async () => {
      const res = await browser.runtime.sendMessage({ type: 'SET_LEVEL', level });
      if (!res || !res.ok) throw userError('No se pudo cambiar el nivel de protección.');
      showMessage('Nivel ' + label + ' aplicado. Recarga para reforzar esta página.');
    }));
  }
  field('start-zapper').addEventListener('click', () => mutate(async () => {
    if (!currentTab) return;
    const res = await browser.runtime.sendMessage({ type: 'START_ZAPPER', tabId: currentTab.id });
    if (!res || !res.ok) throw userError(res && res.error || 'No se pudo iniciar el selector visual.');
  }));
  field('clear-zaps').addEventListener('click', () => mutate(async () => {
    if (!domain) return;
    const result = await browser.runtime.sendMessage({ type: 'CLEAR_SITE_ZAPS', host: domain });
    if (!result || !result.ok) throw userError('No se pudieron restaurar los elementos.');
    showMessage('Elementos ocultados manualmente restaurados en ' + domain + '.');
  }));
  field('configure-ai').addEventListener('click', () => {
    browser.runtime.openOptionsPage().catch(() => showMessage('No se pudieron abrir los ajustes de IA.', true));
  });
  field('allow-ai').addEventListener('click', () => mutate(async () => {
    if (!host || field('allow-ai').hidden) return;
    const stored = await browser.storage.local.get({ aiConfig: {} });
    const current = stored.aiConfig || {};
    if (current.enabled !== true || current.consent !== true) throw userError('Revisa el consentimiento en IA y memoria.');
    const config = globalThis.PhantomAIConfig.validate(Object.assign({}, current, {
      allowedHosts: [...new Set([...(current.allowedHosts || []), host])],
      excludedHosts: (current.excludedHosts || []).filter(value => value !== host)
    }));
    if (!globalThis.PhantomAIConfig.hostAllowed(config, host)) throw userError('Revisa las exclusiones en IA y memoria.');
    await browser.storage.local.set({ aiConfig: config });
    showMessage('IA autorizada en ' + host + '. Recarga la página o pulsa «Analizar página».');
  }));
  field('exclude-ai').addEventListener('click', () => mutate(async () => {
    if (!host || field('exclude-ai').hidden) return;
    const stored = await browser.storage.local.get({ aiConfig: {} });
    const config = globalThis.PhantomAIConfig.validate(Object.assign({}, stored.aiConfig, {
      excludedHosts: [...new Set([...(stored.aiConfig.excludedHosts || []), host])]
    }));
    await browser.storage.local.set({ aiConfig: config });
    showMessage('IA excluida en este sitio y sus subdominios. El bloqueo local continúa.');
  }));
  field('disable-ai').addEventListener('click', () => mutate(async () => {
    const stored = await browser.storage.local.get({ aiConfig: {} });
    await browser.storage.local.set({ aiConfig: Object.assign({}, stored.aiConfig, { enabled: false, consent: false }) });
    showMessage('IA desactivada en todos los sitios. El bloqueo local continúa.');
  }));
  field('scan-ai').addEventListener('click', () => mutate(async () => {
    if (!scanAvailable || !currentTab) return;
    showMessage('Analizando posibles anuncios…');
    let result;
    try { result = await browser.tabs.sendMessage(currentTab.id, { type: 'AI_SCAN' }, { frameId: 0 }); }
    catch (_) { throw userError('Recarga esta página para habilitar el análisis de IA.'); }
    if (!result || !result.ok) throw userError(result && result.error || 'Revisa la configuración y los permisos de IA.');
    showMessage(Number(result.analyzed || 0) + ' candidatos analizados · ' + Number(result.hidden || 0) + ' ocultados.');
  }));
  field('site-toggle').addEventListener('change', () => {
    const enabled = field('site-toggle').checked;
    mutate(async () => {
      if (!domain) return;
      const stored = await browser.storage.local.get({ disabled_domains: [] });
      let list = (Array.isArray(stored.disabled_domains) ? stored.disabled_domains : []).filter(value => typeof value === 'string').map(normalizeHost);
      // The background applies parent-domain exceptions to their subdomains too.
      // Remove the responsible parent when re-enabling, not just an exact hostname.
      list = list.filter(entry => enabled ? !excludedBy(domain, entry) : entry !== domain);
      if (!enabled) list.push(domain);
      await browser.storage.local.set({ disabled_domains: [...new Set(list)] });
      if (currentTab) browser.tabs.reload(currentTab.id).catch(() => {});
      showMessage(enabled ? 'Protección activada. Se recargará la página.' : 'Protección pausada. Se recargará la página.');
    });
  });
  field('adblock-toggle').addEventListener('change', () => {
    const enabled = field('adblock-toggle').checked;
    mutate(async () => {
      await browser.storage.local.set({ adblockEnabled: enabled });
      if (currentTab && domain) browser.tabs.reload(currentTab.id).catch(() => {});
      showMessage(enabled ? 'Bloqueo local activado.' : 'Bloqueo local desactivado.');
    });
  });
  field('annoyances-toggle').addEventListener('change', () => {
    const enabled = field('annoyances-toggle').checked;
    mutate(async () => {
      await browser.storage.local.set({ annoyancesEnabled: enabled });
      showMessage(enabled ? 'Avisos de cookies y molestias ocultos.' : 'Avisos de cookies permitidos.');
    });
  });
  field('cryptominer-toggle').addEventListener('change', () => {
    const enabled = field('cryptominer-toggle').checked;
    mutate(async () => {
      await browser.storage.local.set({ cryptominerEnabled: enabled });
      showMessage(enabled ? 'Bloqueo de criptomineros activado.' : 'Bloqueo de criptomineros desactivado.');
    });
  });
  field('anti-block-toggle').addEventListener('change', () => {
    const enabled=field('anti-block-toggle').checked;
    mutate(async()=>{await browser.storage.local.set({antiBlockEnabled:enabled});showMessage('Scriptlets anti-bloqueo '+(enabled?'activados':'desactivados')+'. Recarga para aplicarlo.');});
  });
  field('popup-block-toggle').addEventListener('change', () => {
    const enabled = field('popup-block-toggle').checked;
    mutate(async () => {
      await browser.storage.local.set({ popupBlockEnabled: enabled });
      showMessage(enabled ? 'Ventanas emergentes bloqueadas.' : 'Ventanas emergentes permitidas.');
    });
  });
  field('privacy-toggle').addEventListener('change', () => {
    const enabled = field('privacy-toggle').checked;
    mutate(async () => { await browser.storage.local.set({ privacyEnabled: enabled }); showMessage('Protección anti-huellas ' + (enabled ? 'activada' : 'desactivada') + '. Recarga para aplicarla.'); });
  });
  field('update-lists').addEventListener('click', () => mutate(async () => {
    showMessage('Descargando listas…');
    const results = await browser.runtime.sendMessage({ type: 'FORCE_UPDATE' });
    if (!Array.isArray(results)) throw userError(results && results.error || 'No se pudieron actualizar las listas.');
    const count = results.filter(result => result && result.ok).length;
    const required = results.filter(result => result && !result.optional);
    showMessage(count + ' de ' + results.length + ' listas actualizadas.', required.some(result => !result.ok));
  }));
  field('reset-stats').addEventListener('click', () => { field('reset-confirm').hidden = false; field('cancel-reset').focus(); });
  field('cancel-reset').addEventListener('click', () => { field('reset-confirm').hidden = true; field('reset-stats').focus(); });
  field('confirm-reset').addEventListener('click', () => mutate(async () => {
    const result = await browser.runtime.sendMessage({ type: 'RESET_STATS' });
    if (!result || !result.ok) throw userError('No se pudieron reiniciar los contadores.');
    field('reset-confirm').hidden = true;
    field('reset-stats').focus();
    showMessage('Contadores reiniciados.');
  }));
  const changed = (values, area) => {
    if (area === 'local' && ['adblockEnabled','privacyEnabled','popupBlockEnabled','antiBlockEnabled','protectionLevel','annoyancesEnabled','cryptominerEnabled','gpcEnabled','disabled_domains','allowed_domains','user_cosmetic_rules','aiConfig','aiStats','aiStatus','blockedCount','phantom_last_update','phantom_update_results'].some(key => key in values)) {
      refresh().catch(() => showMessage('No se pudo actualizar el estado de protección.', true));
    }
  };
  if (browser.storage.onChanged) browser.storage.onChanged.addListener(changed);
  const activityChanged=message=>{if(message && message.type==='AI_ACTIVITY_UPDATED' && currentTab && message.tabId===currentTab.id)refresh().catch(()=>{});};
  if(browser.runtime.onMessage)browser.runtime.onMessage.addListener(activityChanged);
  window.addEventListener('pagehide', () => {
    if(browser.runtime.onMessage)browser.runtime.onMessage.removeListener(activityChanged);
    if (browser.storage.onChanged && browser.storage.onChanged.removeListener) browser.storage.onChanged.removeListener(changed);
  }, { once: true });
  try { await refresh(); }
  catch (_) { showMessage('No se pudo conectar con el bloqueador. Abre el panel de nuevo.', true); }
});
