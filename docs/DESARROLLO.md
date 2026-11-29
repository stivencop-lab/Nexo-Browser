# Guía de desarrollo

Cómo compilar, probar y publicar Nexo Browser. Para el detalle del motor y de la CI, consulta [Compilar y probar con Cefrium](CEFrium-CI-SETUP.md).

## Requisitos

| Herramienta | Versión |
| --- | --- |
| JDK | **25** (Temurin). El SDK de Cefrium 0.22.0 está compilado para Java 25. |
| Android SDK | `platforms;android-37.2`, `build-tools;37.0.0` y `platform-tools`. |
| Gradle | Wrapper **9.9.2** con AGP 9.5.3 y Kotlin 2.4.10 (incluido en el repositorio). |
| Node.js | **20** o posterior para las regresiones JavaScript. |
| Dispositivo | Android 10 (API 29) o posterior, ARM64 o ARM32. Cefrium no publica motor x86. |

La app apunta a Android 15 (API 35). La compilación y las pruebas funcionan sin claves de proveedores; Deepgram, DeepL y los proveedores de IA se configuran en Ajustes del dispositivo.

## Compilar e instalar

```bash
git clone https://github.com/stivencop-lab/Nexo-Browser.git
cd Nexo-Browser
sdkmanager "platforms;android-37.2" "build-tools;37.0.0" "platform-tools"
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

Gradle genera un APK por ABI en `app/build/outputs/apk/`. Comprueba la del dispositivo con `adb shell getprop ro.product.cpu.abilist`. La variante debug se firma con el certificado de depuración de Gradle, así que no actualiza una instalación de la release oficial.

## Pruebas

```bash
# Lo mismo que la CI: pruebas JVM, APK y lint de ambas variantes
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest \
  :app:assembleDebug :app:assembleRelease :app:lintDebug :app:lintRelease

# Regresiones de la interfaz nativa con Robolectric (genera capturas)
./gradlew :app:testDebugUnitTest -PnexoScreenshots \
  --tests '*UiThemeRegressionTest' --tests '*SkillPracticeRegressionTest' \
  --tests '*NexoFlowV4RegressionTest' --tests '*ScreenshotTest'

