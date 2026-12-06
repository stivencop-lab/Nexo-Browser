# Documentación de Nexo Browser

Guías de uso, arquitectura y desarrollo. Para instalar Nexo, empieza por el [README del proyecto](../README.md). Para compilarlo, consulta la [guía de desarrollo](DESARROLLO.md).

## Funciones

| Guía | Contenido |
| --- | --- |
| [PhantomShield](PHANTOMSHIELD.md) | Bloqueo de anuncios y rastreadores, reglas cosméticas, excepciones por sitio y clasificación IA opcional. |
| [Grupos, red por pestaña y Burner](PESTANAS-RED-BURNER.md) | Grupos de pestañas, proxy por pestaña e identidades Burner con perfil y correo temporal propios. |
| [Nexo Extension Hub](NEXO-EXTENSION-HUB.md) | Instalación desde Chrome Web Store y Edge Add-ons, verificación CRX3, permisos y matriz de API compatibles. |
| [Nexo AI 5.1](NEXO-AI-5.1.md) | Conversaciones, agente de página, laboratorio de modelos y control del contexto que se envía. |
| [Memoria de IA local](IA-MEMORIA.md) | Qué recuerda la IA de PhantomShield y cómo borrarlo. |
| [Traducción en la página](TRADUCCION-EN-LINEA.md) | Traducción reversible de la página con Google, DeepL o IA. |
| [Subtítulos en vivo](DIAGNOSTICO-SUBTITULOS.md) | Pistas del vídeo, texto del reproductor, transcripción con Deepgram y diagnóstico. |
| [Audio y estabilidad en Android](ESTABILIDAD-Y-AUDIO-ANDROID.md) | Reproducción en segundo plano, PiP y captura de audio. |

## Instalación y datos

| Guía | Contenido |
| --- | --- |
| [Actualizaciones y firma](ACTUALIZACIONES-Y-FIRMA.md) | Cómo verifica Nexo cada actualización y cómo se firman los APK. |
| [Transferencia de perfil](TRANSFERENCIA-PERFIL.md) | Paso de datos desde el paquete anterior y copia cifrada. |
| [Licencias y avisos](LICENCIAS.md) | Licencias de Cefrium, Dark Reader, fuentes y demás dependencias. |

## Motor y desarrollo

| Guía | Contenido |
| --- | --- |
| [Guía de desarrollo](DESARROLLO.md) | Requisitos, compilación, pruebas, estructura del código y publicación. |
| [Compilar y probar con Cefrium](CEFrium-CI-SETUP.md) | Entorno local y CI del motor. |
| [Cefrium 0.23.0: migración](CEFRIUM-0.23-MIGRACION.md) | API nuevas que Nexo adopta, lo que aún no, límites y pruebas pendientes en dispositivo. |
| [Cefrium 0.22.0: migración y límites](CEFRIUM-0.22-MIGRACION-Y-LIMITES.md) | Migración anterior (issue #84) y límites de esa versión. |
| [Migración a Chromium nativo](CHROMIUM-NATIVE-MIGRATION.md) | Estado de la arquitectura sobre Cefrium. |
| [Nexo Toolkit: viabilidad y plan](NEXO-TOOLKIT-PLAN.md) | Análisis de las siete herramientas propuestas (Scanner, Link Intelligence, Upload Shield…), riesgos y orden de implementación. |

## Historial

Documentos de versiones y auditorías anteriores. Describen el estado del proyecto en su momento y pueden no reflejar el código actual.

- **Versiones:** [Registro de cambios](../CHANGELOG.md), [v0.29.0](VERSION-0.29.0.md), [v0.28.0](VERSION-0.28.0.md).
- **Auditorías:** [v0.39.2](AUDITORIA-0.39.2.md), [v0.37.9](AUDITORIA-0.37.9.md), [estabilidad y optimización V2](AUDITORIA-ESTABILIDAD-OPTIMIZACION-V2.md), [Kotlin y PhantomShield 0.30.2](AUDITORIA-BROWSER-SHIELD.md), [skills 0.30.1](AUDITORIA-SKILLS-2-3-4.md), [interfaz 0.30.0](AUDITORIA-UI-0.30.0.md).
- **Diseño:** [Nexo UI 7.0](NEXO-UI-7.0-LIQUID-CRAFT.md), [Flow 4.0](NEXO-FLOW-V4-IMPLEMENTATION.md), [Flow 3.0](NEXO-FLOW-V3-DESIGN.md), [propuestas V3](NEXO-V3-IMPROVEMENTS.md), [interfaz del prototipo](INTERFAZ-PROTOTIPO.md).
- **Identidad y motor:** [cambio de paquete en 0.25.0](IDENTIDAD-NEXO.md), [Fase 0 de Cefrium](CEFrium-PHASE-0.md), [build reproducible de Chromium](CHROMIUM-NATIVE-BUILD.md), [plan de trabajo Chromium](PLAN-TRABAJO-CHROMIUM.md), [plan WebView](MIGRACION-CHROMIUM-WEBVIEW.md), [plan de estabilidad](PLAN-ESTABILIDAD-ARQUITECTURA.md).
