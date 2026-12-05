# Migración a Cefrium 0.23.0 (Chromium 158)

Continúa [`CEFRIUM-0.22-MIGRACION-Y-LIMITES.md`](CEFRIUM-0.22-MIGRACION-Y-LIMITES.md) y responde a la lista de
novedades publicada en el issue `#84` (comentario del 30-11-2026). Cefrium 0.23.0 mantiene el mismo
motor que 0.22.0 (Chromium `158.0.8127.18`, rama CEF `8127`) y añade API. Notas oficiales:
<https://cefrium.com/releases/>.

---

## 1. Resumen

| | 0.22.0 | 0.23.0 |
| --- | --- | --- |
| Chromium | 158.0.8127.18 | 158.0.8127.18 (sin cambios) |
| Artefactos | `cefrium-sdk-core`, `cefrium-native-codecs-{arm64-v8a, armeabi-v7a}`, plugin `com.cefrium` | los mismos |
| Cambios rompientes para Nexo | — | ninguno: compila sin tocar código (Nexo no usaba las clases movidas a `com.cefrium.internal`) |

Archivos de la actualización: `build.gradle.kts`, `app/build.gradle.kts`, `gradle/verification-metadata.xml`,
`gradle/cefrium-0.23.0.sha256` (sustituye al de 0.22.0), `gradle.properties`, y lo mismo en `cefrium-prototype/`.

## 2. Verificación de artefactos

- `SHA256SUMS-0.23.0` de la release `v0.23.0` en Codeberg: firma `SHA256SUMS-0.23.0.asc` válida (`GOODSIG` /
  `VALIDSIG`) con la clave del mantenedor `2A840ED00DE669F4219B8B3302A79E3B82151695` (subclave
  `5B639D9BFE995C6418CEFA8970CB7258A38E268F`), la misma que firmó 0.22.0.
- Los `.aar` de `cefrium-sdk-core`, `cefrium-native-codecs-arm64-v8a`, `-armeabi-v7a` y `-x86_64` coinciden con
  esa lista y con los `.sha256` de `maven.cefrium.com`.
- El plugin (`.jar`), los `.pom` y el marcador `com.cefrium.gradle.plugin` se comprobaron contra los `.sha256` de
  Maven y quedan fijados en `gradle/verification-metadata.xml` (Gradle rechaza cualquier otro binario de
  `com.cefrium`).

## 3. Novedades de 0.23.0 que Nexo adopta

| Novedad de 0.23.0 | Límite de 0.22.0 que cierra | Cambio en Nexo |
| --- | --- | --- |
| `QueryHandler.onQueryCanceled(queryId)` | §4.1.1: esperas aparcadas de marcos ya destruidos | `PageChannel.cancel(queryId)` suelta la espera al instante; `PhantomShield` (pestañas y panel) y `ShieldAiHost` lo implementan. El tope `MAX_WAITERS = 32` queda como defensa ante páginas con muchos iframes. |
| `setBackgroundMediaAllowed(boolean)` | §4.2.5: `onPause()` en PiP silenciaba al cerrar la ventana | `CefriumEngineSession.applySettings()` lo fija con la preferencia «Audio en segundo plano» (no con el estado pasajero de PiP). `MainActivity.onPause()` ya reenvía siempre `onPause()` al motor en PiP: se recupera la imagen al encender la pantalla en Android 10 también con audio de fondo. |
| `CefriumResourceInterceptor.onBeforeSendRequest` + `CefriumRequestChange` | §4.3.7: sin redirección ni cabeceras en vuelo | `PhantomShield.Interceptor.onBeforeSendRequest`: cabecera `Sec-GPC: 1` cuando GPC está activo, y acciones DNR `upgradeScheme`, `redirect` y `modifyHeaders` de las extensiones (`DnrBridge.modify`). |
| `onCanSendCookie` / `onCanSaveCookie` con el sitio de primer nivel | §4.3.8: «Solo propias» decidía con el host aproximado de la pestaña | `ShieldPolicy.isFirstPartyCookie(url, firstPartyUrl, respaldo)`: usa el *site-for-cookies* de Chromium; vacío = un marco intermedio de otro sitio = tercera parte. La firma de tres argumentos queda como respaldo. |
| `DownloadItem.getMethod()` | §4.3.10: descargas POST | Nexo ya deja descargar todo al motor; ahora una descarga POST no guarda su URL como «enlace de origen» (con un GET no devolvería el archivo). `EngineDownload.replayable`. |
| `moveToActivity(activity)` | §4.4.11: recrear la Activity recargaba las pestañas | `CefriumEngineSession.ensureBrowser()` mueve el navegador a la Activity nueva (modo oscuro del sistema, pantalla dividida, plegables) conservando documento, scripts y medios. Si el motor lo rechaza, se recrea como antes. `EngineDiagnostics` cuenta `moves`. |
| `CefriumProfile.preconnect(url)` | §4.4.12: sin conexión anticipada | `CefriumEngine.speculativeConnect(context, url, isPrivate)` (perfil normal o privado). Se usa al navegar y al enfocar la barra de direcciones (buscador; solo pestañas normales con conexión directa, nunca Burner ni proxy). |
| Plugin: campos `R` de Chromium no finales | §4.5.15: 199.021 avisos de R8 | Se retira `android.r8.optimizedResourceShrinking=false` de `gradle.properties`. |

