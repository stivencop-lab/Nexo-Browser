# Nexo Toolkit: análisis de viabilidad y plan de implementación

Análisis de la especificación *Nexo Toolkit* contra el código de Nexo Browser **v0.40.3** (Chromium 158, Cefrium 0.22.0). Indica qué existe ya, qué permite la API pública de Cefrium, qué riesgos hay de romper funciones actuales y en qué orden conviene implementar cada herramienta. Ninguna de las siete funciones está implementada.

## Resumen

| Herramienta | Viabilidad | Riesgo para lo existente | Lo que ya hay en el código | Bloqueo a resolver primero |
| --- | --- | --- | --- | --- |
| Link Intelligence | Alta | Bajo | `UrlSafety`, `ShieldPolicy.stripTrackingParams`, `MalwareSignals` (punycode, typosquatting), `NativeImagePolicy.publicDns`, `ExternalApps`, perfiles privado y Burner | Ninguno |
| Scanner | Media | Bajo | `CefriumBrowser.captureBitmap`, captura de miniaturas (`TabPreviewStore`), detección de capturas vacías, traductores de `CaptionProtocol`, extractor de texto del DOM | Tamaño del APK con OCR (Tesseract) |
| Universal Scanner | Media | Bajo, si usa su propia actividad | `FileProvider`, `PdfRenderer` de Android, manejo de intents en `MainActivity` | Motor de Scanner |
| Upload Shield | Media (imágenes) · Baja (PDF) | Medio en la fase integrada | `CefriumFileChooserCallback.select(String[])`, `CefriumFileChooserParams.createIntent()` | Que Chromium acepte copias `content://` en el selector |
| Live Activities | Media | Bajo | Notificaciones de descarga con `ProgressStyle` (Android 16), `MediaPlaybackService`, estado observable de `NexoAiController` | Ejecución en segundo plano (las descargas no usan servicio en primer plano) |
| Permission Lease | Media-baja | Medio | `SitePermissionStore` (persistente y efímero por ámbito), `SitePermissions`, `SiteControlSheet`, `setContentSetting` | No hay API para cortar una cámara o micrófono ya activos |
| Floating Web Widgets | Baja | Alto | `PageBridge`, `TabPreviewStore`, PiP de una sola ventana | Coste de un Chromium vivo por widget y pestañas congeladas a los 5 min |

**Recomendación:** empezar por Link Intelligence y el lector de códigos QR, que se apoyan en código existente y se prueban en JVM. Reducir el alcance de Floating Web Widgets e implementarlo al final. Antes de Permission Lease y de Upload Shield integrado hay que hacer pruebas de viabilidad en un teléfono real.

## Cómo implementarlo sin romper lo existente

Estas reglas valen para todas las fases y responden al requisito de no introducir errores en funciones actuales.

1. **Cada herramienta tras su propio ajuste.** Un ajuste por herramienta (`BrowserPrefs`) y entradas nuevas en el menú o en el menú contextual. Ningún flujo actual cambia hasta que el usuario activa la herramienta. Desactivarla devuelve el comportamiento de v0.40.3, y eso es la vía de vuelta atrás.
2. **Código nuevo aparte y puro.** Paquetes nuevos (`toolkit/link`, `toolkit/visual`, `toolkit/privacy`, `toolkit/activity`) con la lógica sin dependencias de Android, como ya hacen `CaptionProtocol`, `DownloadPlan` o `TabNavigation`. La capa Android queda fina: vistas, intents y llamadas a Cefrium.
3. **Puntos de contacto enumerados.** Cada PR lista las clases existentes que toca. Esperados: menú de `MainActivity`, `onContextElement`, `AndroidManifest.xml` (actividad nueva), `SiteControlSheet`, y `PagePrompts.chooseFiles` solo en la fase integrada de Upload Shield. `TabManager`, `CefriumEngineSession`, `PageBridge` y el puente JS no deberían cambiar en las primeras fases.
4. **Pruebas de caracterización antes de tocar.** Antes de modificar un comportamiento existente se fija con pruebas JVM: intents de `MainActivity`, ámbitos de `SitePermissionStore`, selector de archivos por defecto. Así una regresión rompe una prueba y no llega al usuario.
5. **Lo privado no se guarda.** Las pestañas privadas y Burner no conservan capturas, resultados, concesiones ni actividades, y las ventanas de resultados usan `FLAG_SECURE` como `WindowPrivacy`. Es el mismo patrón que las descargas privadas de v0.40.3.
6. **Límites explícitos.** Imágenes con un lado máximo de 4096 px, trabajo fuera del hilo principal con un ejecutor propio, cancelación al salir y archivos temporales en `cacheDir` que se borran al terminar o cancelar.
7. **Tamaño del APK vigilado.** El APK ARM64 ya pesa 115 MiB. Conviene añadir a la CI una comprobación de tamaño (`tools/check_apk_size.py`) que falle si una dependencia supera el presupuesto acordado.
8. **Política de la CI intacta.** Solo la API pública `com.cefrium.*`, sin `addJavascriptInterface` y sin `.proceed()` en errores TLS. Ninguna herramienta necesita saltarse esas reglas.
9. **Un PR por fase**, con CI en verde, una lista de pruebas en dispositivo y el registro en `CHANGELOG.md`. Nada se anuncia como disponible hasta verificarlo en un teléfono.

