# Registro de cambios

Cambios visibles de cada versión de Nexo Browser. Los APK firmados y sus sumas SHA-256 están en [Releases](https://github.com/stivencop-lab/Nexo-Browser/releases).

## [0.40.8] · 2026-12-15

`versionCode 88` · Chromium 158 · Cefrium 0.23.0

### Inicio y Nexo AI

- Los accesos a Nexo AI e Historial se pueden ocultar desde Personalizar. Se apilan con texto grande y no aparecen en las pestañas privadas.
- Desde Inicio, las sugerencias para redactar, traducir, explicar y planificar preparan un borrador editable. Se conserva el texto que ya hayas escrito.
- Con una página abierta, la configuración y las acciones principales aparecen al principio del chat. Nuevo chat vuelve a la conversación desde Ajustes o Comparar.
- Puedes releer mensajes mientras llega una respuesta sin que el chat te desplace al final.

### PhantomShield

- El panel se divide en Resumen, Filtros e IA. El gráfico muestra los bloqueos de la pestaña por categoría y la lista de actividad conserva el foco cuando cambian los contadores.
- La sección de IA muestra si aún no hay análisis, respeta las exclusiones del dominio principal y comprueba si hay un proveedor de respaldo cuando falta la clave principal.
- El panel comprueba el resultado de los cambios de excepciones y de la restauración de elementos ocultos antes de confirmar que se aplicaron.

## [0.40.7] · 2026-12-12

`versionCode 87` · Chromium 158 · Cefrium 0.23.0

### Nexo AI y agente de navegador

- **Agente multipaso en sitios reales (YouTube, música y búsquedas).** Pedirle a Nexo AI que busque una canción o un vídeo en YouTube y lo reproduzca ahora abre directamente la búsqueda dentro de YouTube, lee los resultados reales de la página (incluyendo elementos dentro de Shadow DOM), pulsa el vídeo adecuado y controla la reproducción en lugar de quedarse en Google.
- **Intención del sitio y estabilidad de acciones.** El agente respeta el sitio pedido explícitamente, codifica bien espacios y acentos en las URL (`%20`), conserva los identificadores `nxN` del DOM entre lectura y clic, e incorpora acciones para controlar reproducción multimedia (`control_media`), volumen (`set_volume`) y tema (`set_theme`). Además, al guardar la clave o proveedor de IA, el aviso de configuración del panel se actualiza al instante.

### Seguridad y privacidad

- **Claves cifradas en Android Keystore.** La clave de clasificación por IA de PhantomShield pasa a guardarse cifrada en Android Keystore, migrando automáticamente cualquier clave previa y eliminando el registro en texto plano.
- **Endurecimiento del navegador y extensiones.** Se refuerzan el aislamiento de pestañas privadas y Burner (descargas, datos y sesiones), las protecciones anti-SSRF y de esquemas/enlaces, y las validaciones de origen y mensajes entre el puente JavaScript y las extensiones NXR.

### PhantomShield y compatibilidad web

- **Pagos 3-D Secure sin roturas.** Se añaden excepciones transparentes para flujos de verificación bancaria 3-D Secure y se reducen falsos positivos en sitios interactivos.
- **Listas por categoría y filtrado más ágil.** La sincronización de listas respeta por separado cada categoría activa (incluidos los selectores cosméticos de molestias) y reduce trabajo innecesario en el motor de filtrado.

### Motor, estabilidad y rendimiento

- **Menos bloqueos en el hilo principal.** Se mueven operaciones de almacenamiento fuera del hilo de interfaz, se mejora el ciclo de vida de pestañas y recursos en Cefrium 0.23.0 y se evita la sobrecarga al cerrar muchas pestañas a la vez.
- **APK más ligero.** Se retira la dependencia `androidx.datastore` sin uso directo (unos 281 KB menos por APK) y se corrigen retenciones innecesarias de memoria.

### Interfaz y accesibilidad

- **Controles visibles junto a las barras de Android.** La página web deja espacio para la barra de estado, la navegación del teléfono y los controles de Nexo. El lector y el reproductor respetan los recortes de la pantalla.
- **Menús y teclado.** Las sugerencias y los menús largos permiten desplazarse hasta la última opción. Se corrige un fallo que podía dejar sin espacio la lista de pestañas al girar el teléfono con el teclado abierto.
- **Áreas táctiles de 48 dp y pantalla dividida.** Se amplían los objetivos táctiles clave al estándar de 48 dp, se completan etiquetas de accesibilidad y se mejora el comportamiento de paneles y vistas al girar o usar pantalla dividida.

## [0.40.6] · 2026-12-06

`versionCode 86` · Chromium 158 · Cefrium 0.23.0

### Motor: Cefrium 0.23.0 (Chromium 158.0.8127.18)

- **Actualizado de Cefrium 0.22.0 a 0.23.0**, mismo Chromium. Firma GPG y hashes SHA-256 verificados (`gradle/cefrium-0.23.0.sha256`).
- **Enlaces a otras apps.** `tel:`, `mailto:`, `geo:` e `intent:` vuelven a abrir su app también desde iframes y pestañas en segundo plano (en 0.22.0 el motor no hacía nada).
- **Picture-in-Picture del sitio.** El botón PiP de los reproductores web (`video.requestPictureInPicture()`) abre una ventana flotante real con el video.
- **Audio en segundo plano y PiP.** Con «Audio en segundo plano» activo, cerrar la ventana mini o apagar la pantalla ya no silencia el audio, y Android 10 recupera la imagen al encender la pantalla en PiP.
- **La pestaña sigue viva al girar o redimensionar.** Si Android recrea la ventana (modo oscuro del sistema, pantalla dividida, plegables), la página continúa con su estado, sus scripts y su reproducción en vez de recargarse.
- **Cookies propias más exactas.** La opción «Solo propias» decide con el sitio de primer nivel que da el motor, también en iframes anidados.
- **Global Privacy Control también por HTTP.** Con GPC activo, cada petición lleva la cabecera `Sec-GPC: 1`, no solo `navigator.globalPrivacyControl`.
- **Conexión anticipada.** Nexo abre la conexión con el buscador al tocar la barra de direcciones y con el destino al navegar (solo pestañas normales con conexión directa).
- **Descargas de formularios.** Los archivos que llegan de un formulario (POST) ya no guardan un «enlace de origen» que no vuelve a dar el archivo.
- **Menos memoria retenida.** Las esperas del canal de la página se liberan en cuanto un iframe navega o desaparece (`onQueryCanceled`).
- **APK release.** Vuelve el *resource shrinking* optimizado de R8: el plugin de Cefrium ya genera IDs de recursos no finales.

### Extensiones (declarativeNetRequest)

- **`upgradeScheme`, `redirect` y `modifyHeaders`.** Además de bloquear, las reglas estáticas MV3 pueden pasar a HTTPS, redirigir (URL, `transform` para quitar parámetros de rastreo, o recursos de la extensión para subrecursos) y fijar o quitar cabeceras de petición. Como en Chrome, redirigir y cambiar cabeceras exigen permiso de host sobre el sitio.

### Barra al desplazar

- **Sale y vuelve en línea recta.** Al bajar por la página, la barra inferior se desliza hacia abajo y al subir vuelve, como en Chrome. Sustituye al «Scroll Compacto», que la plegaba en una mini-píldora con un efecto de profundidad. La barra reaparece al cambiar de pestaña o al cargar otra página. El ajuste pasa a llamarse **Ocultar la barra al desplazar**.
- **Dock Clásico.** Se oculta con el mismo deslizamiento, sin fundido.

### Reproductor Nexo

- **Adelantar y retroceder funcionan en más videos.** Los saltos de ±10 s, la barra y el doble toque ya no envían el video al inicio cuando el servidor no permite pedir partes del archivo, y los saltos rápidos seguidos se acumulan.
- **Videos dentro de un `<iframe>`.** Los reproductores incrustados (de otro dominio) se controlan desde Nexo: barra, saltos y pausa llegan al marco que reproduce, y se ignoran los anuncios pequeños.
- **Aviso claro.** Si el video no permite saltar (directos o servidores sin búsqueda), Nexo lo indica en lugar de no hacer nada. Los subtítulos ya no quedan tapados por los controles.

### Extensiones de escritorio (NXR)

- **Ningún `chrome.*` habitual rompe el script.** Los eventos que Cefrium no ofrece (`tabs.onUpdated`, `alarms.onAlarm`, `contextMenus.onClicked`…) aceptan oyentes y las llamadas no disponibles fallan como en Chrome (`runtime.lastError`).
- **Popups que hablan con la página.** `tabs.query`, `tabs.sendMessage` con respuesta, `tabs.create`, `runtime.openOptionsPage()` y `window.close()` funcionan en el popup; los content scripts pueden enviar mensajes al popup abierto y `runtime.onMessage` admite `sendResponse`, `return true` y promesas.
- **Recursos de la extensión en la página.** `chrome.runtime.getURL()` y las URL de la extensión en su CSS cargan los `web_accessible_resources` (imágenes, fuentes, scripts, JSON) en las páginas donde la extensión está autorizada.
- **Almacenamiento como en Chrome.** `storage.sync` ya no comparte claves con `storage.local`, `storage.onChanged` informa el valor anterior y los cambios del popup llegan a la pestaña activa.

### Mantenimiento

- Gradle 9.9.3, RE2/J 1.9 y material-color-utilities 6.1.0.

## [0.40.5] · 2026-11-30

`versionCode 85` · Chromium 158 · Cefrium 0.22.0

### Nexo Dark Engine (cero destello blanco)

- **Oscuro desde el primer milisegundo.** El escudo oscuro se inyecta mediante `document.adoptedStyleSheets` (inmune a políticas CSP estrictas y activo antes de que exista `<html>`), junto con `MutationObserver` sobre el nodo raíz y escudo temprano de contenedores antes del primer pintado.
- **Transición sin parpadeo con Dark Reader.** En el modo profundo, Dark Reader se precarga al inicio y el escudo oscuro solo se retira cuando sus hojas dinámicas están listas.
- **Lienzo coherente al abrir o cambiar de pestaña.** El pool de procesos en reserva (`SpareRendererPool`), el cambio de pestaña (`MainActivity`) y la navegación (`onLoadStart`) aplican el color de lienzo de Nexo Dark por sitio, y el interruptor por sitio actualiza el motor al momento.

### Traductor moderno de páginas

- **Detección automática y píldora flotante Liquid Glass.** Al cargar una página en otro idioma (solo pestañas normales y conexión directa; nunca en privadas, Burner o proxy/Tor), Nexo detecta el idioma en el dispositivo sin red y muestra arriba una píldora flotante Liquid Glass con traducción en un toque y restauración a «Original».
- **Hoja de opciones rápidas.** Cambio de idioma destino (37 idiomas), selector de motor (Google, DeepL o Nexo AI) y reglas «Traducir siempre este sitio», «Nunca traducir este sitio» y «Nunca traducir este idioma».
- **Corrección y velocidad.** El traductor ahora respeta el idioma elegido en **Ajustes › Idioma de traducción** (antes leía la preferencia de subtítulos), prioriza primero el texto visible en pantalla y divide lotes automáticamente si Google desalinea líneas.

### Subtítulos en vivo

- **Japonés y escrituras sin espacios (CJK/tailandés).** Limpieza automática de espacios artificiales de ASR entre caracteres japoneses (`今日 は 学校 に` → `今日は学校に`), agrupación sensible a cláusulas inconclusas (no corta frases SOV tras partículas como `は`/`が`/`て`/`けど`/`じゃ` antes del verbo o negación `ない`), selección automática monolingüe (`ja`/`ko`) en títulos japoneses/coreanos, botón de un toque «Fijar en 日本語» en `CC`, inferencia de idioma en pistas `.vtt`/`.srt` completas (evita traducir kanjis sueltos como chino) y seguimiento DOM sin espacios.
- **Filtro anti-alucinaciones en música y ruido.** Filtro paso alto vocal en audio PCM (`PlaybackPcm.SpeechFilter` ~185 Hz que atenúa bombos y subgraves antes de Deepgram), ganancia más conservadora (`maxGain = 4.5×`, `floor = 220`), `filler_words=false`, recorte de bordes con confianza `< 0.35`, eliminación de etiquetas musicales embebidas (`[Music]`, `(音楽)`, `♪`), detector de bucles de pares/sílabas (`la la`, `oh yeah oh yeah`) y guardia entre segmentos consecutivos (`HallucinationLoopGuard`), además de basar el contexto reciente solo en voz final confirmada.
- **Coherencia y sincronización real.** Resincronización instantánea al adelantar, retroceder o mover la barra (`captions_seek` + descarte de 320 ms de cola previa al salto), bloques PCM más ágiles (60 ms, cola acotada a 600 ms), caché tolerante a puntuación final (0 ms al confirmar borradores), guardia anti-congelamiento de traducciones anticipadas viejas, TTL en vivo de 3,2 s y descarte de líneas que ya salieron de pantalla.

### Reproductor nativo HTML5 (Reproductor Nexo)

- **Sustitución en un toque del reproductor web.** Nuevo botón flotante **Reproductor** junto a `CC` y `Mini` (más acceso directo **Reproductor Nexo** en pantalla completa y opción «Usar Reproductor Nexo en pantalla completa» en el panel multimedia) que aísla el video HTML5 o `<iframe>` sobre negro puro con hojas CSP-proof (`pip.css`) sin romper MSE, HLS ni la sesión del sitio.
- **Interfaz de cine completa.** Degradados cinematográficos superior e inferior, controles centrales **-10 s / Play-Pause / +10 s** (ajustables al paso de salto por sitio), **barra de progreso interactiva** (`CinemaSeekBar`) con tramo en búfer y burbuja de vista previa temporal al arrastrar, silencio, repetición en bucle, subtítulos (`CC`), `Mini` (PiP), velocidad, ajuste de imagen, giro, bloqueo y cambio instantáneo al reproductor web.
- **Gestos y ergonomía.** Conserva doble toque lateral, brillo/volumen vertical, búsqueda horizontal y 2× al mantener pulsado; en modo Reproductor Nexo ningún toque accidental se filtra a anuncios o capas ocultas del sitio y respeta recortes de cámara (`displayCutout`).

## [0.40.4] · 2026-11-30

`versionCode 84` · Chromium 158 · Cefrium 0.22.0

### Subtítulos en vivo

- **Traducción por frases completas.** Los fragmentos que confirma Deepgram se agrupan en frases antes de traducirlas. Antes cada trozo se traducía por separado y la traducción podía no tener sentido.
- **Sin mezclar idiomas.** La traducción provisional cubre toda la frase en curso. Ya no aparecen líneas como «Mañana vamos a travel to Madrid».
- **Mejor transcripción.** Se usa el modelo nova-3 de Deepgram en todos los idiomas (antes solo en inglés y en detección automática), con nova-2 como respaldo. El corte de frase pasa de 250 a 300 ms de silencio.

## [0.40.3] · 2026-11-29

`versionCode 83` · Chromium 158 · Cefrium 0.22.0

### Corregido

- **Descargas en segundo plano.** Una pestaña que descargaba un archivo ya no se cierra para liberar memoria. Antes la descarga se perdía al congelar la pestaña tras 5 minutos de inactividad, al superar el límite de pestañas abiertas o con poca memoria. Si una descarga se interrumpe por otro motivo, Nexo lo avisa.
- **Descargas privadas.** Al cerrar la última pestaña privada o Burner, Nexo pregunta si los archivos descargados se guardan en Descargas o se borran. Antes quedaban en el teléfono sin aparecer en ninguna lista. En **Descargas privadas**, **Borrar todo** también borra los archivos.
- **Enlaces a una sección (`#ancla`).** Ir a otra sección de la misma página ya no cierra **Buscar en la página** ni cancela un permiso pendiente, como la cámara o el micrófono.
- **Historial y Descargas.** Una entrada dañada ya no vacía la lista completa.
- **Guardar como PDF.** Ya no cierra la app cuando el almacenamiento temporal está lleno.
- **Solo HTTPS.** Las direcciones de la red local (routers, NAS, servidores de desarrollo, `*.local`, `*.lan`, `router`, `nas`) se abren con `http://` sin forzar `https://`.
- **Enlaces `intent:` sin app.** Si el enlace trae una página web alternativa, Nexo la abre en lugar de bloquearlo.
- **Actualizaciones.** La comprobación de versiones nuevas consulta el repositorio actual del proyecto.
- **Transferencia desde la app anterior.** El límite de tamaño se calcula como lo transmite Android, y un perfil grande muestra un aviso claro en lugar de un fallo.

### Rendimiento

- Inicio, el menú y la barra de direcciones ya no leen los favoritos del almacenamiento en cada uso.
- El historial guarda las visitas agrupadas y sin bloquear la interfaz al salir de Nexo.
- La pantalla **Descargas** actualiza el progreso sin reconstruir la lista.
- Nexo ya no prepara una pestaña nueva cada vez que vuelves a la app: la reserva sobrevive a diálogos y permisos y se prepara unos segundos después.
- Los servicios de red de Nexo comparten conexiones.

## [0.40.2] · 2026-11-27

`versionCode 82`

- **Navegación y privacidad.** Nexo bloquea la navegación si el motor rechaza la ruta de red. La recuperación de pestañas, la búsqueda en la página y las miniaturas conservan la pestaña y el documento correctos. Los permisos de los sitios se aíslan por perfil privado o Burner.
- **Descargas y datos.** Las descargas de páginas conservan la petición y el perfil de Chromium. Los archivos se publican al terminar y las descargas directas solo se reanudan por rangos con un ETag fuerte. La importación de datos valida las escrituras.
- **PhantomShield y extensiones.** El bloqueo sigue activo mientras se actualizan las listas. NXR recupera la versión anterior si se interrumpe una actualización y retira el CSS gestionado al revocar permisos.
- **Subtítulos, lector e IA.** Los comandos multimedia llegan al marco correcto, los subtítulos y la traducción cancelan el trabajo obsoleto y el lector carga la biblioteca sin conexión en segundo plano.

## Versiones anteriores

Las notas de versiones anteriores están en cada [release de GitHub](https://github.com/stivencop-lab/Nexo-Browser/releases) y en la documentación histórica: [v0.29.0](docs/VERSION-0.29.0.md), [v0.28.0](docs/VERSION-0.28.0.md) y las [auditorías](docs/README.md#historial).

[0.40.8]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.8
[0.40.7]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.7
[0.40.6]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.6
[0.40.5]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.5
[0.40.4]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.4
[0.40.3]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.3
[0.40.2]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.2