# Regresiones JavaScript (scripts inyectados, PhantomShield, lector, IA)
node --test app/src/test/js/*.test.cjs

# Prototipo independiente de Cefrium
(cd cefrium-prototype && ./gradlew :app:assembleDebug :app:lintDebug)
```

### Pruebas de la interfaz web de PhantomShield

Instala Playwright solo en local con `npm install --no-save --no-package-lock playwright` y sirve las páginas de la extensión desde la raíz del repositorio:

```bash
python3 -m http.server 8780 --bind 127.0.0.1 \
  --directory app/src/main/assets/extensions/phantomshield
```

En otra terminal ejecuta `node tools/check_ai_dom.cjs` y `node tools/check_ai_ui.cjs`. Las capturas se guardan en `app/build/reports/browser/`.

### Prototipo de Cefrium

`cefrium-prototype/` prueba la API pública de Cefrium con dos orígenes locales: navegación, puente, cookies y el interceptor. Instala su APK debug, abre `com.nexo.cefriumprototype/.MainActivity` y sigue `adb logcat -s NexoCefrium CefriumBrowser`. Repite con `--ez incognito true` para el perfil privado. El botón **Micrófono** comprueba la decisión de Chromium tras el permiso de Android.

## Variables y propiedades

| Variable o propiedad | Uso |
| --- | --- |
| `JAVA_HOME` | JDK 25 que ejecuta Gradle. |
| `ANDROID_HOME` o `sdk.dir` en `local.properties` | Ruta del Android SDK. |
| `-PnexoScreenshots` y `-PnexoShotsDir=/ruta` | Activan las pruebas de interfaz nativa y eligen dónde guardar las capturas. |
| `-ProbolectricDir=/ruta` | Usa dependencias de Robolectric locales, sin red. |
| `-PnexoTransition` | Genera la variante que traspasa datos desde el paquete anterior `com.ejemplo.navegador`. |
| `NEXO_CHROMIUM` | Chromium para `tools/check_ai_*.cjs` (por defecto `/usr/bin/chromium`). |
| `NEXO_TEST_ORIGIN` | Servidor de `tools/check_ai_ui.cjs` (por defecto `http://127.0.0.1:8780`). |

## Estructura

| Ruta | Contenido |
| --- | --- |
| `app/src/main/java/com/nexo/browser/` | App Android: interfaz, pestañas, almacenes locales y servicios. |
| `…/engine/cefrium/` | Integración con Cefrium: sesiones, superficie, reanudación y descargas. |
| `…/shield/`, `…/extensions/`, `…/ai/`, `…/reader/`, `…/workspace/` | PhantomShield, extensiones NXR, Nexo AI, lector y favoritos. |
| `app/src/main/assets/nexo/` | Scripts que se ejecutan en las páginas (puente, modo oscuro, lector, traductor). |
| `app/src/main/assets/extensions/phantomshield/` | Reglas, scripts y páginas de PhantomShield. |
| `app/src/test/` y `app/src/screenshotTest/` | Pruebas JVM y Node, y regresiones de interfaz con Robolectric. |
| `cefrium-prototype/` | App de prueba de la API pública de Cefrium. |
| `tools/`, `config/`, `gradle/`, `.github/workflows/` | Verificadores, huella de firma, wrapper y CI. |

### Componentes principales

| Componente | Entrada en el código |
| --- | --- |
| Interfaz y Liquid Glass | `MainActivity`, `activity_main.xml`, `NexoTokens`, `NexoGlass`, `NexoGlassBackdrop` |
| Motor y ciclo de vida | `CefriumEngineSession`, `CefResumeBridge`, `SpareRendererPool`, `EngineDiagnostics` |
| Pestañas | `TabManager`, `TabFreezeManager`, `TabPreviewStore`, `TabSwitcher` |
| Descargas e historial | `DownloadStore`, `HistoryStore`, `workspace/BookmarkStore` |
| Privacidad y extensiones | `shield/PhantomShield`, `extensions/nxr/`, `Crx3Parser`, `DnrBridge` |
| Puente con las páginas | `PageBridge`, `PageChannel`, `assets/nexo/` |
| Red propia de Nexo | `NexoHttp` (base común de los clientes OkHttp) |

## Reglas de seguridad del código

La CI rechaza el código que no cumple estas reglas:

- Solo la API pública `com.cefrium.*`: nada de `org.chromium.*`, `org.jni_zero.*` ni `GEN_JNI`.
- Ningún `addJavascriptInterface` ni `loadUrl("javascript:…")`: el puente usa `cefriumQuery` con control de origen.
- Los errores de certificado se cancelan siempre (sin `.proceed()`) y la depuración remota queda desactivada.

Las claves de los proveedores se guardan cifradas con Android Keystore. Historial, miniaturas y espacios de trabajo excluyen las pestañas privadas.

## Publicar una versión

1. Sube `versionCode` y `versionName` en `app/build.gradle.kts`.
2. Añade la versión a [`CHANGELOG.md`](../CHANGELOG.md) y actualiza **Novedades** y los enlaces de descarga del [README](../README.md).
3. Integra los cambios en `main`.
4. Ejecuta el workflow **Nexo Secure CI and Release** con `mode: release` sobre `main`, o sube un tag `v<versión>` que apunte a un commit de `main`.

El workflow compila desde el código versionado sin acceso a secretos y verifica la reflexión de R8 y la identidad del paquete. Solo después firma los APK con la clave del proyecto (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` y `ANDROID_KEY_PASSWORD`), comprueba el certificado y publica los APK con `SHA256SUMS.txt`. Nunca sustituye los archivos de una release existente: para corregir una publicación hay que subir la versión. [Actualizaciones y firma](ACTUALIZACIONES-Y-FIRMA.md)

## Solución de problemas

- **Gradle no encuentra el SDK o el JDK.** Revisa `./gradlew --version`, `JAVA_HOME` y que `android-37.2` esté instalado.
- **Gradle rechaza una huella de Cefrium.** Las dependencias `com.cefrium` se verifican con [`gradle/verification-metadata.xml`](../gradle/verification-metadata.xml) y [`gradle/cefrium-0.22.0.sha256`](../gradle/cefrium-0.22.0.sha256). Comprueba el repositorio Maven y la versión resuelta.
- **Página en negro o corte al volver de segundo plano.** Captura `adb logcat -s NexoEngine NexoResumeBridge CefriumBrowser chromium AndroidRuntime` y abre el diagnóstico del motor tocando el texto de la versión al final de **Ajustes**.
- **Una extensión reactivada no responde.** Recarga las páginas donde ya se habían ejecutado sus scripts: NXR retira sus estilos y revoca el puente al desactivarla.