## Fase 0: pruebas de viabilidad

Experimentos cortos en una rama aparte. Ninguno toca la app publicada. Cada resultado negativo reduce el alcance de una fase posterior.

| Prueba | Qué se mide | Afecta a |
| --- | --- | --- |
| Captura de región | `captureBitmap` frente a PixelCopy de la superficie: tiempo, memoria, coordenadas con zoom y escala, y resultado con vídeo protegido (se espera negro) | Scanner |
| Selector propio de archivos | `chooseFiles` devuelve `true`, se lanza `params.createIntent()` y se llama a `callback.select()` con URIs `content://` de `FileProvider`. Hay que probar selección múltiple, cámara y cancelación | Upload Shield integrado |
| Revocación de permisos activos | Con una videollamada abierta: `setContentSetting(origin, CAMERA, ASK)`, `stopAllMedia()`, `reload()`. Se comprueba si el indicador de cámara de Android se apaga | Permission Lease |
| OCR en ARM32 | Tesseract (por ejemplo, Tesseract4Android, Apache 2.0) con datos `fast` de español e inglés: tamaño por ABI, precisión y tiempo en un teléfono de gama baja | Scanner, Universal Scanner, Upload Shield |
| Trabajo en segundo plano | `JobScheduler` frente a un servicio en primer plano para consultas periódicas, con los límites de Android 14 y 15 | Live Activities, Widgets |
| Refresco de una página oculta | Si una pestaña oculta sigue actualizando su DOM y cuánto consume, frente a la congelación de `TabFreezeManager` a los 5 minutos | Widgets |

## Fase 1: Link Intelligence

**Lo que ya existe.** `UrlSafety` (esquemas, credenciales y parámetros sensibles como `token`, `signature` o `x-amz-*`), `ShieldPolicy.stripTrackingParams` y `PhantomShield.cleanNavigation` (limpieza de rastreo), `MalwareSignals` (punycode, typosquatting, alojamientos compartidos), `ExternalApps` (intents saneados) y `NativeImagePolicy.publicDns`, que impide resolver hacia redes privadas.

**Lo que falta**
- Detección de nombres engañosos sin red: etiquetas que mezclan alfabetos (latino con cirílico o griego) con `Character.UnicodeScript`, y una tabla acotada de caracteres confundibles. Es la misma idea que la política IDN de Chrome. `java.net.IDN` convierte entre punycode y Unicode.
- Una hoja **Inspeccionar enlace** con URL original y saneada, dominio real, esquema, posible descarga y señales. Se abre desde el menú contextual de un enlace, desde un enlace pegado y, si el usuario lo activa, desde los enlaces que llegan de otras apps.
- Resolución de acortadores **solo a petición**: un cliente derivado de `NexoHttp`, sin cookies ni credenciales, con DNS público, como mucho 5 saltos y validación de cada destino. Es el mismo patrón que `NativeImageNetwork.fetch`.
- Abrir en modo normal, privado o Burner con `TabManager.createTab`, que ya respeta la ruta de red de la identidad.

**Riesgos y cómo evitarlos**
- No cambiar el flujo actual de enlaces externos (`handleNavigationIntent`) salvo con el ajuste activado.
- No quitar parámetros de enlaces firmados: si `UrlSafety` detecta un parámetro sensible, se muestra la diferencia y no se aplica sola.
- La reputación es opcional y se presenta como «sin datos», nunca como «seguro».

**Pruebas:** JVM para homógrafos, mezcla de alfabetos, parámetros firmados y límites de redirección con DNS simulado (`NativeImageNetworkTest` ya simula DNS).

## Fase 2: Scanner y motor visual

**Lo que ya existe.** `CefriumBrowser.captureBitmap()` y la captura de superficie que usan las miniaturas, la detección de capturas uniformes (`TabPreviewStore.isBlank`), los traductores (Google, DeepL e IA) y el extractor de texto visible del DOM de Nexo AI.

