<div align="center">

<a href="#descargar">
  <img src="docs/brand/nexo-hero.png" alt="Nexo Browser: Chromium nativo, sin ruido ni rastreo" width="100%" />
</a>

<br /><br />

<a href="https://github.com/stivencop-lab/Nexo-Browser/releases/latest"><img src="https://img.shields.io/github/v/release/stivencop-lab/Nexo-Browser?style=flat-square&label=versi%C3%B3n&labelColor=1F232E&color=6366F1" alt="Última versión" /></a>
<img src="https://img.shields.io/badge/Android-10%2B-16A34A?style=flat-square&labelColor=1F232E" alt="Android 10 o posterior" />
<img src="https://img.shields.io/badge/Chromium-158-2563EB?style=flat-square&labelColor=1F232E" alt="Chromium 158" />
<a href="LICENSE"><img src="https://img.shields.io/badge/licencia-Apache%202.0-0D9488?style=flat-square&labelColor=1F232E" alt="Licencia Apache 2.0" /></a>
<a href="https://github.com/stivencop-lab/Nexo-Browser/actions/workflows/main.yml"><img src="https://img.shields.io/github/actions/workflow/status/stivencop-lab/Nexo-Browser/main.yml?branch=main&style=flat-square&label=CI&labelColor=1F232E" alt="Estado de la CI" /></a>

<br /><br />

<a href="#descargar"><img src="https://img.shields.io/badge/Descargar%20para%20Android-v0.40.7-2563EB?style=for-the-badge&logo=android&logoColor=white&labelColor=1F232E" alt="Descargar Nexo Browser v0.40.7 para Android" /></a>

<br /><br />

**Navegador para Android con Chromium completo, bloqueo de anuncios integrado y extensiones de escritorio.**<br />
Sin Google Play Services, sin analítica, sin cuentas.

<a href="#descargar">Descargar</a> ·
<a href="#novedades-en-v0407">Novedades</a> ·
<a href="#funciones">Funciones</a> ·
<a href="#primeros-pasos">Primeros pasos</a> ·
<a href="#privacidad-y-seguridad">Privacidad</a> ·
<a href="#desarrollo">Desarrollo</a>

</div>

---

## Por qué Nexo