### Reglas DNR que ahora se ejecutan

`DnrBridge` compila, además de `block`/`allow`, las acciones:

- `upgradeScheme`: `http://` → `https://`. No necesita permiso de host (como en Chrome).
- `redirect`: `url` (solo `http(s)`), `transform` (`scheme`, `host`, `port`, `path`, `query`, `fragment`,
  `queryTransform.removeParams` / `addOrReplaceParams`) y `extensionPath` (recurso `web_accessible_resources`
  servido por `NxrWebResources`; solo para subrecursos, nunca para marcos, para no mostrar una página de error).
- `modifyHeaders`: `requestHeaders` con `set` y `remove`.

Seguridad, como en Chrome o más estricto: `redirect` y `modifyHeaders` exigen permiso de host del usuario sobre la
petición y, para subrecursos, sobre su iniciador; un `allow` de prioridad igual o mayor los anula; nunca se tocan
`Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, `Upgrade`, `TE`, `Expect`, `Proxy-*` ni `Sec-*`, y los
valores con saltos de línea se descartan. Una regla que no se puede aplicar entera se ignora (nunca se debilita).
Fuera de alcance: reglas dinámicas o de sesión, `regexFilter` / `regexSubstitution`, `allowAllRequests`, `append`
(el motor no da el valor actual de la cabecera) y cabeceras de respuesta (`onBeforeSendRequest` solo ve la petición).

## 4. Arreglos del motor que Nexo recibe sin tocar código

- **Enlaces externos** (`tel:`, `mailto:`, `geo:`, `intent:`, *app links*): en 0.22.0 no hacían nada salvo
  `market://`. Las navegaciones de la página principal ya las abría Nexo (`TabManager.onLoadRequest` →
  `ExternalApps.open`); ahora también funcionan desde iframes y navegadores fuera de pantalla.
- **`video.requestPictureInPicture()`** abre la ventana PiP del motor (`CefVideoPipActivity`). El Smart PiP de Nexo
  (al salir con el botón de inicio) sigue igual, con su recorte `pip.css` de `PageBridge`.
- **Foco de una pestaña nueva** en una ventana ya enfocada (portapapeles y sensores funcionan sin tocar la página).
- **Selector de archivos:** `capture` correcto para selectores propios (Nexo delega en el nativo).
- **DevTools** antes de la primera carga conserva el orden de las llamadas.

## 5. Novedades que Nexo todavía no adopta, y por qué

