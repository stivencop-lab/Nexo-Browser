# Traducción dentro de la página

> **Estado actual (Chromium/Cefrium, v0.40.5+):** Desde la migración a Chromium embebido (Cefrium), la traducción completa de páginas la implementa `TranslatorManager.kt` + `PageLanguageDetector.kt` + `app/src/main/assets/nexo/page-translator.js`. Al cargar una página en otro idioma (solo pestañas normales y conexión directa; nunca en privadas, Burner ni proxy/Tor), Nexo detecta el idioma en el dispositivo sin red y muestra una píldora flotante **Liquid Glass** en la parte superior con traducción en un toque, botón «Original», cambio de idioma destino (37 idiomas), selector de motor (Google, DeepL o Nexo AI) y reglas por sitio/idioma («Traducir siempre» / «Nunca traducir»). La extracción prioriza primero los bloques visibles en pantalla y excluye scripts, código, formularios y `.notranslate`, con restauración instantánea sin recargar.
>
> El texto siguiente se conserva únicamente como referencia histórica de la implementación original en 0.18.0 sobre GeckoView.

## Referencia histórica (0.18.0 — GeckoView)

El menú Traducir usa `TranslationsController.SessionTranslation` de GeckoView 159.
No navega a Google Translate ni crea otra pestaña. El motor modifica el documento
actual y permite restaurar el original al pulsar Traducir de nuevo. Los idiomas
ofrecidos son los que comunica Gecko; la detección regional se cruza con esa lista.

Antes de comenzar se confirma que Gecko puede descargar y almacenar los modelos
de idiomas desde Mozilla. El texto se procesa en el dispositivo. La traducción
puede requerir memoria, espacio y conexión para la primera descarga. El soporte
se comprueba con `isTranslationsEngineSupported`; no se simula éxito si no existe.

El selector consulta el tamaño real de descarga para el par de idiomas elegido.
Una respuesta antigua se descarta si cambia la selección, la página o la sesión;
si Gecko no comunica el tamaño se muestra como no disponible. La casilla de
descargas permite usar únicamente modelos ya guardados. El último idioma de
destino se conserva aunque no figure en la lista abreviada de Ajustes.

Durante una traducción puede solicitarse cancelar y restaurar el original desde
el mismo control. No se reemplaza la URL ni se provoca una recarga de la página.

Una navegación nueva, el cierre de pestaña o un cambio de sesión invalida la
solicitud pendiente: el diálogo no actúa sobre otra página. El texto traducido y
el estado transitorio no se guardan en el historial ni en TabStore.

La apertura de Google Translate en otra pestaña de 0.15.3 fue sustituida. Los
ajustes de idioma existentes se reutilizan cuando Gecko admite ese idioma.

Validación: compilación contra el SDK real, pruebas de selección regional de
idioma, y comprobaciones de que la ruta de traducción no llama a createTab ni
loadUri. Pendiente ejecutar descarga, traducción, restauración y navegación
simultánea en dispositivos GeckoView compatibles. No se afirma que esa prueba
física haya sido ejecutada en el entorno en la nube.
