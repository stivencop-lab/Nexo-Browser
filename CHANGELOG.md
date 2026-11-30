# Registro de cambios

Cambios visibles de cada versión de Nexo Browser. Los APK firmados y sus sumas SHA-256 están en [Releases](https://github.com/stivencop-lab/Nexo-Browser/releases).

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

[0.40.4]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.4
[0.40.3]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.3
[0.40.2]: https://github.com/stivencop-lab/Nexo-Browser/releases/tag/v0.40.2