- **Chromium de verdad, sin Google.** Nexo lleva dentro el motor Chromium 158 (mediante [Cefrium](https://cefrium.com)), así que las páginas funcionan como en Chrome, pero sin Google Play Services, Firebase ni ML Kit.
- **Bloqueo integrado.** PhantomShield bloquea anuncios, rastreadores, ventanas emergentes y mineros de criptomonedas, y quita los parámetros de rastreo de los enlaces. No hace falta instalar nada.
- **Privacidad por pestaña.** Las pestañas privadas y las identidades **Burner** usan perfiles aislados; una identidad Burner puede tener su propio proxy y un correo temporal.
- **Extensiones de escritorio.** Instala extensiones de Chrome Web Store y Edge Add-ons. Nexo verifica su firma y te muestra los permisos antes de activarlas.
- **Leer, traducir y ver.** Modo lectura con voz y archivo sin conexión, traducción de la página, vídeo en ventana flotante (PiP), reproducción en segundo plano y subtítulos en vivo.
- **IA bajo tu control.** Nexo AI funciona con el proveedor y la clave que elijas, y tú decides qué parte de la página se envía.

## Descargar

**Nexo Browser v0.40.7** · Android 10 o posterior · teléfonos ARM

| Tu teléfono | APK firmado | Tamaño aprox. |
| --- | --- | ---: |
| **64 bits**: casi todos los teléfonos actuales | [Nexo-v0.40.7-arm64-v8a.apk](https://github.com/stivencop-lab/Nexo-Browser/releases/download/v0.40.7/Nexo-v0.40.7-arm64-v8a.apk) | 112 MiB |
| **32 bits**: teléfonos antiguos o de gama de entrada | [Nexo-v0.40.7-armeabi-v7a.apk](https://github.com/stivencop-lab/Nexo-Browser/releases/download/v0.40.7/Nexo-v0.40.7-armeabi-v7a.apk) | 84 MiB |

[Notas de la versión](https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.7) · [SHA256SUMS.txt](https://github.com/stivencop-lab/Nexo-Browser/releases/download/v0.40.7/SHA256SUMS.txt) · [Todas las versiones](https://github.com/stivencop-lab/Nexo-Browser/releases)

- **¿No sabes cuál elegir?** Descarga el de 64 bits. Si Android dice que la app no es compatible con tu teléfono, usa el de 32 bits.
- **Primera instalación.** Android te pedirá permitir la instalación desde el navegador o el gestor de archivos que abra el APK.
- **Actualizaciones.** Nexo busca versiones nuevas cada 12 horas (**Ajustes › Actualizaciones**) y, antes de instalar, comprueba la firma oficial del proyecto y el SHA-256. Instalar una versión nueva encima conserva tus pestañas, favoritos y ajustes.

<details>
<summary>Comprobar la arquitectura y la integridad a mano</summary>

Con el teléfono conectado por ADB, consulta qué arquitecturas admite. Si aparece `arm64-v8a`, usa el APK de 64 bits:

```bash
adb shell getprop ro.product.cpu.abilist
```

Para verificar la descarga, guarda el APK junto a `SHA256SUMS.txt` de la misma versión y ejecuta:

```bash
sha256sum --ignore-missing -c SHA256SUMS.txt
```

Android solo actualiza encima si el APK tiene el mismo paquete (`com.nexo.browser`), el mismo certificado de firma y una versión superior. Las compilaciones de desarrollo usan otro certificado. [Actualizaciones y firma](docs/ACTUALIZACIONES-Y-FIRMA.md) · [Transferencia desde la app anterior](docs/TRANSFERENCIA-PERFIL.md)

</details>

## Novedades en v0.40.7

- **Más espacio para los controles.** Las páginas respetan las barras de Android. Los menús, las sugerencias y la lista de pestañas se adaptan al teclado y a la rotación del teléfono.
- **Agente Nexo AI multipaso en sitios reales.** Pedirle a Nexo AI que busque una canción o vídeo en YouTube y lo reproduzca ahora abre la búsqueda directamente dentro de YouTube, lee los resultados reales de la página (incluyendo Shadow DOM), pulsa el vídeo adecuado y controla la reproducción, además de permitir ajustar volumen y tema.
- **Más seguridad y privacidad.** La clave de IA de PhantomShield pasa a Android Keystore con migración automática; se refuerzan el aislamiento de pestañas privadas y Burner, la protección anti-SSRF y las validaciones del puente JavaScript y extensiones NXR.
- **PhantomShield más compatible.** Excepciones transparentes para pagos 3-D Secure, listas de filtros sincronizadas por categoría activa (incluidos selectores de molestias) y motor de red optimizado.
- **Rendimiento y estabilidad.** Menos trabajo en el hilo principal, ciclo de vida de pestañas más sólido en Cefrium 0.23.0, cierre masivo de pestañas más fluido y retirada de dependencias sin uso (~281 KB menos por APK).
- **Accesibilidad y ergonomía.** Objetivos táctiles de 48 dp, etiquetas revisadas y mejor adaptación de paneles al girar la pantalla o usar pantalla dividida.

La v0.40.6 trajo Cefrium 0.23.0, barra inferior que se desliza al desplazar, mejoras en el Reproductor Nexo y mayor compatibilidad con extensiones de escritorio.

[Registro de cambios completo](CHANGELOG.md)

## Funciones

| Función | Qué incluye |
| --- | --- |
| **Pestañas** | Vista en cuadrícula, compacta o lista; grupos; pestañas fijadas; aviso de duplicados; espacios de trabajo y favoritos con carpetas, importación y exportación (HTML y JSON). Las pestañas inactivas liberan memoria y se restauran al volver. |
| **PhantomShield** | Bloqueo de red y cosmético, limpieza de parámetros de rastreo, excepciones por sitio y clasificación con IA opcional. [Guía](docs/PHANTOMSHIELD.md) |
| **Privadas y Burner** | Perfiles aislados que no dejan historial ni miniaturas. Cada identidad Burner puede tener su propio proxy y correo temporal. [Guía](docs/PESTANAS-RED-BURNER.md) |
| **Control del sitio** | Zoom, modo oscuro, escudo y permisos (cámara, micrófono, ubicación y notificaciones) por sitio, desde el icono junto al dominio. |
| **Lectura** | Modo lectura con tipografía ajustable y lectura en voz alta, archivo sin conexión (hasta 50 artículos o 10 MB) y traducción reversible de la página. [Traducción](docs/TRADUCCION-EN-LINEA.md) |
| **Multimedia** | Reproductor Nexo HTML5 (modo cine con barra interactiva y saltos ±10 s), vídeo flotante (PiP), también desde el botón PiP del sitio, gestos y velocidad en pantalla completa, controles en la notificación y reproducción en segundo plano. |
| **Subtítulos en vivo** | Pistas del vídeo, texto del reproductor o transcripción del audio con tu clave de Deepgram, con traducción opcional. [Guía](docs/DIAGNOSTICO-SUBTITULOS.md) |
| **Nexo AI** | Conversaciones guardadas, resumen y preguntas sobre la página, agente multipaso que busca y actúa en sitios reales (como buscar y reproducir en YouTube) con confirmación en acciones sensibles, control de reproducción/volumen/tema y comparación de modelos. [Guía](docs/NEXO-AI-5.1.md) |
| **Apariencia** | Temas Obsidian, OLED, Paper o Sistema; acentos Monocromo, Cobalto Editorial, Bermellón y Salvia; barra Liquid Glass con tres intensidades. |

<p align="center">
  <img src="docs/capturas/v0.39.2-oled.png" alt="Ajustes de Nexo con el tema OLED" width="225" />
  &nbsp;&nbsp;
  <img src="docs/capturas/v0.39.2-paper.png" alt="Ajustes de Nexo con el tema Paper" width="225" />
</p>
<p align="center"><sub>Ajustes con los temas OLED y Paper.</sub></p>

### Inicio, Nexo AI y PhantomShield en desarrollo

<p align="center">
  <img src="docs/capturas/inicio.png" alt="Inicio con accesos a Nexo AI e Historial" width="190" />
  <img src="docs/capturas/nexo-ai-inicio.png" alt="Borradores de Nexo AI desde Inicio" width="190" />
  <img src="docs/capturas/nexo-ai-pagina.png" alt="Acciones de Nexo AI con una web abierta" width="190" />
  <img src="docs/capturas/phantomshield.png" alt="Resumen de PhantomShield con el desglose de bloqueos" width="190" />
</p>

Estas capturas de prueba usan datos simulados. Los cambios son posteriores a la versión 0.40.7.

- En **Inicio**, abre **Personalizar** para mostrar u ocultar los accesos a Nexo AI e Historial. Las pestañas privadas los ocultan siempre.
- En **Nexo AI**, elige una sugerencia para empezar un borrador desde Inicio. Con una web abierta, puedes resumirla, traducirla o explorar sus datos.
- En **PhantomShield**, revisa la actividad del sitio en **Resumen**, ajusta el nivel de protección en **Filtros** y comprueba los permisos del análisis opcional en **IA**.

## Primeros pasos

| Quiero… | Cómo |
| --- | --- |
| **Cambiar el aspecto** | **Ajustes › Apariencia** para el tema y el acento. En **Navegación › Intensidad del cristal** eliges **Sutil**, **Equilibrado** o **Máximo Cristal**. |
| **Saltar a una pestaña** | Escribe `@tabs android` en la barra de direcciones para buscar «android» entre tus pestañas y grupos. |
| **Buscar en lo mío** | `@history`, `@bookmarks`, `@settings` y `@actions` buscan en tu historial, favoritos, ajustes y acciones. Por ejemplo, `@settings tema`. Estas búsquedas no salen del teléfono. |
| **Leer sin conexión** | En un artículo, escribe `@actions lectura`, abre el modo lectura y pulsa **Guardar sin conexión**. Vuelve con `@actions sin conexion`. |
| **Ajustar un sitio** | Toca el icono junto al dominio para abrir **Control del sitio**. |
| **Activar subtítulos** | Reproduce un vídeo y toca **CC**. Para transcribir el audio, añade tu clave de Deepgram en **Ajustes**. |
| **Instalar una extensión** | Abre **Extensiones**, busca, por ejemplo, **uBlock Origin Lite** en Chrome Web Store y pulsa **Instalar en Nexo**. Revisa los permisos antes de activarla. |

## Extensiones

El **Extension Hub** instala desde **Chrome Web Store** y **Edge Add-ons**, archivos `.crx`, `.zip` y `.xpi`, y paquetes HTTPS directos. Antes de instalar o actualizar comprueba el manifiesto, la firma CRX3, que la clave del autor no haya cambiado y si la extensión pide permisos nuevos.

| Funciona | Limitado por el motor |
| --- | --- |
| Scripts y estilos en los sitios permitidos, ventanas de la extensión (popup y opciones), almacenamiento y reglas estáticas DNR (bloquear, permitir, pasar a HTTPS, redirigir y cambiar cabeceras de petición), como las de uBlock Origin Lite. | Service Workers MV3 persistentes, reglas DNR dinámicas y cambios en cabeceras de respuesta. |

[Compatibilidad detallada y API admitidas](docs/NEXO-EXTENSION-HUB.md)

## Privacidad y seguridad

- **Sin analítica.** Nexo no incluye SDK de analítica ni de informes de errores. Si la app se cierra, el informe se queda en el teléfono y tú decides si copiarlo.
- **Certificados.** Una conexión con un certificado no válido se cancela siempre, sin opción de continuar. En **Ajustes** puedes activar **Solo HTTPS**.
- **Pestañas privadas.** No guardan historial ni miniaturas, bloquean las capturas de pantalla y protegen su audio frente a la grabación de otras apps.
- **Claves de servicios.** Las claves de Deepgram, DeepL y los proveedores de IA se guardan cifradas con Android Keystore y nunca se entregan a páginas ni extensiones.
- **Actualizaciones verificadas.** Nexo solo instala un APK con la firma oficial del proyecto y el SHA-256 publicado.

## Problemas frecuentes

- **La página se queda en negro al volver a Nexo.** Recárgala. Si se repite, toca el texto de la versión al final de **Ajustes**, copia el diagnóstico y adjúntalo en un [issue](https://github.com/stivencop-lab/Nexo-Browser/issues).
- **Los subtítulos no aparecen.** Sin clave de Deepgram, Nexo solo muestra los vídeos con subtítulos propios. [Diagnóstico de subtítulos](docs/DIAGNOSTICO-SUBTITULOS.md)
- **Android no deja instalar encima.** El APK instalado tiene otra firma (por ejemplo, una compilación de desarrollo). Comprueba que descargaste la versión oficial.
- **Una extensión no responde tras reactivarla.** Recarga las páginas donde ya estaba abierta.

## Desarrollo

Nexo está escrito en Kotlin con vistas nativas de Android. Para compilarlo necesitas JDK 25 y el Android SDK 37.2:

```bash
git clone https://github.com/stivencop-lab/Nexo-Browser.git
cd Nexo-Browser
./gradlew :app:assembleDebug          # APK debug por arquitectura
./gradlew :app:testDebugUnitTest      # pruebas JVM
node --test app/src/test/js/*.test.cjs   # pruebas JavaScript
```

La [guía de desarrollo](docs/DESARROLLO.md) explica los requisitos, las pruebas, la estructura del código, las reglas de seguridad de la CI y cómo publicar una versión. El resto de guías están en el [índice de documentación](docs/README.md).

## Licencia

El código de Nexo Browser se publica bajo [Apache License 2.0](LICENSE). Cefrium (LGPL-3.0), Dark Reader, las fuentes y las demás dependencias conservan sus licencias. [Licencias y avisos de terceros](docs/LICENCIAS.md)
