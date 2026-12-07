(() => {
  "use strict";

  /*
   * Puente interno de Nexo: detecta video HTML5 para el mini
   * reproductor (PiP) y protege la reproducción en segundo plano.
   *
   * Privacidad: nunca envía URL, título ni contenido de la página.
   * Rendimiento: no trabaja en pestañas ocultas (salvo en PiP), limita el
   * escaneo de Shadow DOM y solo informa cuando el estado cambia.
   *
   * El aspecto del mini video vive en pip.css (Nexo lo aplica como hoja
   * construida), aquí solo se marcan el video y sus ancestros con clases.
   *
   * Habla con Nexo por `browser.runtime` (bridge-shim.js sobre
   * window.cefriumQuery): connectNative, sendNativeMessage y sendMessage.
   */

  const REPORT_DEBOUNCE_MS = 250;
  const POLL_INTERVAL_MS = 2000;
  const SHADOW_SCAN_INTERVAL_MS = 5000;
  // Si una página no usa Shadow DOM, espaciar los escaneos (hasta 1 min).
  const SHADOW_SCAN_MAX_INTERVAL_MS = 60000;
  const HEARTBEAT_MS = 10000;
  const RECONNECT_MIN_MS = 500;
  const RECONNECT_MAX_MS = 30000;

  // Algunos sitios pausan el video al redimensionarlo, cambiar anuncios o
  // renovar el reproductor. Limitar la recuperación por ventana móvil.
  const PIP_RESUME_WINDOW_MS = 10000;
  const PIP_MAX_AUTO_RESUMES = 3;

  let port = null;
  let reconnectTimer = 0;
  let reconnectDelay = RECONNECT_MIN_MS;
  let backgroundMedia = true;
  let visibilityHandler = null;
  let pipVideo = null;
  let pipAncestors = [];
  let pipActive = false;
  let pipResumeAttempts = [];
  let pipResumeTimer = 0;
  let pipShouldResume = false;
  let pipUserPaused = false;
  let reportTimer = 0;
  let lastStateKey = "";
  let lastReportAt = 0;
  let lastShadowScanAt = 0;
  let shadowScanInterval = SHADOW_SCAN_INTERVAL_MS;
  let shadowVideos = [];
  let videoKnown = false;
  // Este documento es un iframe (reproductores incrustados de otro dominio).
  const isSubframe = (function() { try { return Boolean(window.top) && window !== window.top; } catch (_) { return true; } })();
  // Un iframe ya informó de un video: debe avisar también cuando desaparece.
  let subframeReported = false;

  function installVisibilityGuard() {
    if (visibilityHandler) return;

    visibilityHandler = event => {
      // Nexo necesita reevaluar el estado al volver a primer plano.
      scheduleVideoReport();

      /*
       * PiP continúa visible para el usuario. Segundo plano solo se
       * protege si la opción está activa Y algo se está reproduciendo:
       * ocultar el evento a todas las páginas las mantenía animando y
       * consumiendo batería en segundo plano.
       * No llamamos play() aquí: el motor mantiene el estado del decoder.
       */
      if (pipActive || (backgroundMedia && mediaPlaying())) {
        event.stopImmediatePropagation();
      }
    };

    window.addEventListener("visibilitychange", visibilityHandler, true);
    document.addEventListener("visibilitychange", visibilityHandler, true);
  }

  function mediaPlaying() {
    try {
      if (navigator.mediaSession && navigator.mediaSession.playbackState === "playing") return true;
    } catch (_) {}
    try {
      for (const media of document.querySelectorAll("video, audio")) {
        if (!media.paused && !media.ended) return true;
      }
    } catch (_) {}
    return collectVideos().some(isPlaying);
  }

  function applyState(state) {
    if (!state || typeof state !== "object") return;
    backgroundMedia = state.backgroundMedia !== false;
    // Solo los mensajes que traen el modo nocturno lo cambian (otras respuestas parciales no lo apagan).
    if (typeof state.night === "boolean") {
      setNight(
        state.night,
        typeof state.nightBackground === "string" ? state.nightBackground : "",
        typeof state.darkStrategy === "string" ? state.darkStrategy : "hybrid",
        state.darkOled === true,
        state.nightException === true
      );
    }
  }

  // ---------------------------------------------------------------
  // Nexo Dark Engine (híbrido temprano + Dark Reader bajo demanda)
  // ---------------------------------------------------------------

  const night = { want: false, background: "#0c1222", active: false, loading: null, waiting: false, earlyStyle: null, controller: null };

  if (globalThis.nexoDarkEngine && typeof globalThis.nexoDarkEngine.createController === "function") {
    night.controller = globalThis.nexoDarkEngine.createController({
      document,
      window,
      loadDarkReader: () => loadDarkReader(),
      getDarkReader: () => (typeof DarkReader !== "undefined" ? DarkReader : null)
    });
    night.controller.bootstrapEarly();
  }

  // Fallback de primer render si dark-engine.js no está cargado (entornos de prueba aislados).
  function applyEarlyNight(enabled) {
    try {
      const root = document.documentElement;
      if (!root) return;
      root.toggleAttribute("data-nexo-night", enabled);
      if (enabled && !night.earlyStyle) {
        const style = document.createElement("style");
        style.id = "nexo-early-night";
        style.textContent = "html[data-nexo-night=\"true\"],html[data-nexo-night=\"true\"] body{background:#0c1222;color:#e8e6e3;}";
        (root.head || root).appendChild(style);
        night.earlyStyle = style;
      } else if (!enabled && night.earlyStyle) {
        night.earlyStyle.remove();
        night.earlyStyle = null;
      }
    } catch (_) {}
  }

  function parseColor(value) {
    const match = /rgba?\(([^)]+)\)/.exec(String(value || ""));
    if (!match) return null;
    const parts = match[1].split(/[ ,/]+/).filter(Boolean).map(Number);
    return { r: parts[0], g: parts[1], b: parts[2], a: parts.length > 3 ? parts[3] : 1 };
  }

  /** La página ya es oscura (fondo oscuro o solo esquema oscuro): no se toca. */
  function pageAlreadyDark() {
    try {
      const meta = document.querySelector && document.querySelector('meta[name="color-scheme"]');
      const scheme = String(meta && meta.content || "").toLowerCase();
      if (/\bdark\b/.test(scheme) && !/\blight\b/.test(scheme)) return true;
      for (const element of [document.body, document.documentElement]) {
        if (!element) continue;
        const color = parseColor(getComputedStyle(element).backgroundColor);
        if (!color || color.a < 0.5) continue;
        const luminance = (0.2126 * color.r + 0.7152 * color.g + 0.0722 * color.b) / 255;
        return luminance < 0.35;
      }
    } catch (_) {}
    return false;
  }

  function darkReaderReady() {
    return typeof DarkReader !== "undefined" && DarkReader && typeof DarkReader.enable === "function";
  }

  function loadDarkReader() {
    if (darkReaderReady()) return Promise.resolve(true);
    if (night.loading) return night.loading;
    let request;
    try {
      request = browser.runtime.sendMessage({ type: "nexo_dark_load" });
    } catch (_) { request = null; }
    night.loading = Promise.resolve(request).then(() => darkReaderReady(), () => false)
      .then(ok => { if (!ok) night.loading = null; return ok; });
    return night.loading;
  }

  function enableNight() {
    if (!night.want || night.active) return;
    if (pageAlreadyDark()) return;
    loadDarkReader().then(ok => {
      if (!ok || !night.want || night.active || pageAlreadyDark()) return;
      try {
        DarkReader.setFetchMethod(url => fetch(url, { credentials: "omit" }));
        DarkReader.enable({ brightness: 100, contrast: 95, sepia: 0,
          darkSchemeBackgroundColor: night.background, darkSchemeTextColor: "#e8e6e3" });
        night.active = true;
      } catch (_) {}
    });
  }

  function setNight(want, background, strategy, oled, excluded) {
    if (/^#[0-9a-f]{6}$/i.test(background)) night.background = background;
    night.want = want;
    if (night.controller) {
      night.controller.applyConfig({
        enabled: want,
        background: night.background,
        strategy: strategy || "hybrid",
        oled: Boolean(oled),
        excluded: Boolean(excluded)
      });
      night.active = want && !excluded;
      return;
    }
    applyEarlyNight(want);
    if (!want) {
      if (night.active && darkReaderReady()) { try { DarkReader.disable(); } catch (_) {} }
      night.active = false;
      return;
    }
    if (night.active) {
      try { DarkReader.enable({ brightness: 100, contrast: 95, sepia: 0,
        darkSchemeBackgroundColor: night.background, darkSchemeTextColor: "#e8e6e3" }); } catch (_) {}
      return;
    }
    enableNight();
  }

  installVisibilityGuard();

  // ---------------------------------------------------------------
  // Búsqueda de video
  // ---------------------------------------------------------------

  // Límite por pasada: una página enorme no bloquea el hilo buscando Shadow DOM.
  const SHADOW_SCAN_BUDGET = 20000;
  let shadowBudget = 0;

  function collectShadowVideos(root, output, depth) {
    if (!root || depth > 8 || shadowBudget <= 0) return;

    try {
      for (const element of root.querySelectorAll("*")) {
        if (--shadowBudget <= 0) return;
        const shadow = element.shadowRoot;
        if (!shadow) continue;

        for (const video of shadow.querySelectorAll("video")) {
          if (!output.includes(video)) output.push(video);
        }
        collectShadowVideos(shadow, output, depth + 1);
      }
    } catch (_) {}
  }

  function collectVideos() {
    const videos = Array.from(document.getElementsByTagName("video"));
    if (videos.length) return videos;

    // El recorrido completo del DOM es caro: hacerlo con poca frecuencia
    // y cada vez menos si la página no tiene videos en Shadow DOM.
    const now = Date.now();
    if (now - lastShadowScanAt >= shadowScanInterval) {
      lastShadowScanAt = now;
      const found = [];
      shadowBudget = SHADOW_SCAN_BUDGET;
      // Pestaña oculta: no se recorre el DOM (se conserva lo último encontrado).
      if (document.visibilityState === "hidden") return shadowVideos.filter(video => video.isConnected);
      collectShadowVideos(document, found, 0);
      shadowVideos = found;
      shadowScanInterval = found.length
        ? SHADOW_SCAN_INTERVAL_MS
        : Math.min(shadowScanInterval * 2, SHADOW_SCAN_MAX_INTERVAL_MS);
    }

    return shadowVideos.filter(video => video.isConnected);
  }

  function visibleEnough(video) {
    try {
      const rect = video.getBoundingClientRect();
      const style = getComputedStyle(video);

      return (
        rect.width >= 80 &&
        rect.height >= 45 &&
        style.display !== "none" &&
        style.visibility !== "hidden"
      );
    } catch (_) {
      return true;
    }
  }

  function videoArea(video) {
    return (
      Number(video.videoWidth || video.clientWidth || 0) *
      Number(video.videoHeight || video.clientHeight || 0)
    );
  }

  function isPlaying(video) {
    return !video.paused && !video.ended;
  }

  function hasMedia(video) {
    return video.readyState > 0 || !!video.currentSrc;
  }

  function bestVideo(videos, preferPlaying) {
    const candidates = preferPlaying ? videos.filter(isPlaying) : videos;
    if (!candidates.length) return null;

    return candidates
      .slice()
      .sort((a, b) => videoArea(b) - videoArea(a))[0] || null;
  }

  function pickPipVideo() {
    const all = collectVideos();
    const visible = all.filter(visibleEnough);

    // Si el video actual sigue siendo válido, no saltar a otro.
    if (pipVideo && pipVideo.isConnected && all.includes(pipVideo) && hasMedia(pipVideo)) {
      // Los sitios pueden conservar el elemento anterior al cambiar de anuncio/video.
      return isPlaying(pipVideo) || pipUserPaused
        ? pipVideo
        : bestVideo(all.filter(hasMedia), true) || pipVideo;
    }

    // En la ventana pequeña de PiP el sitio puede encoger u ocultar el
    // reproductor: si ninguno es "visible", usar cualquiera con medios.
    const withMedia = all.filter(hasMedia);
    return (
      bestVideo(visible, true) ||
      bestVideo(withMedia, true) ||
      bestVideo(visible, false) ||
      bestVideo(withMedia, false)
    );
  }

  // ---------------------------------------------------------------
  // Mini video (PiP)
  // ---------------------------------------------------------------

  function onPipVideoPause() {
    if (!pipActive || pipUserPaused || !pipShouldResume || pipResumeTimer) return;
    const video = pipVideo;
    if (!video || !video.isConnected || !video.paused || video.ended || video.error) return;

    // Presupuesto móvil: recuperar pausas tardías sin entrar en un bucle de play().
    const now = Date.now();
    pipResumeAttempts = pipResumeAttempts.filter(time => now - time < PIP_RESUME_WINDOW_MS);
    if (pipResumeAttempts.length >= PIP_MAX_AUTO_RESUMES) return;
    pipResumeTimer = setTimeout(() => {
      pipResumeTimer = 0;
      if (pipActive && !pipUserPaused && pipShouldResume && video === pipVideo &&
          video.isConnected && video.paused && !video.ended && !video.error) {
        if (pickPipVideo() !== video) {
          refreshPipIsolation();
          return;
        }
        pipResumeAttempts.push(Date.now());
        video.play().catch(() => {});
      }
    }, 150);
  }

  function clearPipIsolation() {
    removePipMask();
    clearTimeout(pipResumeTimer);
    pipResumeTimer = 0;
    document.documentElement.classList.remove("nexo-pip-root");

    if (pipVideo) {
      pipVideo.classList.remove("nexo-pip-video");
      pipVideo.removeEventListener("pause", onPipVideoPause, true);
    }

    for (const ancestor of pipAncestors) {
      ancestor.classList.remove("nexo-pip-ancestor");
    }

    pipVideo = null;
    pipAncestors = [];
  }

  function ancestorsFor(video) {
    const ancestors = [];
    let current = video.parentElement;

    while (current) {
      if (current === document.body || current === document.documentElement) break;
      ancestors.push(current);

      if (current.parentElement) {
        current = current.parentElement;
      } else {
        // Salir de un Shadow DOM hacia su elemento anfitrión.
        const root = current.getRootNode && current.getRootNode();
        current = root && root.host ? root.host : null;
      }
    }

    return ancestors;
  }

  function isolate(video) {
    const ancestors = ancestorsFor(video);
    if (video === pipVideo &&
        ancestors.length === pipAncestors.length &&
        ancestors.every((ancestor, index) => ancestor === pipAncestors[index]) &&
        video.isConnected &&
        pipAncestors.every(a => a.isConnected && a.classList.contains("nexo-pip-ancestor")) &&
        video.classList.contains("nexo-pip-video")) {
      // YouTube y otros reescriben className del <html>: volver a ponerla.
      document.documentElement.classList.add("nexo-pip-root");
      return;
    }

    clearPipIsolation();
    pipVideo = video;
    pipAncestors = ancestors;
    for (const ancestor of pipAncestors) ancestor.classList.add("nexo-pip-ancestor");
    video.classList.add("nexo-pip-video");
    video.addEventListener("pause", onPipVideoPause, true);
    document.documentElement.classList.add("nexo-pip-root");
  }

  /*
   * isolateCss=false: Nexo hace zoom nativo sobre el rectángulo del video y la
   * página no se modifica ni se redimensiona. Solo se vigilan las pausas.
   */
  let pipIsolateCss = true;

  function trackWithoutIsolation(video) {
    if (pipVideo !== video) {
      clearPipIsolation();
      pipVideo = video;
      video.addEventListener("pause", onPipVideoPause, true);
    }
    updatePipMask();
  }

  /*
   * Máscara negra con un hueco exacto sobre el video (modo recorte nativo).
   * Android dibuja la ventana PiP con un margen para la sombra; sin máscara,
   * en ese margen asomaba el encabezado del sitio. Es un elemento fijo y
   * transparente en el centro: no cambia el layout ni el tamaño de la página.
   */
  let pipMask = null;

  function updatePipMask() {
    if (!pipActive || pipIsolateCss || !pipVideo || !pipVideo.isConnected) {
      removePipMask();
      return;
    }
    let r;
    try { r = pipVideo.getBoundingClientRect(); } catch (_) { return; }

    if (!pipMask || !pipMask.isConnected) {
      pipMask = document.createElement("div");
      pipMask.setAttribute("aria-hidden", "true");
      document.documentElement.appendChild(pipMask);
    }
    const set = (name, value) => pipMask.style.setProperty(name, value, "important");
    set("all", "initial");
    set("position", "fixed");
    set("left", `${r.left}px`);
    set("top", `${r.top}px`);
    set("width", `${r.width}px`);
    set("height", `${r.height}px`);
    set("box-shadow", "0 0 0 100vmax #000");
    set("background", "transparent");
    set("pointer-events", "none");
    set("z-index", "2147483647");
    set("display", "block");
  }

  function removePipMask() {
    if (pipMask) {
      try { pipMask.remove(); } catch (_) {}
      pipMask = null;
    }
  }

  function setPipIsolation(active, resume, isolateCss) {
    const wasActive = pipActive;
    pipActive = active === true;
    if(document.documentElement && document.documentElement.setAttribute) document.documentElement.setAttribute("data-nexo-pip-active",String(pipActive));
    if(typeof Event === "function")document.dispatchEvent(new Event("nexo:pip-state"));
    if (pipActive) pipIsolateCss = isolateCss !== false;

    if (!pipActive) {
      clearPipIsolation();
      pipShouldResume = false;
      pipUserPaused = false;
      return;
    }

    if (nexoPlayerActive) setNexoPlayerMode(false, false);

    if (!wasActive) {
      pipResumeAttempts = [];
      pipUserPaused = false;
      pipShouldResume = resume === true;
    }

    const video = pickPipVideo();
    if (!video) return;

    if (!wasActive || resume) {
      pipShouldResume = pipShouldResume || resume === true || isPlaying(video);
    }

    if (pipIsolateCss) isolate(video); else trackWithoutIsolation(video);

    // Si el sitio ya pausó el video durante la transición, reanudarlo.
    if (pipShouldResume && video.paused && !video.ended) onPipVideoPause();
  }

  function refreshPipIsolation() {
    if (!pipActive) return;
    const video = pickPipVideo();
    if (video) {
      if (pipIsolateCss) isolate(video); else trackWithoutIsolation(video);
      onPipVideoPause();
    }
  }

  // ---------------------------------------------------------------
  // Reproductor nativo HTML5 de Nexo (modo cine)
  // ---------------------------------------------------------------

  let nexoPlayerActive = false;
  let nexoPlayerTarget = null;
  let nexoPlayerAncestors = [];
  let nexoPlayerPrevControls = null;

  function clearNexoPlayerIsolation() {
    try {
      if (document.documentElement) document.documentElement.classList.remove("nexo-player-root");
    } catch (_) {}
    if (nexoPlayerTarget) {
      try { nexoPlayerTarget.classList.remove("nexo-player-video"); } catch (_) {}
      if (nexoPlayerPrevControls !== null && String(nexoPlayerTarget.tagName || "").toUpperCase() === "VIDEO") {
        try { nexoPlayerTarget.controls = nexoPlayerPrevControls; } catch (_) {}
      }
    }
    for (const ancestor of nexoPlayerAncestors) {
      try { ancestor.classList.remove("nexo-player-ancestor"); } catch (_) {}
    }
    nexoPlayerTarget = null;
    nexoPlayerAncestors = [];
    nexoPlayerPrevControls = null;
  }

  function applyNexoPlayerIsolation(target) {
    if (!target || !document.documentElement) return;
    const ancestors = ancestorsFor(target);
    if (target === nexoPlayerTarget &&
        ancestors.length === nexoPlayerAncestors.length &&
        ancestors.every((a, i) => a === nexoPlayerAncestors[i]) &&
        target.isConnected &&
        nexoPlayerAncestors.every(a => a.isConnected && a.classList.contains("nexo-player-ancestor")) &&
        target.classList.contains("nexo-player-video")) {
      document.documentElement.classList.add("nexo-player-root");
      return;
    }
    clearNexoPlayerIsolation();
    nexoPlayerTarget = target;
    nexoPlayerAncestors = ancestors;
    for (const ancestor of nexoPlayerAncestors) ancestor.classList.add("nexo-player-ancestor");
    target.classList.add("nexo-player-video");
    if (String(target.tagName || "").toUpperCase() === "VIDEO") {
      try {
        nexoPlayerPrevControls = Boolean(target.controls);
        target.controls = false;
      } catch (_) {}
    }
    document.documentElement.classList.add("nexo-player-root");
  }

  function pickPlayerIframe() {
    let best = null;
    let bestArea = 0;
    try {
      const frames = document.querySelectorAll("iframe");
      for (const frame of frames) {
        const rect = frame.getBoundingClientRect ? frame.getBoundingClientRect() : null;
        if (!rect || rect.width < 200 || rect.height < 120) continue;
        const area = rect.width * rect.height;
        if (area > bestArea) { best = frame; bestArea = area; }
      }
    } catch (_) {}
    return best;
  }

  function setNexoPlayerMode(active, shouldPlay) {
    nexoPlayerActive = active === true;
    if (!nexoPlayerActive) {
      clearNexoPlayerIsolation();
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    const video = pipVideo || pickPipVideo() || captionVideo();
    if (video) {
      applyNexoPlayerIsolation(video);
      if (shouldPlay && video.paused) {
        try { video.play().catch(() => {}); } catch (_) {}
      }
    } else if (window === window.top) {
      const iframe = pickPlayerIframe();
      if (iframe) applyNexoPlayerIsolation(iframe);
    }
    lastStateKey = "";
    reportVideoState();
  }

  function refreshNexoPlayerIsolation() {
    if (!nexoPlayerActive || pipActive) return;
    if (nexoPlayerTarget && nexoPlayerTarget.isConnected) {
      applyNexoPlayerIsolation(nexoPlayerTarget);
      return;
    }
    const video = pickPipVideo() || captionVideo();
    if (video) applyNexoPlayerIsolation(video);
  }

  function pipCommand(command) {
    const playerVideo = nexoPlayerTarget && String(nexoPlayerTarget.tagName || "").toUpperCase() === "VIDEO" && nexoPlayerTarget.isConnected
      ? nexoPlayerTarget
      : null;
    const video = pipVideo || playerVideo || pickPipVideo();
    if (!video) return;

    if (command === "pause" || (command === "toggle" && !video.paused)) {
      pipUserPaused = true;
      pipShouldResume = false;
      clearTimeout(pipResumeTimer);
      pipResumeTimer = 0;
      video.pause();
    } else if (command === "play" || command === "toggle") {
      pipUserPaused = false;
      pipShouldResume = true;
      pipResumeAttempts = [];
      video.play().catch(() => {});
    } else if (command === "seek_backward" || command === "seek_forward") {
      // En directo, limitar el salto a la ventana realmente disponible.
      seekVideo(video, mediaTime(video) + (command === "seek_backward" ? -10 : 10));
    }
    lastStateKey = "";
    scheduleVideoReport();
  }

  // ---------------------------------------------------------------
  // Recuperación al volver a primer plano
  // ---------------------------------------------------------------

  /*
   * Al salir de la app Android destruye la superficie de video y puede
   * liberar el decodificador. Al volver, algunos reproductores (sobre todo
   * los de MSE, como YouTube) quedan con el último cuadro congelado y no
   * avanzan aunque se pulse reproducir. Un salto al mismo instante
   * reconstruye la cadena de decodificación sin recargar la página.
   */
  const RECOVERY_DELAY_MS = 450;
  const RECOVERY_CHECK_MS = 1300;
  const RECOVERY_WINDOW_MS = 20000;
  const pausedAt = new WeakMap();
  let backgroundSnapshot = null;
  let foregroundAt = 0;

  document.addEventListener("pause", event => {
    if (event.target && typeof event.target.pause === "function") pausedAt.set(event.target, Date.now());
  }, true);

  function mediaTime(video) {
    const value = Number(video.currentTime);
    return Number.isFinite(value) ? value : 0;
  }

  /**
   * Destino de una búsqueda dentro de `video.seekable`, o NaN si no se puede saltar.
   *
   * Antes se recortaba el destino al final del último rango sin más: con un rango
   * degenerado ([0, 0] en servidores sin `Range`, o mientras el reproductor aún no
   * declara su duración) «adelantar 10 s» mandaba el video al segundo 0. Ahora un
   * salto nunca va en sentido contrario al pedido y, si no hay hacia dónde ir, no se
   * toca `currentTime`.
   */
  function seekTarget(video, target) {
    if (!video || !Number.isFinite(target)) return NaN;
    let ranges = null;
    try { ranges = video.seekable; } catch (_) {}
    if (!ranges || !ranges.length) return NaN;
    const current = mediaTime(video);
    const forward = target >= current;
    let best = NaN;
    let bestDistance = Infinity;
    for (let i = 0; i < ranges.length; i++) {
      let start, end;
      try { start = Number(ranges.start(i)); end = Number(ranges.end(i)); } catch (_) { continue; }
      if (!Number.isFinite(start) || Number.isNaN(end) || end < start) continue;
      if (target >= start && target <= end) return Math.max(0, target);
      const edge = target < start ? start : end;
      if (!Number.isFinite(edge)) continue;
      const distance = Math.abs(edge - target);
      if (distance < bestDistance) { best = edge; bestDistance = distance; }
    }
    if (!Number.isFinite(best)) return NaN;
    if (forward ? best <= current + 0.05 : best >= current - 0.05) return NaN;
    return Math.max(0, best);
  }

  function seekVideo(video, target) {
    const next = seekTarget(video, target);
    if (!Number.isFinite(next)) return false;
    try { video.currentTime = next; } catch (_) { return false; }
    return true;
  }

  /** El video deja saltar a otra posición (más de 1 s de rango buscable). */
  function canSeek(video) {
    try {
      const ranges = video && video.seekable;
      if (!ranges || !ranges.length) return false;
      let span = 0;
      for (let i = 0; i < ranges.length; i++) span += Math.max(0, Number(ranges.end(i)) - Number(ranges.start(i)));
      return span >= 1;
    } catch (_) {
      return false;
    }
  }

  function decodedFrames(video) {
    try {
      if (typeof video.getVideoPlaybackQuality === "function") {
        const q = video.getVideoPlaybackQuality();
        if (q && Number.isFinite(q.totalVideoFrames)) return q.totalVideoFrames;
      }
      if (Number.isFinite(video.webkitDecodedFrameCount)) return video.webkitDecodedFrameCount;
    } catch (_) {}
    return -1;
  }

  function nudge(video, forward) {
    try {
      const time = mediaTime(video) + (forward ? 0.05 : 0);
      if (video.seekable && video.seekable.length) {
        // Solo dentro del rango buscable: un rango [0, 0] (sin `Range`) no reinicia el video.
        const next = seekTarget(video, time);
        if (!Number.isFinite(next)) return false;
        const end = video.seekable.end(video.seekable.length - 1);
        video.currentTime = Number.isFinite(end) ? Math.min(next, Math.max(0, end - 0.05)) : next;
      } else {
        video.currentTime = time;
      }
      return true;
    } catch (_) {
      return false;
    }
  }

  function watchProgress(video, attempt, checkDelayMs) {
    const start = mediaTime(video);
    const startFrames = decodedFrames(video);
    const delay = typeof checkDelayMs === "number" ? checkDelayMs : RECOVERY_CHECK_MS;
    setTimeout(() => {
      if (!video.isConnected || video.paused || video.ended || video.seeking) return;
      const timeMoved = mediaTime(video) - start > 0.05;
      const curFrames = decodedFrames(video);
      const framesFrozen = startFrames >= 0 && curFrames >= 0 && curFrames <= startFrames &&
        Number(video.videoWidth || 0) > 0 && Number(video.readyState || 0) >= 2;
      if (timeMoved && !framesFrozen) return;
      // Sigue congelado (o audio avanzó pero los cuadros de video no se decodifican):
      // un pequeño salto reconstruye el decodificador hardware sobre la nueva superficie.
      if (attempt === 0) {
        nudge(video, !framesFrozen);
        watchProgress(video, 1, RECOVERY_CHECK_MS);
      } else if (attempt === 1) {
        try {
          video.pause();
          const playing = video.play();
          if (playing && typeof playing.catch === "function") playing.catch(() => {});
        } catch (_) {}
      }
    }, delay);
  }

  function recoverVideo(entry) {
    const video = entry.video;
    if (!video || !video.isConnected || video.ended || !hasMedia(video)) return;
    if (video.paused) {
      // Rehace el cuadro y el decodificador; el siguiente "play" del usuario funciona.
      nudge(video, false);
      if (entry.playing && backgroundMedia && !pipUserPaused) {
        try {
          const playing = video.play();
          if (playing && typeof playing.catch === "function") playing.catch(() => {});
        } catch (_) {}
        watchProgress(video, 0, RECOVERY_CHECK_MS);
      }
      return;
    }
    // El audio pudo seguir avanzando en segundo plano sin superficie de video: comprobar rápido los cuadros.
    watchProgress(video, 0, entry.playing ? 450 : RECOVERY_CHECK_MS);
  }

  function onBackground() {
    const now = Date.now();
    backgroundSnapshot = collectVideos().map(video => ({
      video,
      playing: isPlaying(video) || (!video.ended && now - (pausedAt.get(video) || 0) < 1500)
    }));
  }

  function onForeground() {
    const snapshot = backgroundSnapshot ||
      collectVideos().map(video => ({ video, playing: isPlaying(video) }));
    backgroundSnapshot = null;
    foregroundAt = Date.now();
    if (!snapshot.length) return;
    setTimeout(() => {
      snapshot.forEach(recoverVideo);
      lastStateKey = "";
      scheduleVideoReport();
    }, RECOVERY_DELAY_MS);
  }

  // Si el usuario pulsa reproducir poco después de volver y el video no avanza, repararlo.
  document.addEventListener("play", event => {
    const video = event.target;
    if (!video || typeof video.pause !== "function" || !foregroundAt) return;
    if (Date.now() - foregroundAt > RECOVERY_WINDOW_MS) return;
    watchProgress(video, 0);
  }, true);

  // ---------------------------------------------------------------
  // Subtítulos en vivo: audio del video comprimido hacia Nexo
  // ---------------------------------------------------------------

  /*
   * El audio se toma del propio video con Web Audio (el sonido sigue
   * saliendo igual) y se comprime en Opus a ~24 kbps con el codificador
   * nativo de MediaRecorder: muy poco trabajo para el teléfono. Solo se
   * graba mientras el video se reproduce en primer plano.
   */
  const CAPTION_SLICE_MS = 125;
  const captions = {
    active: false, live: false, lang: "multi", granted: false, choosing: false, token: 0,
    video: null, recorder: null, silentTimer: 0, epoch: 0, stream: null, meter: null,
    track: null, trackMode: "", trackTimer: 0, knownCues: 0, offsetSec: 0, offsetTimer: 0,
    dom: false, domTimer: 0, domText: "", domWatch: 0, domChecks: 0, ytEnabled: false, ytTimer: 0,
    restartTimer: 0, capturing: false, waitCancel: null, pausedNotified: false,
    target: "", file: null, fileTimer: 0, fileUrls: 0, fileAbort: null, discoveryTimer: 0
  };
  const MAX_CUES = 3000;
  // Identificador estable por línea: los reproductores HLS añaden líneas
  // mientras se ve el video y los índices de la lista se desplazan.
  let cueIds = new WeakMap();
  let nextCueId = 0;

  function sendToNexo(message) {
    if (!port) return false;
    try { port.postMessage(message); return true; } catch (_) { return false; }
  }

  function captionError(code) {
    sendToNexo({ type: "captions_error", code });
  }

  function captionVideo() {
    const videos = collectVideos().filter(video => hasMedia(video));
    const foundVideo = (pipVideo && pipVideo.isConnected ? pipVideo : null) ||
      bestVideo(videos, true) || bestVideo(videos, false);
    if (foundVideo) return foundVideo;
    // También detectar reproductores <audio> (podcasts, radio web, notas de voz) si no hay <video>.
    try {
      const audios = Array.from(document.querySelectorAll("audio")).filter(a => hasMedia(a));
      return audios.find(a => !a.paused && !a.ended) || audios[0] || null;
    } catch (_) {
      return null;
    }
  }

  function bytesToBase64(buffer) {
    const bytes = new Uint8Array(buffer);
    let binary = "";
    for (let i = 0; i < bytes.length; i += 0x8000) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    }
    return btoa(binary);
  }

  // Capture a copy of the media tracks. Never reroute the element through Web Audio:
  // cross-origin MediaElementAudioSourceNode is silent by specification.
  function stopRecording(notify) {
    ++captions.epoch;
    captions.waitCancel?.(); captions.waitCancel = null;
    captions.capturing = false;
    const recorder = captions.recorder;
    captions.recorder = null;
    clearTimeout(captions.silentTimer);
    if (recorder) {
      try { recorder.stop(); } catch (_) {}
    }
    for (const track of captions.stream?.getTracks() || []) track.stop();
    captions.stream = null;
    if (captions.meter) {
      try { captions.meter.source.disconnect(); captions.meter.context.close(); } catch (_) {}
      captions.meter = null;
    }
    if (notify && recorder) sendToNexo({ type: "captions_stop" });
  }

  /** Video en silencio por el usuario o por el reproductor (autoplay sin sonido). */
  function videoMuted(video) {
    try { return !!video && (video.muted === true || Number(video.volume) === 0); } catch (_) { return false; }
  }

  /** Nivel máximo del fragmento analizado (0–1). Float si existe: detecta voz baja (~-50 dB). */
  function peakLevel(analyser, floats, bytes) {
    if (floats && typeof analyser.getFloatTimeDomainData === "function") {
      analyser.getFloatTimeDomainData(floats);
      let peak = 0;
      for (const value of floats) { const level = Math.abs(value); if (level > peak) peak = level; }
      return peak;
    }
    analyser.getByteTimeDomainData(bytes);
    let peak = 0;
    for (const value of bytes) { const level = Math.abs(value - 128) / 128; if (level > peak) peak = level; }
    return peak;
  }

  /*
   * Silencio real: solo cuenta mientras el video avanza con sonido. Un video
   * pausado, silenciado o en una intro muda no se da por perdido; si se
   * silencia, se avisa y se espera a que el usuario active el sonido.
   */
  const SILENCE_CHECK_MS = 1500;
  const SILENCE_LIMIT_CHECKS = 10; // ~15 s reproduciendo sin señal
  function watchSilence(stream, recorder) {
    const Context = window.AudioContext || window.webkitAudioContext;
    if (!Context) return;
    try {
      const context = new Context();
      const source = context.createMediaStreamSource(stream);
      const analyser = context.createAnalyser();
      analyser.fftSize = 2048;
      source.connect(analyser); // no connection to speakers; never duplicate audio
      captions.meter = { context, source };
      context.resume().catch(() => {});
      const floats = typeof Float32Array === "function" ? new Float32Array(analyser.fftSize) : null;
      const bytes = new Uint8Array(analyser.fftSize);
      let silentChecks = 0, mutedReported = false, lastTime = -1, heardOnce = false, quietReported = false;
      const check = () => {
        if (captions.recorder !== recorder) return;
        if (context.state !== "running") {
          sendToNexo({ type: "captions_status", code: "meter_unavailable" });
          return;
        }
        const video = captions.video;
        if (videoMuted(video)) {
          if (!mutedReported) { mutedReported = true; sendToNexo({ type: "captions_status", code: "muted" }); }
          silentChecks = 0;
        } else if (peakLevel(analyser, floats, bytes) > 0.003) {
          // La señal se sigue midiendo: solo se avisa al aparecer (o volver tras un silencio).
          if (!heardOnce || quietReported) sendToNexo({ type: "captions_status", code: "signal" });
          heardOnce = true; quietReported = false; silentChecks = 0; mutedReported = false;
        } else {
          mutedReported = false;
          const time = video ? Number(video.currentTime) : 0;
          const advancing = video && !video.paused && !video.ended && time !== lastTime;
          lastTime = time;
          if (advancing) ++silentChecks;
          // Sin haber oído nada nunca: la captura no funciona. Tras oír voz, un silencio largo
          // solo se avisa (pausa en la conversación, anuncio, reproductor cambiado).
          if (!heardOnce && silentChecks >= SILENCE_LIMIT_CHECKS) { captionError("silent"); return; }
          if (heardOnce && !quietReported && silentChecks >= SILENCE_LIMIT_CHECKS * 2) {
            quietReported = true;
            sendToNexo({ type: "captions_status", code: "quiet" });
          }
        }
        captions.silentTimer = setTimeout(check, SILENCE_CHECK_MS);
      };
      captions.silentTimer = setTimeout(check, SILENCE_CHECK_MS);
    } catch (_) { sendToNexo({ type: "captions_status", code: "meter_unavailable" }); }
  }

  // captureStream tracks can appear after metadata/MSE becomes ready.
  // Wait briefly, but release pending streams immediately when CC is switched off.
  function captureAudioTracks(stream, epoch) {
    return new Promise(resolve => {
      let timer = 0, attempts = 0, done = false;
      const finish = tracks => {
        if (done) return;
        done = true; clearTimeout(timer);
        stream.removeEventListener?.("addtrack", check);
        if (captions.waitCancel === cancel) captions.waitCancel = null;
        resolve(tracks);
      };
      const cancel = () => finish(null);
      const check = () => {
        clearTimeout(timer);
        if (!captions.active || epoch !== captions.epoch) { finish(null); return; }
        const tracks = stream.getAudioTracks();
        if (tracks.length || ++attempts >= 31) { finish(tracks); return; }
        timer = setTimeout(check, 100);
      };
      captions.waitCancel = cancel;
      stream.addEventListener?.("addtrack", check);
      check();
    });
  }

  async function startRecording() {
    if (!captions.active || !captions.granted || !captions.live || captions.choosing || textSource() || captions.recorder || captions.capturing) return;
    const video = captions.video;
    if (!video || !video.isConnected || video.paused || video.ended || document.visibilityState === "hidden") {
      sendToNexo({ type: "captions_status", code: "paused" }); return;
    }
    // Sin sonido no hay nada que transcribir: se espera al "volumechange" en vez de fallar.
    if (videoMuted(video)) { sendToNexo({ type: "captions_status", code: "muted" }); return; }
    const epoch = ++captions.epoch;
    captions.capturing = true;
    try {
      const capture = video.captureStream;
      if (!capture || typeof MediaRecorder !== "function") throw new Error("unsupported");
      const mimeType = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus"].find(type => MediaRecorder.isTypeSupported(type));
      if (!mimeType) throw new Error("mime");
      const captured = capture.call(video);
      captions.stream = captured;
      const tracks = await captureAudioTracks(captured, epoch);
      if (tracks === null || epoch !== captions.epoch) { captured.getTracks().forEach(t => t.stop()); return; }
      // Release captured video tracks immediately. The underlying player is unaffected.
      for (const track of captured.getVideoTracks()) track.stop();
      if (!tracks.length) { for (const t of captured.getTracks()) t.stop(); throw new Error("no_audio"); }
      const stream = new MediaStream(tracks);
      if (epoch !== captions.epoch || !captions.active) { stream.getTracks().forEach(t => t.stop()); return; }
      captions.stream = stream;
      const recorder = new MediaRecorder(stream, { mimeType, audioBitsPerSecond: 24000 });
      captions.recorder = recorder;
      let reads = Promise.resolve(), queuedReads = 0;
      recorder.ondataavailable = event => {
        if (!event.data?.size || captions.recorder !== recorder) return;
        if (++queuedReads > 40) { stopRecording(false); captionError("capture"); return; }
        // Preserve container byte order even when Blob reads resolve at different speeds.
        reads = reads.then(() => {
          if (captions.recorder !== recorder || epoch !== captions.epoch) return null;
          return event.data.arrayBuffer();
        }).then(buffer => {
          --queuedReads;
          if (buffer && captions.recorder === recorder && epoch === captions.epoch)
            sendToNexo({ type: "captions_audio", data: bytesToBase64(buffer) });
        }).catch(() => { --queuedReads; if (captions.recorder === recorder) { stopRecording(false); captionError("capture"); } });
      };
      recorder.onerror = () => {
        if (captions.recorder !== recorder) return;
        stopRecording(false); captionError("capture");
      };
      tracks.forEach(t => t.addEventListener("ended", () => {
        if (captions.recorder === recorder) { stopRecording(true); discoverCaptions(); }
      }));
      sendToNexo({ type: "captions_start", mime: recorder.mimeType || mimeType,
        rate: tracks[0].getSettings?.().sampleRate || 0, channels: tracks[0].getSettings?.().channelCount || 0 });
      recorder.start(CAPTION_SLICE_MS);
      watchSilence(stream, recorder);
    } catch (error) {
      if (epoch !== captions.epoch) return;
      stopRecording(false); captionError(error.message || "unsupported");
    } finally {
      if (epoch === captions.epoch) captions.capturing = false;
    }
  }

  // --- Pista de subtítulos del propio video: sin Deepgram ---------------

  function cueText(cue) {
    return String(cue.text || "").replace(/<[^>]*>/g, "").replace(/\s+/g, " ").trim().slice(0, 300);
  }

  /**
   * Envía solo las líneas que Nexo aún no conoce. Con HLS las líneas llegan
   * por partes durante la reproducción: antes solo se enviaban las primeras y
   * las siguientes nunca aparecían en pantalla.
   */
  function sendNewCues(track) {
    const cues = track.cues;
    if (!cues || !cues.length) return 0;
    if (cues.length === captions.knownCues) return cues.length;
    captions.knownCues = cues.length;
    const list = [];
    for (let i = 0; i < cues.length && nextCueId < MAX_CUES; i++) {
      const cue = cues[i];
      if (cueIds.has(cue)) continue;
      const id = nextCueId++;
      cueIds.set(cue, id);
      const text = cueText(cue);
      if (text) list.push({ i: id, s: cue.startTime, e: cue.endTime, t: text });
    }
    // Por bloques: Nexo las traduce por adelantado en lotes grandes.
    for (let i = 0; i < list.length; i += 200) sendToNexo({ type: "captions_cues", cues: list.slice(i, i + 200) });
    return cues.length;
  }

  function sendActiveCues() {
    const track = captions.track;
    if (!track) return;
    sendNewCues(track);
    let active = [];
    if (captions.offsetSec !== 0 && captions.video) {
      const shifted = Math.max(0, (Number(captions.video.currentTime) || 0) + captions.offsetSec);
      try {
        const all = Array.from(track.cues || []);
        for (let i = 0; i < all.length && active.length < 4; i++) {
          const c = all[i];
          if (shifted >= Number(c.startTime) && shifted < Number(c.endTime)) active.push(c);
        }
      } catch (_) {}
    } else {
      try { active = Array.from(track.activeCues || []); } catch (_) {}
    }
    if (active.some(cue => !cueIds.has(cue))) {
      // La lista cambió sin cambiar de tamaño: volver a revisarla entera.
      captions.knownCues = -1;
      sendNewCues(track);
    }
    const ids = active.map(cue => cueIds.get(cue)).filter(id => id !== undefined).slice(0, 4);
    sendToNexo({ type: "captions_active", ids });
  }

  function syncTrackOffsetTimer() {
    clearInterval(captions.offsetTimer);
    captions.offsetTimer = 0;
    if (captions.track && captions.offsetSec !== 0) {
      captions.offsetTimer = setInterval(sendActiveCues, 250);
    }
  }

  function releaseTrack() {
    clearTimeout(captions.trackTimer);
    captions.trackTimer = 0;
    clearInterval(captions.offsetTimer);
    captions.offsetTimer = 0;
    const track = captions.track;
    captions.track = null;
    captions.knownCues = 0;
    if (!track) return;
    track.removeEventListener("cuechange", sendActiveCues);
    try { track.mode = captions.trackMode || "disabled"; } catch (_) {}
  }

  /** Usa la pista de subtítulos del video si existe y se puede leer. */
  function useTextTrack(video) {
    let tracks = [];
    try {
      tracks = Array.from(video.textTracks || [])
        .filter(track => track.kind === "subtitles" || track.kind === "captions");
    } catch (_) {}
    if (!tracks.length) return false;
    const track = tracks.find(item => item.mode === "showing") || tracks[0];
    captions.choosing = false;
    captions.track = track;
    captions.trackMode = track.mode;
    captions.knownCues = 0;
    cueIds = new WeakMap();
    nextCueId = 0;
    // "hidden" carga las líneas sin dibujarlas: Nexo muestra las suyas (traducidas).
    try { track.mode = "hidden"; } catch (_) {}
    track.addEventListener("cuechange", sendActiveCues);
    sendToNexo({ type: "captions_track", lang: track.language || "", source: "track" });
    let attempts = 0;
    const load = () => {
      if (captions.track !== track) return;
      if (sendNewCues(track) > 0) { syncTrackOffsetTimer(); sendActiveCues(); return; }
      // Pista vacía o de otro origen sin permiso: probar las otras fuentes.
      if (++attempts >= 10) {
        releaseTrack();
        fallbackAfterTrack();
        return;
      }
      captions.trackTimer = setTimeout(load, 500);
    };
    load();
    return true;
  }

  // --- Subtítulos que el reproductor dibuja en la página -----------------

  /*
   * YouTube, Netflix, Prime Video y otros reproductores no exponen una pista:
   * dibujan el texto en elementos de la página. Nexo lee ese texto (sin
   * Deepgram ni clave) y lo muestra con su estilo, traducido si se pidió.
   * Solo se consulta mientras los subtítulos de Nexo están activos.
   */
  const DOM_CAPTION_TEXT = [
    ".ytp-caption-segment",
    ".ytm-caption-segment",
    ".caption-window .captions-text span",
    ".player-timedtext-text-container",
    ".atvwebplayersdk-captions-text",
    ".vjs-text-track-display .vjs-text-track-cue",
    ".jw-text-track-cue",
    ".shaka-text-container span",
    ".plyr__caption",
    ".bmpui-ui-subtitle-label",
    ".vtt-cue",
    "[data-purpose=\"captions-cue-text\"]",
    ".mejs__captions-text"
  ].join(",");
  const DOM_CAPTION_BOXES = [
    ".ytp-caption-window-container",
    ".ytm-caption-window-container",
    ".caption-window",
    ".player-timedtext",
    ".atvwebplayersdk-captions-overlay",
    ".vjs-text-track-display",
    ".jw-captions",
    ".shaka-text-container",
    ".plyr__captions",
    ".bmpui-ui-subtitle-overlay",
    ".mejs__captions-layer"
  ].join(",");
  const DOM_POLL_MS = 250;
  const hiddenBoxes = new Set();
  let domStyle = null;

  const CJK_UNSPACED = /[\u3000-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uFF01-\uFF1F\uFF65-\uFF9F\u0E00-\u0E7F]/;

  function joinDomParts(parts) {
    let out = "";
    for (const part of parts) {
      if (!out) { out = part; continue; }
      const noSpace = CJK_UNSPACED.test(out[out.length - 1]) && CJK_UNSPACED.test(part[0]);
      out += noSpace ? part : " " + part;
    }
    return out;
  }

  /** Texto visible; null si el reproductor no tiene elementos de subtítulos. */
  function domCaptionText() {
    let nodes;
    try { nodes = document.querySelectorAll(DOM_CAPTION_TEXT); } catch (_) { return null; }
    if (!nodes || !nodes.length) return null;
    const parts = [];
    for (const node of nodes) {
      const text = String(node.textContent || "").replace(/\s+/g, " ").trim();
      if (text && !parts.includes(text)) parts.push(text);
    }
    return joinDomParts(parts).slice(0, 400);
  }

  /** Nexo dibuja el texto: el del sitio se vuelve transparente para no duplicarlo. */
  function hideSiteCaptions() {
    if (!domStyle || !domStyle.isConnected) {
      try {
        domStyle = document.createElement("style");
        domStyle.textContent = DOM_CAPTION_BOXES + "{opacity:0 !important}";
        (document.head || document.documentElement).appendChild(domStyle);
      } catch (_) { domStyle = null; }
    }
    // Además en línea: una CSP estricta puede ignorar la hoja anterior.
    let boxes = [];
    try { boxes = document.querySelectorAll(DOM_CAPTION_BOXES); } catch (_) {}
    for (const box of boxes) {
      if (hiddenBoxes.has(box)) continue;
      try { box.style.setProperty("opacity", "0", "important"); hiddenBoxes.add(box); } catch (_) {}
    }
  }

  function showSiteCaptions() {
    if (domStyle) {
      try { domStyle.remove(); } catch (_) {}
      domStyle = null;
    }
    for (const box of hiddenBoxes) {
      try { box.style.removeProperty("opacity"); } catch (_) {}
    }
    hiddenBoxes.clear();
  }

  function youtubePlayer() {
    let element = null;
    try { element = document.getElementById("movie_player") || document.querySelector(".html5-video-player"); } catch (_) {}
    if (!element) return null;
    // API del reproductor de la página (el puente corre en el mismo mundo que ella).
    const api = element;
    try {
      return typeof api.getOption === "function" && typeof api.setOption === "function" ? api : null;
    } catch (_) {
      return null;
    }
  }

  function youtubeCaptionModule(api) {
    for (const mod of ["captions", "cc"]) {
      try {
        const list = api.getOption(mod, "tracklist");
        if (list && list.length) return { mod, tracks: Array.from(list) };
      } catch (_) {}
    }
    return { mod: "captions", tracks: [] };
  }

  /** Idioma pedido, si no una pista hecha por personas y si no la automática. */
  function pickYoutubeTrack(tracks, lang) {
    const code = track => String((track && track.languageCode) || "").toLowerCase();
    const want = String(lang || "").toLowerCase();
    return (want && want !== "multi" && tracks.find(track => code(track) === want || code(track).startsWith(want + "-"))) ||
      tracks.find(track => String((track && track.kind) || "") !== "asr") ||
      tracks[0] || null;
  }

  /** Activa los subtítulos de YouTube si el video tiene alguno. */
  function enableYoutubeCaptions(lang, token) {
    const api = youtubePlayer();
    if (!api) return Promise.resolve(false);
    try { api.loadModule("captions"); } catch (_) {}
    return new Promise(resolve => {
      let attempts = 0;
      let triedCc = false;
      const check = () => {
        if (!captions.active || token !== captions.token) { resolve(false); return; }
        let found = youtubeCaptionModule(api);
        if (!found.tracks.length && !triedCc) {
          triedCc = true;
          try { api.loadModule("cc"); } catch (_) {}
          found = youtubeCaptionModule(api);
        }
        const { mod, tracks } = found;
        if (tracks.length) {
          let current = null;
          try { current = api.getOption(mod, "track"); } catch (_) {}
          if (!current || !current.languageCode) {
            const track = pickYoutubeTrack(tracks, lang);
            try {
              if (track) {
                api.setOption(mod, "track", track);
                captions.ytEnabled = mod;
              }
            } catch (_) {}
          }
          resolve(true);
          return;
        }
        if (++attempts >= 10) { captions.ytTimer = 0; resolve(false); return; }
        captions.ytTimer = setTimeout(check, 300);
      };
      clearTimeout(captions.ytTimer);
      check();
    });
  }

  /** Solo se apagan si los encendió Nexo: la elección del usuario se respeta. */
  function disableYoutubeCaptions() {
    if (!captions.ytEnabled) return;
    const mod = typeof captions.ytEnabled === "string" ? captions.ytEnabled : "captions";
    captions.ytEnabled = false;
    const api = youtubePlayer();
    try { if (api) api.unloadModule(mod); } catch (_) {}
  }

  function pollDomCaptions() {
    if (!captions.dom) return;
    if (document.visibilityState === "hidden" && !pipActive) return;
    hideSiteCaptions();
    const text = domCaptionText() || "";
    if (text === captions.domText) return;
    captions.domText = text;
    sendToNexo({ type: "captions_text", text });
  }

  function startDomCaptions() {
    cancelSubtitleDownload();
    stopDomWatch();
    if (captions.recorder) stopRecording(true);
    captions.choosing = false;
    captions.dom = true;
    captions.domText = "";
    sendToNexo({ type: "captions_track", lang: "", source: "dom" });
    clearInterval(captions.domTimer);
    captions.domTimer = setInterval(pollDomCaptions, DOM_POLL_MS);
    pollDomCaptions();
  }

  function stopDomCaptions() {
    clearInterval(captions.domTimer);
    captions.domTimer = 0;
    captions.domText = "";
    if (captions.dom) {
      captions.dom = false;
      showSiteCaptions();
    }
    disableYoutubeCaptions();
  }

  /*
   * Sin pista ni texto en la página: si el usuario enciende después los
   * subtítulos del propio reproductor, Nexo los toma (y deja el audio).
   */
  function startDomWatch() {
    stopDomWatch();
    captions.domChecks = 0;
    captions.domWatch = setInterval(() => {
      if (!captions.active || !captions.granted || textSource() || ++captions.domChecks > 180) {
        stopDomWatch();
        return;
      }
      if (domCaptionText()) { startDomCaptions(); return; }
      // El usuario eligió subtítulos en el reproductor y este descargó su archivo.
      if (subtitleUrls().length !== captions.fileUrls) loadSubtitleFile(captions.token);
    }, 1000);
  }

  function stopDomWatch() {
    clearInterval(captions.domWatch);
    captions.domWatch = 0;
  }

  // --- Archivos de subtítulos que descarga la propia página ------------------

  /*
   * Muchos reproductores (JW Player, video.js, Plyr…) descargan un .vtt/.srt
   * aparte y lo dibujan ellos mismos, sin pista en el <video>. Nexo lee ese
   * mismo archivo y lo sincroniza con el video: texto, sin audio ni servidores.
   */
  const SUB_FILE = /\.(vtt|srt)(?:[?#]|$)|[?&](?:fmt|format|type)=(?:vtt|srt|webvtt)(?:&|$)/i;
  const MAX_SUB_BYTES = 2 * 1024 * 1024;

  function textSource() { return !!(captions.track || captions.dom || captions.file); }

  function subtitleUrls() {
    const urls = [];
    const add = raw => {
      try {
        const url = new URL(String(raw), location.href);
        if (/^https?:$/.test(url.protocol) && SUB_FILE.test(url.pathname + url.search) && !urls.includes(url.href)) urls.push(url.href);
      } catch (_) {}
    };
    try { for (const entry of performance.getEntriesByType("resource")) add(entry.name); } catch (_) {}
    try { for (const track of document.querySelectorAll("track[src]")) add(track.getAttribute("src")); } catch (_) {}
    return urls.slice(-40);
  }

  /** El archivo en el idioma pedido evita traducir; si no, el último cargado (el que eligió el reproductor). */
  function pickSubtitleUrl(urls, lang) {
    const code = String(lang || "").toLowerCase().split("-")[0];
    if (code && code !== "multi") {
      const token = new RegExp("(^|[^a-z])" + code + "([^a-z]|$)", "i");
      const match = urls.slice().reverse().find(url => token.test(url.split("?")[0]));
      if (match) return match;
    }
    return urls[urls.length - 1];
  }

  function parseTime(value) {
    const m = /^(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})$/.exec(String(value).trim());
    if (!m) return NaN;
    return Number(m[1] || 0) * 3600 + Number(m[2]) * 60 + Number(m[3]) + Number(m[4].padEnd(3, "0")) / 1000;
  }

  function decodeEntities(text) {
    return text.replace(/&nbsp;/g, " ").replace(/&lt;/g, "<").replace(/&gt;/g, ">")
      .replace(/&quot;/g, "\"").replace(/&#39;|&apos;/g, "'").replace(/&amp;/g, "&");
  }

  /**
   * WebVTT o SRT → [{s, e, t}] ordenadas. Los segmentos HLS (X-TIMESTAMP-MAP)
   * se descartan: su tiempo es relativo y hls.js ya los expone como pista.
   */
  function parseSubtitles(raw) {
    const text = String(raw || "").replace(/\r/g, "");
    if (/X-TIMESTAMP-MAP/.test(text)) return [];
    const cues = [];
    for (const block of text.split(/\n{2,}/)) {
      const lines = block.split("\n");
      const at = lines.findIndex(line => line.includes("-->"));
      if (at < 0) continue;
      const parts = lines[at].split("-->");
      const s = parseTime(parts[0]);
      const e = parseTime(String(parts[1] || "").trim().split(/\s+/)[0]);
      const t = decodeEntities(lines.slice(at + 1).join(" ").replace(/<[^>]*>/g, "").replace(/\{[^}]*\}/g, ""))
        .replace(/\s+/g, " ").trim().slice(0, 300);
      if (Number.isFinite(s) && Number.isFinite(e) && e > s && t) cues.push({ s, e, t });
      if (cues.length >= MAX_CUES) break;
    }
    return cues.sort((a, b) => a.s - b.s);
  }

  function cancelSubtitleDownload() {
    if (!captions.fileAbort) return;
    captions.fileAbort.abort();
    captions.fileAbort = null;
  }

  async function loadSubtitleFile(token) {
    const urls = subtitleUrls();
    captions.fileUrls = urls.length;
    if (!urls.length || typeof fetch !== "function") return false;
    const url = pickSubtitleUrl(urls, captions.target || captions.lang);
    cancelSubtitleDownload();
    const controller = new AbortController();
    captions.fileAbort = controller;
    const timeout = setTimeout(() => controller.abort(), 5000);
    let text = "";
    try {
      const response = await fetch(url, { credentials: "same-origin", signal: controller.signal });
      if (!response.ok || !response.body || Number(response.headers.get("content-length") || 0) > MAX_SUB_BYTES) {
        controller.abort();
        return false;
      }
      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let bytes = 0;
      try {
        while (true) {
          const item = await reader.read();
          if (item.done) break;
          bytes += item.value.byteLength;
          if (bytes > MAX_SUB_BYTES) {
            controller.abort();
            return false;
          }
          text += decoder.decode(item.value, { stream: true });
        }
        text += decoder.decode();
      } finally {
        reader.releaseLock();
      }
    } catch (_) {
      return false;
    } finally {
      clearTimeout(timeout);
      if (captions.fileAbort === controller) captions.fileAbort = null;
    }
    if (controller.signal.aborted || token !== captions.token || !captions.active || !captions.granted || textSource()) return false;
    const cues = parseSubtitles(text);
    if (!cues.length) return false;
    startFileCaptions(cues);
    return true;
  }

  function startFileCaptions(cues) {
    stopDomWatch();
    if (captions.recorder) stopRecording(true);
    captions.choosing = false;
    captions.file = { cues, last: null };
    sendToNexo({ type: "captions_track", lang: "", source: "file" });
    const list = cues.map((cue, i) => ({ i, s: cue.s, e: cue.e, t: cue.t }));
    for (let i = 0; i < list.length; i += 200) sendToNexo({ type: "captions_cues", cues: list.slice(i, i + 200) });
    clearInterval(captions.fileTimer);
    captions.fileTimer = setInterval(syncFileCaptions, 250);
    syncFileCaptions();
  }

  /** Líneas activas según el tiempo del video (como haría una pista), aplicando desplazamiento sin tocar currentTime. */
  function syncFileCaptions() {
    const file = captions.file, video = captions.video;
    if (!file || !video) return;
    if (document.visibilityState === "hidden" && !pipActive) return;
    const now = Math.max(0, (Number(video.currentTime) || 0) + captions.offsetSec);
    const ids = [];
    for (let i = 0; i < file.cues.length; i++) {
      const cue = file.cues[i];
      if (cue.s > now) break;
      if (cue.e > now) ids.push(i);
    }
    const key = ids.slice(0, 4).join(",");
    if (key === file.last) return;
    file.last = key;
    sendToNexo({ type: "captions_active", ids: ids.slice(0, 4) });
  }

  function stopFileCaptions() {
    clearInterval(captions.fileTimer);
    captions.fileTimer = 0;
    captions.file = null;
  }

  // --- Elección de la fuente ------------------------------------------------

  /*
   * El script corre en todos los marcos: cada marco con un video en marcha se
   * ofrece y Nexo concede los subtítulos al de mayor tamaño. El marco elegido
   * usa, por orden: la pista del video, el texto que dibuja el reproductor y,
   * con clave, el audio del video (Deepgram).
   */
  function stopSources(notify) {
    captions.token++;
    cancelSubtitleDownload();
    clearTimeout(captions.restartTimer);
    captions.restartTimer = 0;
    clearTimeout(captions.ytTimer);
    captions.ytTimer = 0;
    captions.choosing = false;
    stopRecording(notify);
    releaseTrack();
    stopDomCaptions();
    stopFileCaptions();
    stopDomWatch();
  }

  function release() {
    stopSources(true);
    captions.granted = false;
    sendToNexo({ type: "captions_release" });
  }

  function fallbackToAudio() {
    captions.choosing = false;
    // Si el usuario enciende después el CC del reproductor, se toma ese texto.
    startDomWatch();
    if (!captions.live) { captionError("need_key"); return; }
    startRecording();
  }

  function fallbackAfterTrack() {
    if (!captions.active || !captions.granted) return;
    const token = captions.token;
    captions.choosing = true;
    // Un contenedor vacío (.plyr__caption, .ytp-caption-segment vacío) no implica subtítulos activos.
    if (domCaptionText()) { startDomCaptions(); return; }
    loadSubtitleFile(token).then(loaded => {
      if (loaded || token !== captions.token || !captions.active || !captions.granted || textSource()) return;
      return enableYoutubeCaptions(captions.lang, token).then(found => {
        if (token !== captions.token || !captions.active || !captions.granted || textSource()) return;
        if (found) startDomCaptions(); else fallbackToAudio();
      });
    });
  }

  /*
   * Pistas tardías: hls.js, Shaka y JW añaden la pista de subtítulos cuando
   * leen el manifiesto, a veces segundos después de empezar. Si llega una
   * mientras se usa el audio u otra fuente, se pasa a la pista (gratis y exacta).
   */
  let lateTrackTimer = 0;
  function onLateTrack(event) {
    const track = event && event.track;
    if (!track || (track.kind !== "subtitles" && track.kind !== "captions")) return;
    if (!captions.active || !captions.granted || captions.track) return;
    clearTimeout(lateTrackTimer);
    lateTrackTimer = setTimeout(() => {
      if (captions.active && captions.granted && !captions.track) chooseSource();
    }, 300);
  }
  let watchedTracks = null;
  function watchLateTracks(video) {
    const list = video ? video.textTracks : null;
    if (watchedTracks === list) return;
    try { watchedTracks?.removeEventListener?.("addtrack", onLateTrack); } catch (_) {}
    watchedTracks = list;
    try { list?.addEventListener?.("addtrack", onLateTrack); } catch (_) {}
  }

  function chooseSource() {
    stopSources(false);
    captions.video = captionVideo();
    watchLateTracks(captions.video);
    if (!captions.video) { release(); return; }
    if (useTextTrack(captions.video)) return;
    fallbackAfterTrack();
  }

  let captionHeartbeatAt = 0;
  function discoverCaptions() {
    if (!captions.active) return;
    if (captions.granted && Date.now() - captionHeartbeatAt >= 5000) {
      captionHeartbeatAt = Date.now();
      sendToNexo({ type: "captions_heartbeat" });
    }
    const video = captionVideo();
    if (captions.granted && captions.video && (!captions.video.isConnected || captions.video.ended || video !== captions.video)) {
      release();
    }
    if (!captions.granted && video && !video.paused && !video.ended) {
      captions.pausedNotified = false;
      const rect = video.getBoundingClientRect();
      sendToNexo({ type: "captions_offer", score: Math.round(Math.max(0, rect.width) * Math.max(0, rect.height)) });
    } else if (!captions.granted && video && video.paused && !video.ended && !captions.pausedNotified) {
      captions.pausedNotified = true;
      sendToNexo({ type: "captions_status", code: "paused" });
    }
  }

  /** Idempotente: Nexo reenvía la orden a cada marco que conecta sin reiniciar al dueño. */
  function setCaptions(active, live, lang, target) {
    if (active !== true) {
      stopSources(false);
      watchLateTracks(null);
      clearTimeout(lateTrackTimer);
      captions.active = false;
      clearInterval(captions.discoveryTimer);
      captions.discoveryTimer = 0;
      captions.granted = false;
      captions.pausedNotified = false;
      captions.video = null;
      return;
    }
    const liveChanged = captions.live !== (live === true);
    if (!captions.active) {
      captions.pausedNotified = false;
      captions.discoveryTimer = setInterval(discoverCaptions, 1000);
    }
    captions.active = true;
    captions.live = live === true;
    captions.lang = typeof lang === "string" && lang ? lang : "multi";
    captions.target = typeof target === "string" ? target.slice(0, 12) : "";
    // El usuario eligió transcribir el audio mientras se esperaba: probarlo ahora.
    if (captions.granted && liveChanged && captions.live && !textSource() && !captions.recorder) startRecording();
    discoverCaptions();
  }

  document.addEventListener("playing", event => {
    captions.pausedNotified = false;
    discoverCaptions();
    if (captions.granted && (!captions.video || event.target === captions.video)) startRecording();
  }, true);
  // Grabar solo mientras el video suena. La pista y el texto del reproductor siguen activos en pausa.
  ["pause", "ended", "emptied"].forEach(type => document.addEventListener(type, event => {
    if (!captions.active || !captions.granted || event.target !== captions.video) return;
    if (captions.recorder || !textSource()) release();
  }, true));

  // El usuario activa el sonido de un video que empezó silenciado: empezar a transcribir.
  document.addEventListener("volumechange", event => {
    if (!captions.active || !captions.granted || !captions.live || event.target !== captions.video) return;
    if (!videoMuted(captions.video) && !captions.recorder && !textSource()) startRecording();
  }, true);

  // Al adelantar o retroceder el video, limpiar subtítulos viejos y resincronizar al instante.
  document.addEventListener("seeked", event => {
    if (!captions.active || !captions.granted || event.target !== captions.video) return;
    if (captions.track) {
      sendActiveCues();
      return;
    }
    if (captions.file) {
      captions.file.last = null;
      syncFileCaptions();
      return;
    }
    sendToNexo({ type: "captions_seek" });
  }, true);

  // Otro video en el mismo reproductor (siguiente de YouTube, lista, etc.).
  document.addEventListener("loadedmetadata", event => {
    const video = event.target;
    if (!captions.active || !captions.granted || captions.choosing || !video || typeof video.pause !== "function") return;
    if (captions.video && video !== captions.video) return;
    clearTimeout(captions.restartTimer);
    captions.restartTimer = setTimeout(() => {
      captions.restartTimer = 0;
      if (!captions.active || !captions.granted || captions.choosing) return;
      if (captions.dom) {
        if (captions.ytEnabled) enableYoutubeCaptions(captions.lang, captions.token);
        return;
      }
      // La pista era del video anterior: elegir de nuevo (también si antes no había).
      if (captions.track || !captions.recorder) chooseSource();
    }, 1200);
  }, true);

  // ---------------------------------------------------------------
  // Estado hacia Nexo
  // ---------------------------------------------------------------

  function reportVideoState() {
    refreshPipIsolation();
    refreshNexoPlayerIsolation();

    if (!port) return;
    // Una pestaña oculta (en segundo plano) no necesita escanear el DOM.
    if (document.visibilityState === "hidden" && !pipActive) return;

    // Un iframe solo informa cuando él tiene el reproductor (sitios que incrustan el video
    // de otro dominio): así Nexo conoce su duración y su posición para la barra del
    // Reproductor Nexo. Nunca escanea por sondeo: solo tras eventos de sus propios medios.
    if (isSubframe) {
      reportSubframeVideo();
      return;
    }

    const videos = collectVideos().filter(visibleEnough);
    const activePlayerVideo = nexoPlayerActive && nexoPlayerTarget && String(nexoPlayerTarget.tagName || "").toUpperCase() === "VIDEO" && nexoPlayerTarget.isConnected
      ? nexoPlayerTarget
      : null;
    const anyVideo = pipActive
      ? (pipVideo || bestVideo(videos, false))
      : (activePlayerVideo || bestVideo(videos, false));
    const playingVideo = pipActive
      ? (pipVideo && isPlaying(pipVideo) ? pipVideo : null)
      : (activePlayerVideo && isPlaying(activePlayerVideo) ? activePlayerVideo : bestVideo(videos, true));
    const best = playingVideo || anyVideo;

    const rect = best ? screenRect(best) : null;
    const rawRate = best ? Number(best.playbackRate || 1) : 1;
    const rawTime = best ? Number(best.currentTime || 0) : 0;
    const rawDur = best ? Number(best.duration || 0) : 0;
    let hasTracks = false;
    try {
      hasTracks = Boolean(best && best.textTracks && best.textTracks.length > 0);
    } catch (_) {}
    const state = {
      type: "video_state",
      present: !!anyVideo,
      playing: !!playingVideo,
      width: best ? Number(best.videoWidth || best.clientWidth || 0) : 0,
      height: best ? Number(best.videoHeight || best.clientHeight || 0) : 0,
      // Rectángulo del video en píxeles de la vista (para el mini video nativo).
      rx: rect ? rect.x : 0,
      ry: rect ? rect.y : 0,
      rw: rect ? rect.w : 0,
      rh: rect ? rect.h : 0,
      rate: Number.isFinite(rawRate) ? Math.round(rawRate * 100) / 100 : 1,
      time: Number.isFinite(rawTime) && rawTime >= 0 ? Math.round(rawTime * 10) / 10 : 0,
      duration: Number.isFinite(rawDur) && rawDur > 0 ? Math.round(rawDur * 10) / 10 : 0,
      drm: Boolean(best && best.mediaKeys),
      tracks: hasTracks,
      loop: Boolean(best && best.loop),
      muted: Boolean(best && best.muted),
      buffered: best ? bufferedAhead(best) : 0,
      seek: best ? canSeek(best) : false
    };

    // La duración y si se puede saltar cuentan como cambio (siguiente video de una lista
    // con el mismo tamaño, metadatos que llegan tarde); la posición no: Nexo la extrapola.
    const key = `${state.present}|${state.playing}|${state.width}|${state.height}|` +
      `${state.rx}|${state.ry}|${state.rw}|${state.rh}|${state.rate}|${state.drm}|${state.tracks}|${state.loop}|${state.muted}|` +
      `${Math.round(state.duration)}|${state.seek}`;
    const now = Date.now();

    if (key === lastStateKey && (!state.present || now - lastReportAt < HEARTBEAT_MS)) return;

    lastStateKey = key;
    lastReportAt = now;
    videoKnown = state.present;

    try {
      port.postMessage(state);
    } catch (_) {}
  }

  // Tamaño mínimo (px CSS) para que el video de un iframe cuente como reproductor y no como anuncio.
  const SUBFRAME_MIN_AREA = 200 * 112;

  function reportSubframeVideo() {
    const playerVideo = nexoPlayerTarget && String(nexoPlayerTarget.tagName || "").toUpperCase() === "VIDEO" &&
      nexoPlayerTarget.isConnected ? nexoPlayerTarget : null;
    const videos = collectVideos().filter(video => visibleEnough(video) && hasMedia(video));
    const best = playerVideo || bestVideo(videos, true) || bestVideo(videos, false);
    let area = 0;
    try {
      const rect = best ? best.getBoundingClientRect() : null;
      area = rect ? Math.round(rect.width * rect.height) : 0;
    } catch (_) {}
    const present = Boolean(best) && (best === playerVideo || area >= SUBFRAME_MIN_AREA);
    if (!present && !subframeReported) return;
    const rawRate = present ? Number(best.playbackRate || 1) : 1;
    const rawTime = present ? Number(best.currentTime || 0) : 0;
    const rawDur = present ? Number(best.duration || 0) : 0;
    const state = {
      type: "video_state",
      sub: true,
      area: present ? area : 0,
      present,
      playing: present && isPlaying(best),
      width: present ? Number(best.videoWidth || best.clientWidth || 0) : 0,
      height: present ? Number(best.videoHeight || best.clientHeight || 0) : 0,
      rate: Number.isFinite(rawRate) ? Math.round(rawRate * 100) / 100 : 1,
      time: Number.isFinite(rawTime) && rawTime >= 0 ? Math.round(rawTime * 10) / 10 : 0,
      duration: Number.isFinite(rawDur) && rawDur > 0 ? Math.round(rawDur * 10) / 10 : 0,
      drm: Boolean(present && best.mediaKeys),
      tracks: (function() { try { return Boolean(present && best.textTracks && best.textTracks.length > 0); } catch (_) { return false; } })(),
      loop: Boolean(present && best.loop),
      muted: Boolean(present && best.muted),
      buffered: present ? bufferedAhead(best) : 0,
      seek: present ? canSeek(best) : false
    };
    const key = `sub|${state.present}|${state.playing}|${state.width}|${state.height}|${state.rate}|${state.drm}|` +
      `${state.tracks}|${state.loop}|${state.muted}|${Math.round(state.duration)}|${state.seek}`;
    const now = Date.now();
    if (key === lastStateKey && (!state.present || now - lastReportAt < HEARTBEAT_MS)) return;
    lastStateKey = key;
    lastReportAt = now;
    subframeReported = state.present;
    videoKnown = state.present;
    try { port.postMessage(state); } catch (_) {}
  }

  /** Comandos de Nexo Media Engine: velocidad, salto configurable, play/pause, silencio, modo cine y CC. */
  let heldRate = 0;

  function mediaCommand(message) {
    const action = String(message && message.action || "");
    if (action === "set_nexo_player") {
      setNexoPlayerMode(message.active === true, message.play === true);
      return;
    }
    if (action === "set_caption_offset") {
      const ms = Math.max(-5000, Math.min(5000, Number(message.offsetMs) || 0));
      captions.offsetSec = ms / 1000;
      if (captions.file) {
        captions.file.last = null;
        syncFileCaptions();
      }
      if (captions.track) {
        syncTrackOffsetTimer();
        sendActiveCues();
      }
      return;
    }

    const playerVideo = nexoPlayerTarget && String(nexoPlayerTarget.tagName || "").toUpperCase() === "VIDEO" && nexoPlayerTarget.isConnected
      ? nexoPlayerTarget
      : null;
    const video = pipVideo || playerVideo || pickPipVideo() || captionVideo();
    if (!video) return;

    if (action === "play" || action === "pause" || action === "toggle") {
      pipCommand(action);
      return;
    }
    if (action === "set_mute" || action === "toggle_mute") {
      try {
        video.muted = action === "toggle_mute" ? !video.muted : message.muted === true;
      } catch (_) {}
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    if (action === "set_speed") {
      const rate = Math.max(0.25, Math.min(3, Number(message.speed) || 1));
      heldRate = 0;
      try { video.playbackRate = rate; } catch (_) {}
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    // Mantener pulsado en pantalla completa: velocidad temporal que se deshace al soltar.
    if (action === "hold_speed") {
      try {
        if (message.active === true) {
          if (!heldRate) heldRate = Number(video.playbackRate) || 1;
          video.playbackRate = Math.max(0.25, Math.min(3, Number(message.speed) || 2));
        } else if (heldRate) {
          video.playbackRate = heldRate;
          heldRate = 0;
        }
      } catch (_) {}
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    if (action === "seek_to") {
      const time = Number(message.time);
      if (!Number.isFinite(time) || time < 0) return;
      seekVideo(video, time);
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    // Ajuste de imagen: contener (por defecto), rellenar recortando o estirar.
    if (action === "set_fit") {
      const fit = ["contain", "cover", "fill"].includes(message.fit) ? message.fit : "contain";
      try {
        if (fit === "contain") video.style.removeProperty("object-fit");
        else video.style.setProperty("object-fit", fit, "important");
      } catch (_) {}
      return;
    }
    if (action === "set_loop") {
      try { video.loop = message.loop === true; } catch (_) {}
      lastStateKey = "";
      scheduleVideoReport();
      return;
    }
    if (action === "seek_relative") {
      const delta = Math.max(-600, Math.min(600, Number(message.delta) || 0));
      if (!delta) return;
      // Durante un salto en curso `currentTime` ya devuelve el destino: los toques seguidos se suman.
      seekVideo(video, mediaTime(video) + delta);
      lastStateKey = "";
      scheduleVideoReport();
    }
  }

  /** Segundos ya descargados por delante de la posición actual (indicador de búfer). */
  function bufferedAhead(video) {
    try {
      const t = Number(video.currentTime) || 0;
      const ranges = video.buffered;
      for (let i = 0; ranges && i < ranges.length; i++) {
        if (ranges.start(i) <= t + 0.25 && ranges.end(i) >= t) return Math.round((ranges.end(i) - t) * 10) / 10;
      }
    } catch (_) {}
    return 0;
  }

  function screenRect(video) {
    try {
      const r = video.getBoundingClientRect();
      const vv = window.visualViewport;
      const zoom = vv ? vv.scale : 1;
      const ox = vv ? vv.offsetLeft : 0;
      const oy = vv ? vv.offsetTop : 0;
      const dpr = window.devicePixelRatio || 1;
      return {
        x: Math.round((r.left - ox) * zoom * dpr),
        y: Math.round((r.top - oy) * zoom * dpr),
        w: Math.round(r.width * zoom * dpr),
        h: Math.round(r.height * zoom * dpr)
      };
    } catch (_) {
      return null;
    }
  }

  function scheduleVideoReport() {
    if (reportTimer) return;
    reportTimer = setTimeout(() => {
      reportTimer = 0;
      reportVideoState();
    }, REPORT_DEBOUNCE_MS);
  }

  [
    "play",
    "playing",
    "pause",
    "ended",
    "emptied",
    "loadedmetadata",
    "canplay",
    "waiting",
    "ratechange",
    "durationchange"
  ].forEach(type => {
    document.addEventListener(type, scheduleVideoReport, true);
  });

  // Tras un salto (de Nexo o del propio sitio) Nexo necesita la posición nueva al momento.
  document.addEventListener("seeked", () => {
    lastStateKey = "";
    scheduleVideoReport();
  }, true);

  // El desplazamiento solo importa si hay un video (su rectángulo cambia).
  window.addEventListener("scroll", () => {
    if (videoKnown || pipActive) scheduleVideoReport();
  }, { passive: true, capture: true });

  /*
   * Sin MutationObserver sobre todo el documento: en páginas dinámicas se
   * disparaba con cada cambio del DOM. Los eventos multimedia (capturados
   * arriba) y el sondeo cada 2 s bastan para detectar videos nuevos.
   */

  if (window === window.top) {
    setInterval(() => {
      if (document.visibilityState === "hidden" && !pipActive) return;
      if (videoKnown || pipActive || document.getElementsByTagName("video").length ||
          Date.now() - lastShadowScanAt >= shadowScanInterval) reportVideoState();
    }, POLL_INTERVAL_MS);
  }

  // ---------------------------------------------------------------
  // Conexión con Nexo (con reconexión)
  // ---------------------------------------------------------------

  function onNativeMessage(message) {
    if (!message || typeof message !== "object") return;

    // Un mensaje recibido confirma que la conexión funciona.
    reconnectDelay = RECONNECT_MIN_MS;

    if (message.type === "browser_state") {
      applyState(message);
    }

    if (message.type === "pip_mode") {
      setPipIsolation(message.active === true, message.resume === true, message.isolate !== false);
      // Forzar un informe inmediato tras entrar/salir de PiP.
      lastStateKey = "";
      scheduleVideoReport();
    }

    if (message.type === "pip_command" && typeof message.command === "string") {
      pipCommand(message.command);
    }

    if (message.type === "media_command") {
      mediaCommand(message);
    }

    if (message.type === "lifecycle") {
      if (message.state === "background") {
        onBackground();
        if (captions.recorder) stopRecording(true);
      } else if (message.state === "foreground") {
        onForeground();
        if (captions.active) setTimeout(startRecording, 900);
      }
    }

    if (message.type === "media_nudge") {
      // No reasignar currentTime: ese salto artificial podía provocar tirones y
      // alterar la sincronía A/V. Solo actualizamos el estado informado.
      scheduleVideoReport();
    }

    if (message.type === "captions") {
      setCaptions(message.active === true, message.live === true, message.lang, message.target);
    }

    if (message.type === "captions_grant" && captions.active && !captions.granted) {
      captions.granted = true;
      captions.pausedNotified = false;
      chooseSource();
    }
    if (message.type === "captions_restart" && captions.active && !textSource()) {
      stopRecording(false);
      startRecording();
    }
  }

  function scheduleReconnect() {
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(connect, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, RECONNECT_MAX_MS);
  }

  /*
   * Si la página carga antes de que Nexo registre el puente (por ejemplo,
   * la pestaña restaurada al abrir la app), la primera conexión falla. En
   * sitios de una sola página como YouTube el script vive mucho tiempo, así
   * que sin reconexión el mini video nunca funcionaría en esa pestaña.
   */
  function connect() {
    clearTimeout(reconnectTimer);

    let candidate = null;
    try {
      candidate = browser.runtime.connectNative("browser");
    } catch (_) {
      port = null;
      scheduleReconnect();
      return;
    }

    port = candidate;
    lastStateKey = "";

    candidate.onMessage.addListener(onNativeMessage);
    candidate.onDisconnect.addListener(() => {
      if (port === candidate) { port = null; setCaptions(false, false); }
      scheduleReconnect();
    });

    try {
      candidate.postMessage({ type: "content_script_ready" });
    } catch (_) {}

    scheduleVideoReport();
  }

  browser.runtime
    .sendNativeMessage("browser", { type: "get_state" })
    .then(applyState)
    .catch(() => {});

  // Señal pasiva y limitada de dirección de desplazamiento para auto-ocultar la barra inferior.
  try {
    if (window === window.top && typeof window.addEventListener === "function") {
      let anchorY = window.scrollY || 0;
      let lastSentDir = "";
      let lastSentAt = 0;
      window.addEventListener("scroll", () => {
        if (!port) return;
        const y = Math.max(0, Math.round(window.scrollY || 0));
        const now = Date.now();
        if (y <= 16) {
          if (lastSentDir !== "up") {
            lastSentDir = "up";
            lastSentAt = now;
            anchorY = y;
            try { port.postMessage({ type: "scroll_dir", dir: "up", y }); } catch (_) {}
          }
          return;
        }
        const delta = y - anchorY;
        if (Math.abs(delta) < 64) return;
        if (now - lastSentAt < 180) return;
        const dir = delta > 0 ? "down" : "up";
        anchorY = y;
        if (dir !== lastSentDir || (dir === "up" && y < 120)) {
          lastSentDir = dir;
          lastSentAt = now;
          try { port.postMessage({ type: "scroll_dir", dir, y }); } catch (_) {}
        }
      }, { passive: true });
    }
  } catch (_) {}

  connect();
})();