**Diseño**
- Fase 2a, códigos: QR y códigos de barras con **ZXing core** (Apache 2.0, Java puro, funciona igual en ARM32 y ARM64). Es pequeño y aporta valor desde el principio.
- Fase 2b, OCR: Tesseract con datos de español e inglés. Para no inflar el APK, conviene descargar los datos de idioma a petición, con la suma SHA-256 fijada en el código, como hace el actualizador.
- **Texto real antes que OCR:** si la región seleccionada contiene texto del DOM, se usa ese texto, que es exacto. El OCR queda para imágenes, `canvas` y fotogramas de vídeo.
- Selección de región con una capa nativa sobre la vista de página. Las coordenadas se convierten con la escala real del mapa de bits.
- Una captura negra o uniforme (contenido protegido) se informa como «no se puede capturar» y nunca se intenta saltar la protección.

**Riesgos:** memoria al capturar la página entera (se recorta y reduce antes del OCR), y no guardar capturas de pestañas privadas.

## Fase 3: Universal Scanner

- Una **actividad nueva y exportada** (`ScannerActivity`) con `ACTION_SEND` y `ACTION_SEND_MULTIPLE` para `image/*` y `application/pdf`. `MainActivity` y su filtro actual de `text/plain` no cambian.
- Para la cámara, `ACTION_IMAGE_CAPTURE` con una URI de `FileProvider`, sin CameraX. Como Nexo ya declara el permiso de cámara para los sitios, Android exige concederlo antes de usar esa acción: se pide en el momento, con la explicación de para qué. Las imágenes de la galería llegan por el selector del sistema (SAF), sin permiso de almacenamiento.
- Los PDF se abren con `PdfRenderer` de Android, sin dependencias nuevas, con límite de páginas y tamaño.
- Se valida el contenido real (cabeceras de imagen o PDF y dimensiones), no la extensión, y las copias temporales se borran al terminar.
- Los enlaces detectados se abren a través de Link Intelligence.

## Fase 4: Upload Shield

- **Fase 4a, flujo independiente, solo imágenes.** El usuario elige una imagen, Nexo crea una copia sin metadatos y la comparte o la guarda; el original no se toca. En JPEG se eliminan los segmentos APP1 (EXIF y XMP) y APP13 (IPTC) sin recomprimir. Si la orientación no es la normal, se aplica antes de quitarla. Un verificador independiente vuelve a leer la copia y solo se declara eliminado lo que confirma. La ocultación de regiones pinta píxeles opacos sobre la copia, así que no se puede recuperar.
- **Fase 4b, integrada en las cargas web.** Solo si la prueba de la fase 0 confirma que `callback.select()` acepta copias `content://`. `chooseFiles` mantiene el selector de Chromium por defecto. El escudo actúa solo con el ajuste activado y nunca afirma proteger cargas que no pasan por él.
- **PDF:** Android no trae una API para escribir metadatos de PDF. Haría falta una biblioteca (por ejemplo, PdfBox-Android, Apache 2.0, de varios MB). Se recomienda dejarlo fuera de la primera versión y no confundir ocultar visualmente con eliminar el texto.

## Fase 5: Live Activities

- **Reutilizar, no duplicar.** `DownloadStore` ya publica el progreso real con `Notification.ProgressStyle` y la promoción a Live Update de Android 16. El centro de actividades debe absorber ese código, no crear una segunda notificación de descargas.
- Adaptadores iniciales: descargas (progreso real), Nexo AI (estado de `NexoAiController`: en curso, terminada o fallida) y reproducción multimedia.
- Estados: pendiente, en curso, completada, fallida, cancelada, interrumpida y desconocida. Un proceso que Android cerró se muestra como interrumpido.
- **Limitación actual que conviene conocer:** las descargas usan hilos del proceso, sin servicio en primer plano, y Android puede cerrarlas en segundo plano. Un servicio de tipo `dataSync` tiene un límite de tiempo en Android 15. Esto debe resolverse antes de prometer seguimiento en segundo plano.
- GitHub Actions: un token del usuario guardado con `SecretStore`, consultas a la API oficial respetando sus límites, y `JobScheduler` para consultas periódicas (cada 15 minutos como mínimo) en lugar de un servicio permanente.
- En la pantalla de bloqueo, contenido genérico (`setPublicVersion`), como ya hacen las descargas. Las actividades privadas no se guardan.

## Fase 6: Permission Lease