| Novedad | Motivo |
| --- | --- |
| `addDocumentStartJavaScript(script, reglas, mundoAislado)` | NXR inyecta los content scripts por etapas (`document_start/end/idle`) con `evaluateJavaScript` y un permiso efímero por documento (sesión, extensión, origen, generación). Un script de `document_start` registrado de forma permanente no encaja con ese modelo de permisos; pasar NXR a mundos aislados es un rediseño propio (un mundo por extensión, permisos por documento desde el mundo aislado) y se hará en un PR aparte. |
| `evaluateJavaScriptInFrame` | Útil para Dark Reader y content scripts `all_frames` en iframes de otro origen. Requiere seguir los marcos con `CefriumFrameHandler`; va junto al punto anterior. |
| `setMediaSessionListener`, `performMediaAction`, `seekMediaSession` | `media-reporter.js` alimenta también el rectángulo del video para Smart PiP, el Reproductor Nexo y los subtítulos. Sustituirlo exige fusionar las dos fuentes sin parpadeos; se probará en dispositivo antes de cambiar la notificación multimedia. |
| `CefriumProfile.ephemeral(name)` para Burner | Un perfil efímero se vacía al cerrarse su último navegador, y Nexo libera los navegadores de pestañas en segundo plano para ahorrar memoria: la identidad Burner perdería su sesión y, al recrearse el perfil, su proxy. Se mantiene el perfil con nombre, vaciado al cerrar la identidad y borrado al arrancar. |
| `CefriumPush.onEndpointChanged` | Nexo no ofrece Web Push. |

## 6. Límites que siguen en 0.23.0

- Proxy por perfil (no por pestaña): sin cambios, Burner sigue usando un perfil por identidad.
- `CefResumeBridge`: se mantiene con su telemetría (`watchdog`) hasta confirmarlo en hardware real.
- `onBeforeSendRequest` no ve ni cambia cabeceras de respuesta.
- Mundos aislados solo para scripts de `document_start` registrados (no para `evaluateJavaScript`).

## 7. Verificación en esta rama

| Comprobación | Resultado |
| --- | --- |
| Firma GPG y SHA-256 de Cefrium 0.23.0 | OK (sección 2) |
| Compilación contra la API 0.23.0 | OK, sin avisos de API obsoleta de Cefrium |
| Pruebas JVM (`:app:testDebugUnitTest`, `:app:testReleaseUnitTest`) | 416 / 416 OK en cada variante (67 suites) |
| Pruebas JavaScript (`node --test app/src/test/js/*.test.cjs`) | 293 / 293 OK |
| `:app:assembleDebug`, `:app:assembleRelease` | OK. Release con R8 y *resource shrinking* optimizado: 0 avisos de «final R class ids»; `arm64-v8a` 117.207.270 B (antes 120.747.329 B), `armeabi-v7a` 88.155.578 B (antes 91.701.109 B) |
| `tools/check_release_reflection.py` | 66 / 66 clases de arranque conservan su constructor en los dos APK release |
| `tools/check_apk_identity.py` | OK en los 4 APK (debug y release) |
| `:app:lintDebug` | 0 errores |
| Política de seguridad de CI (sin `org.chromium.*`, `javascript:`, `addJavascriptInterface`, `.proceed()`) | OK |
| Prototipo `cefrium-prototype` (`:app:assembleDebug`) | OK con Cefrium 0.23.0 |

Pruebas nuevas: `PageChannelTest` (cancelación de esperas), `DnrBridgeTest` (`upgradeScheme`, `redirect`,
`transform`, `extensionPath`, `modifyHeaders` y permisos de host) y `ShieldCookiePolicyTest`.

## 8. Pendiente en dispositivo físico (ARM, Android 10+)

1. **PiP + audio de fondo:** con la opción activa, cerrar la ventana mini y apagar la pantalla no corta el audio;
   con la opción desactivada, cerrar la ventana mini lo pausa.
2. **Android 10:** pantalla apagada y encendida con PiP abierto: la imagen vuelve.
3. **`moveToActivity`:** cambiar el modo oscuro del sistema o entrar en pantalla dividida con un video en
   reproducción: sigue sonando sin recargar; `EngineDiagnostics` muestra `moves > 0`.
4. **Enlaces `tel:` / `mailto:` / `intent:`** desde la página y desde un iframe: se abre la app **una sola vez**.
5. **PiP del sitio:** botón PiP de un reproductor web abre la ventana flotante; expandirla vuelve a Nexo.
6. **Cookies «Solo propias»:** inicio de sesión en un sitio con SSO en iframe del mismo sitio y anuncios de terceros.
7. **GPC:** una página que muestre las cabeceras recibidas ve `Sec-GPC: 1` (y no la ve con GPC desactivado).
8. **DNR:** una extensión MV3 con reglas `upgradeScheme` / `redirect` / `modifyHeaders` y permiso de host.