- **Lo que ya existe:** `SitePermissionStore` guarda decisiones por origen y tiene un ámbito efímero para privadas y Burner. `SitePermissions` atiende las peticiones y `SiteControlSheet` muestra los permisos por sitio.
- **API de Cefrium:** `CefriumPermissionRequest.grant()/deny()` y `CefriumBrowser.setContentSetting(origin, permiso, ALLOW/BLOCK/ASK/DEFAULT)`. **No hay API para detener una cámara o micrófono ya en uso.** Solo están `stopAllMedia()`, `reload()` y `close()`.
- **Diseño:** cada concesión se registra con origen, ámbito, tipo y vencimiento. La caducidad se evalúa al navegar, al reanudar, al restaurar y al cerrar la pestaña, sin depender solo de temporizadores. Al vencer, `setContentSetting(origin, permiso, ASK)`. Las concesiones temporales no se guardan en disco y no sobreviven a un reinicio.
- **Riesgo principal:** si la fase 0 muestra que la captura activa no se corta, la revocación tendría que recargar la pestaña con un aviso explícito. Si ni eso garantiza el corte, la opción no debe ofrecerse como segura.
- Nunca se revoca el permiso de Android de la app para resolver un permiso web.

## Fase 7: Floating Web Widgets (alcance reducido)

**Por qué es la fase de más riesgo**
- Cada widget en vivo necesita un Chromium con su propio proceso de renderizado, del orden de cien MB.
- Las pestañas ocultas se congelan a los 5 minutos (`TabFreezeManager`) y Chromium frena las páginas ocultas.
- PiP solo admite una ventana.
- Las ventanas sobre otras apps exigen el permiso especial `SYSTEM_ALERT_WINDOW` y un servicio para seguir actualizándose.

**Propuesta por etapas**
1. Widgets dentro de Nexo hechos de instantáneas de una región, con origen y hora visibles. Solo se actualizan mientras la pestaña de origen está viva y, si no, se marcan como desactualizados.
2. Widgets de datos: el texto de un elemento elegido, que se obtiene con `PageBridge` y se refresca a intervalos limitados. Una alternativa con menos riesgo que las ventanas flotantes es un **widget de pantalla de inicio de Android** (`AppWidget`), que el sistema actualiza sin servicios permanentes.
3. Ventanas flotantes sobre otras apps, solo como experimento y con permiso explícito.

## Orden recomendado

| Orden | Fase | Motivo |
| --- | --- | --- |
| 0 | Pruebas de viabilidad | Deciden el alcance de Upload Shield integrado, Permission Lease y Widgets |
| 1 | Link Intelligence | Bajo riesgo, se apoya en código existente y se prueba en JVM |
| 2 | Scanner: códigos QR, después OCR | ZXing es pequeño; el OCR depende del presupuesto de tamaño |
| 3 | Universal Scanner | Reutiliza el motor; actividad independiente |
| 4 | Upload Shield, imágenes en flujo independiente | Verificable sin depender del selector de Chromium |
| 5 | Live Activities: descargas y Nexo AI | Absorbe la notificación de descargas existente |
| 6 | Permission Lease | Solo tras confirmar en un teléfono cómo se corta la captura |
| 7 | Floating Web Widgets, alcance reducido | Mayor coste en memoria y batería |

Respecto a la especificación, Upload Shield y Live Activities cambian de orden porque Upload Shield en imágenes no depende de pruebas de dispositivo y Live Activities requiere resolver primero la ejecución en segundo plano. Permission Lease baja por el bloqueo de la API.

## Dependencias candidatas

| Biblioteca | Uso | Licencia | Comentario |
| --- | --- | --- | --- |
| ZXing core | QR y códigos de barras | Apache 2.0 | Java puro, sin bibliotecas nativas |
| Tesseract (por ejemplo, Tesseract4Android) | OCR | Apache 2.0 | Bibliotecas nativas por ABI y datos de idioma: medir el tamaño en la fase 0 |
| androidx.exifinterface | Leer orientación y metadatos | Apache 2.0 | Pequeña; la eliminación se verifica aparte |
| PdfBox-Android (opcional) | Metadatos de PDF | Apache 2.0 | Grande; fuera de la primera versión |

Ninguna depende de Google Play Services, Firebase ni ML Kit. Las licencias deben añadirse a [Licencias y avisos](LICENCIAS.md).

## Diferencias con la especificación

- **Versión base:** la especificación parte de v0.40.2; este análisis usa v0.40.3, que ya incluye la pregunta al cerrar pestañas privadas con descargas y la protección de pestañas que están descargando.
- **«Progreso real de descargas»** ya existe, con Live Update en Android 16. Live Activities debe integrarlo, no reimplementarlo.
- **«Limitaciones del selector de archivos de Cefrium».** La API pública sí permite un selector propio (`select(String[])`, `createIntent()`, `parseResult()`). Falta verificar en un teléfono que acepta copias `content://`.
- **Revocar el acceso activo a cámara y micrófono** no tiene una API directa en Cefrium 0.22.0. La especificación ya lo anticipa y este análisis lo confirma en la API.
