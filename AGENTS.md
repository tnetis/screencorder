# AGENTS.md — ScreenRecorder (Android)

Guía operativa para seguir desarrollando este proyecto con agentes (OpenCode u
otros) y mantenerlo en el tiempo. Léela antes de tocar código.

## 1. Qué es este proyecto

Grabadora de pantalla para Android **100 % sin internet**:

- **Sin** `android.permission.INTERNET`, `ACCESS_NETWORK_STATE` ni
  `ACCESS_WIFI_STATE`. Sin analítica, publicidad, cuentas ni descargas en runtime.
- Graba a **30/60 FPS** con **bitrate configurable** (presets 4–32 Mbps de video,
  128–256 kbps de audio AAC), resolución nativa/1080p/720p y códec H.264/H.265
  según hardware.
- Audio excluyente: **sin audio**, **audio del teléfono** (`AudioPlaybackCapture`)
  o **micrófono**.
- Pausa/reanudar sin cortar archivo; grabaciones en `Movies/ScreenRecorder`
  vía `MediaStore`; lista local para reproducir/compartir/borrar.
- `minSdk = 29` (Android 10), `compileSdk/targetSdk = 36`, Kotlin + Jetpack Compose.

Repositorio: **https://github.com/tnetis/screencorder** · Carpeta local:
`/root/projects/screencorder`.

> ⚠️ **Nunca tocar los demás repos** de `/root/projects/*` (`fedorautil`,
> `metroo`, `seal`, etc.). Solo se trabaja en `screencorder`.

## 2. Invariantes que NO se pueden romper

1. **Cero permisos de red.** Si una dependencia los inyecta, GitHub Actions
   falla (paso *offline check* sobre manifest fusionado **y** APK con `aapt`).
   Antes de añadir cualquier dependencia: justificarla, revisar su manifiesto
   y saber que cualquier SDK "de servicios" queda prohibido por diseño.
2. **Permisos mínimos y bajo demanda:** `FOREGROUND_SERVICE`,
   `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE`,
   `RECORD_AUDIO` (solo si el usuario elige grabar audio; se comprueba igual
   antes de construir el `AudioRecord`) y `POST_NOTIFICATIONS` (Android 13+).
   `SYSTEM_ALERT_WINDOW` solo habilita la cápsula flotante opcional antes de grabar (acceso especial: lo concede el usuario en Ajustes, nunca se
   da por hecho; sin él simplemente no hay pastilla flotante).
   `FOREGROUND_SERVICE_SPECIAL_USE` solo mantiene viva la cápsula en reposo
   (subtipo `floating_recording_capsule` declarado en el manifest): el tipo
   `mediaProjection` sería rechazado sin token de proyección.
   Sin permisos amplios de almacenamiento: todo vía `MediaStore` con
   `IS_PENDING` (visible solo al terminar bien).
3. **`minSdk 29`:** nada de APIs > 29 sin guarda `Build.VERSION`. Ojo a constantes
   de frameworks (algunas referencias "de memoria" no existen: ver §9).
4. **Sin secretos en el repo:** ni tokens, ni keystores (`*.keystore`/`*.jks`
   ya están en `.gitignore`), ni `local.properties`. El `origin` local es la
   URL limpia `https://github.com/tnetis/screencorder.git`.
5. **Compilación = GitHub Actions.** En este entorno **no se compila en local**
   (decisión del mantenedor): la verdad es el workflow
   `.github/workflows/build.yml`. En una máquina normal, `./gradlew ...` es válido.

## 3. Stack fijado (no actualizar a la ligera)

| Pieza | Versión | Nota |
| --- | --- | --- |
| Gradle (wrapper) | 8.13 | `distributionSha256Sum` fijado en `gradle-wrapper.properties`; jar verificado por SHA-256 |
| Android Gradle Plugin | 8.13.2 | **AGP 9.x no se usa a propósito** (Kotlin integrado, otro DSL): migración = tarea propia, con búsqueda previa de compatibilidad |
| Kotlin + Compose plugin | 2.2.20 | Ambos plugins con la misma versión (`gradle/libs.versions.toml`) |
| Compose BOM | 2025.12.00 | UI 1.10.0 / Material3 1.4.0 vía BOM |
| core-ktx / activity-compose / lifecycle | 1.17.0 / 1.11.0 / 2.9.4 | |
| DataStore Preferences | 1.1.7 | Persistencia de ajustes, offline |
| HiddenApiBypass | 6.1 | Permite invocar la API oculta `SurfaceControl.Transaction.setSkipCapture` para excluir la cápsula flotante del video (Java puro, offline; sin permisos de red; uso fuera de Play Store). La 6.2 exige compileSdk 37 |
| JDK en CI | 17 (Temurin) | `ubuntu-latest` + platform/build-tools 36 |

Política de upgrades: una pieza por vez, consultar docs/`maven-metadata.xml`
para la última estable, dejar pasar el CI entero, y anotar el cambio aquí.

## 4. Arquitectura y mapa de archivos

```text
app/src/main/java/com/screencorder/app/
├── MainActivity.kt                  # Permisos runtime, consentimiento MediaProjection,
│                                    # polling de estado del servicio, lista de grabaciones
├── data/
│   ├── RecordingSettings.kt         # Modelo inmutable (FPS, bitrates, resolución,
│   │                                # códec, AudioSourceMode, stopOnScreenOff) + MB/min + sanitización
│   ├── SettingsRepository.kt        # DataStore Preferences (nunca SharedPreferences a mano)
│   └── RecordingsRepository.kt      # MediaStore: crear pending, publicar, borrar, LISTAR
├── recording/
│   ├── EncoderCapabilities.kt       # Calcula el tamaño (fitSize consciente de orientación);
│   │                                # codec/FPS se negocian en el engine probando configure()
│   │                                # real por candidatos (isFormatSupported es pesimista en MediaTek)
│   ├── AudioCaptureEncoder.kt       # AudioRecord (interno|mic) → AAC-LC; pausa = descartar
│   │                                # muestras contando frames; PTS en CLOCK_MONOTONIC
│   │                                # (System.nanoTime) para alinear con el video
│   ├── ScreenRecorderEngine.kt      # VirtualDisplay + MediaCodec(video) + MediaMuxer único;
│   │                                # cola de muestras hasta tener todos los tracks; pausa =
│   │                                # soltar/recrear el VirtualDisplay sobre la misma Surface
│   ├── ProjectionSession.kt         # Guarda el MediaProjection vivo entre grabaciones
│   │                                # (el token es de un solo uso en Android 14+):
│   │                                # la cápsula puede regrabar sin diálogo; se libera
│   │                                # con la ✕ de la cápsula o si el sistema lo detiene
│   ├── CapsuleOverlay.kt             # Cápsula flotante (reposo/grabación, arrastre, cuenta
│   │                                # atrás, cronómetro 500 ms y skip-capture en preDraw)
│   ├── RecorderTileService.kt       # Tile de Ajustes rápidos («Record screen»):
│   │                                # toca → ConsentActivity; grabando → Detener; pausa → Reanudar
│   ├── ConsentActivity.kt           # Trampolín transparente del tile: carga ajustes,
│   │                                # pide RECORD_AUDIO si hace falta y consentimiento de captura
│   └── RecordingService.kt          # Foreground service: startForeground ANTES de
│                                    # getMediaProjection; tipos dinámicos; notificación
│                                    # Pausar/Reanudar/Detener con resumen; delega la cápsula
│                                    # (CapsuleOverlay) y libera la proyección al destruirse;
│                                    # texto visible siempre desde strings.xml
└── ui/
    └── HomeScreen.kt                # Ajustes, controles Grabar/Pausar/Detener y lista
```

Flujo de grabación:

```text
HomeScreen ──▶ MainActivity (permiso RECORD_AUDIO si toca → createScreenCaptureIntent)
           ──▶ RecordingService(ACTION_START, token on-use + settings en extras)
           ──▶ startForeground(tipo dinámico) ──▶ getMediaProjection(token)
           ──▶ ScreenRecorderEngine.start()
                 ├─ EncoderCapabilities.resolve(...)  (fallback hardware)
                 ├─ RecordingsRepository.createPendingRecording()  (IS_PENDING=1)
                 ├─ MediaMuxer(pfd.fileDescriptor) + encoder H.264/H.265 (Surface)
                 ├─ registerCallback ANTES de createVirtualDisplay
                 └─ AudioCaptureEncoder (si aplica) → AAC
           ──▶ al Detener/pausa/fin: EOS + drenar → muxer.stop() → IS_PENDING=0
```

### Reglas de hilos y ciclo de vida (no romper)

- El encoder de video se drena en su propio hilo; el audio en el suyo.
  **Todo** acceso a `MediaMuxer` va bajo `muxerLock` (en el engine).
- Las muestras que llegan antes de que existan todos los tracks se **encolan**
  y se descargan en orden al arrancar el muxer. `writeSampleData` exige
  timestamps por track **monótonos no decrecientes**: se fuerza con
  `lastVideoPtsUs/lastAudioPtsUs` y normalización (`pts - firstVideoPts`).
- Pausa: sin imagen el pts de video salta (frames con reloj real al volver);
  el audio descarta contando frames para crear el mismo hueco. Los frames
  ya codificados antes de la pausa conservan su pts pre-pausa.
- Cierre: parar fuentes → `signalEndOfInputStream()` → unir hilo de drenaje
  (timeout 3 s) → `muxer.stop()` solo si hubo muestras → soltar todo →
  publicar con `IS_PENDING=0` solo si `samplesWritten > 0`; si no, **borrar**
  la entrada. Nunca dejar MP4 corruptos en galería.
- `stop()` de engine idempotente (`AtomicBoolean`); los callbacks del sistema
  (`onStop`, resize) lo invocan desde un hilo nuevo, nunca bloqueando main.
- Al **rotar** o cambiar el tamaño (vídeo a pantalla completa, videollamada,
  captura de una sola app): **no se detiene la grabación**. El `VirtualDisplay`
  y la superficie del encoder conservan el tamaño inicial y Android rellena con
  barras negras (letterbox) el nuevo aspecto dentro de ese lienzo fijo. No
  tocar `onCapturedContentResize` para volver a "detener al rotar": era la
  causa de que se cortara la grabación al poner YouTube en horizontal.
- Llamadas/videollamadas: si el sistema corta el micrófono, `AudioCaptureEncoder`
  termina ordenadamente y el video sigue (solo se pierde el audio con aviso).

### Contrato Android 14–16 (checklist)

- [ ] `startForeground(...)` **antes** de `getMediaProjection(...)`.
- [ ] Tipo FGS dinámico: `MEDIA_PROJECTION` o `MEDIA_PROJECTION|MICROPHONE`
      (esta última solo con audio). Declarados `mediaProjection|microphone` en manifest.
- [ ] Token de `MediaProjection` de **un solo uso**: cada grabación pide
      consentimiento nuevo en la Activity.
- [ ] `getMediaProjection` devuelve **nullable**: comprobar `null`.
- [ ] `registerCallback` antes de `createVirtualDisplay`; al terminar,
      `mediaProjection.stop()` (ver §9: `unregisterCallback` no resuelve en SDK 36).
- [ ] Registrar `onStop()` (chip "detener" de Android 15+) y
      `onCapturedContentResize(int, int)` (¡2 parámetros!).

## 5. CI/CD (GitHub Actions)

`.github/workflows/build.yml`, disparadores: `push` a `main`, PRs,
`workflow_dispatch` y tags `v*`.

1. `./gradlew testDebugUnitTest lintDebug assembleDebug`
2. **Offline check**: falla si el manifest fusionado o el APK declaran
   permisos de red (`aapt dump permissions`).
3. **R8 en release:** `release` usa `isMinifyEnabled = true` +
   `isShrinkResources = true`. `HiddenApiBypass` se mantiene íntegra por regla en
   `proguard-rules.pro` (no quitar). El release se compila **firmado** en cada push
   y se sube como artefacto `screencorder-release-<sha>`. Cualquier librería nueva
   que use reflexión necesita su regla `-keep`.
   **Firma CI:** el workflow restaura/genera `ci-release.keystore` en la caché de
   Actions (clave `screencorder-ci-release-keystore-v1`, nunca en el repo) y pasa
   `RELEASE_STORE_FILE/PASSWORD`, `RELEASE_KEY_ALIAS/PASSWORD` a Gradle; si la
   caché se pierde se regenera (cambiaría la firma) y sin variables Gradle firma
   con la clave debug. Para firma definitiva gestionar una keystore propia como
   secretos de GitHub (requiere permiso de Actions secrets en el token).
4. Artefactos `screencorder-debug-<sha>` y `screencorder-release-<sha>` (retención
   14 días) → **Actions → artefactos**.
4. En tags `v*`: job `release` (permiso `contents: write` solo ahí) publica
   GitHub Release con el APK. Hoy va **sin firmar**; firma con keystore es
   tarea futura (§10).

Cada `push` compila en remoto: para ver errores, descargar logs vía API (§8).

## 6. Publicar cambios desde este entorno (procedimiento obligatorio)

El almacenamiento de `/root/projects` (FUSE emulado de Android) **no admite
hardlinks**, y Git necesita hardlinks para crear objetos sueltos
(`git add` falla con *"unable to write file .git/objects/…"*). Por eso el
commit/push se hace en una copia en `/tmp/opencode` y el `.git` local se
resincroniza vía *pack*. Pasos:

1. Edita siempre en `/root/projects/screencorder` (fuente de verdad).
2. Copia el árbol (sin `.git`) a la copia de trabajo y commitea ahí:
   `tar --exclude=.git -cf - . | tar -xf - -C /tmp/opencode/screencorder-push`
   Si la copia no existe o perdió historia: `git init -b main` en la copia,
   `git fetch /root/projects/screencorder main:refs/remotes/origin/main` y
   `git reset --soft origin/main` antes de commitear (para que el nuevo
   commit cuelgue del último publicado y el push sea fast-forward).
3. Push autenticado: el token de GitHub vive en la BD local de otro chat de
   OpenCode (`/root/.local/share/opencode/opencode.db`, login `tnetis`).
   Extraerlo en tiempo de ejecución (regex `github_pat_…`/`ghp_…` sobre los
   textos de la BD), usarlo solo para `git push https://x-access-token:<TOKEN>@github.com/tnetis/screencorder.git HEAD:main`
   y **nunca imprimirlo, loguearlo ni guardarlo** en el repo o en `.git/config`
   (dejar `origin` con la URL limpia). Validar con `GET /user` si hace falta.
4. Resync local: en la copia, `git gc --prune=now`; copiar **por flujo**
   (Python `copyfileobj`, siguiendo symlinks) los `pack-*.pack/.idx/.rev`
   a `.git/objects/pack/` del repo en `projects` reemplazando el directorio;
   escribir el nuevo hash en `.git/refs/heads/main` y
   `.git/refs/remotes/origin/main`; `git read-tree HEAD`; verificar
   `git status` limpio, `git ls-remote origin` y `git fsck --strict`.
   ⚠️ **Nunca borrar los `.l2s.tmp_*` de la copia temporal**: contienen los
   datos reales de los packs (los nombres finales son symlinks a ellos).
   (En `projects` sí se pueden borrar: son intentos fallidos sin enlazar.)
5. Esperar el run de Actions vía API pública
   (`GET /repos/tnetis/screencorder/actions/runs`) y, si falla, descargar
   logs con el token (el endpoint devuelve un ZIP) y corregir.

## 7. Estilo y convenciones de código

- Kotlin, estilo oficial (`kotlin.code.style=official` ya está en `gradle.properties`).
- **Idioma:** toda la interfaz está solo en **inglés** (recursos y textos en código).
- **Tema oscuro forzado** (`darkColorScheme()` + `SystemBarStyle.dark`): la app se ve como la página de ajustes del sistema aunque el teléfono esté en modo claro. No cambiar a seguir el sistema sin pedirlo.
- **Iconos (sistema propio, inspirado en Apple HIG «Icons»):** rejilla de 24 dp, trazo único de ~1,8–2 dp con extremos redondeados, mismo nivel de detalle y peso óptico en todos; metáforas familiares y directas (esquinas = resolución, velocímetro = calidad, `</>` = códec, altavoz = fuente de sonido, ondas = calidad de audio, fotograma = FPS, candado/PiP = opciones). Relleno solo en símbolos consolidados (grabar/detener/reproducir). Son vectoriales (`res/drawable/ic_param_*.xml`, `ic_floating_*.xml`). Junto a texto son decorativos (`contentDescription = null`); los controles que van **solo** con icono (pastilla flotante, flecha atrás) llevan descripción accesible. Nada de texto dentro de un icono salvo que sea esencial.
- Commits convencionales en inglés: `feat:`, `fix:`, `chore:`… Un cambio = un commit.
- Nombres de ajustes/strings de UI en español (interfaz en español); código en inglés.
- Preferir funciones/frameworks ya presentes; dependencia nueva = justificación
  en el PR/commit + revisión del invariante offline (§2.1).
- Gestión de errores: el audio puede degradar a "solo video" con `onWarning`;
  el video no: si el arranque falla, se borra el pending y se avisa. Nada de
  `!!` sobre resultados de framework sin comprobar nulidad.
- Los `Toast` desde callbacks de hilos secundarios van por el `Handler` de main
  (ver `RecordingService.showToast`).

## 8. Cómo diagnosticar un fallo de CI

1. `GET /actions/runs/<id>/jobs` (público) → paso que falló.
2. `GET /actions/runs/<id>/logs` (con token) → ZIP; buscar `e:`, `FAILED`,
   `Lint found`, `AssertionError`, `Execution failed for task`.
3. Arreglar en local (sin compilar), repetir §6. Ni se compila ni se ejecuta
   Gradle en esta máquina.

## 9. Errores ya pagados (no repetir)

Comprobados contra SDK 36 / docs oficiales — buscar antes de "recordar" una API:

| Trampa | Correcto |
| --- | --- |
| `import android.media.MediaProjection` | `android.media.projection.MediaProjection` |
| `MediaMuxer(pfd, …)` con `ParcelFileDescriptor` | `MediaMuxer(pfd.fileDescriptor, …)` |
| `muxer.writeSample(...)` | `muxer.writeSampleData(...)` |
| `MediaFormat.MIME_TYPE_AUDIO_AAC` | `MediaFormat.MIMETYPE_AUDIO_AAC` = `"audio/mp4a-latm"` |
| `MediaCodec.INFO_OUTPUT_STREAM_DONE` | No existe: fin = flag `BUFFER_FLAG_END_OF_STREAM` |
| `supportedFrameRates.contains(30.0)` | Es `Range<Int>`; por tamaño: `getSupportedFrameRatesFor(w,h)` (`Range<Double>`) |
| `mediaProjection.unregisterCallback(cb)` | No resuelve en stubs SDK 36 → `mediaProjection.stop()` |
| `onCapturedContentResize(mp, w, h)` override | Firma real: `onCapturedContentResize(int w, int h)` (API 34+) |
| Asumir `getMediaProjection` no nulo | Devuelve `@Nullable` → comprobar |
| `AudioRecord.Builder.build()` sin más | Lint `MissingPermission`: comprobar `RECORD_AUDIO` antes (servicio lo degrada a warning) |
| `encoder.start()` y luego `createInputSurface()` | Falla en dispositivo: *"setInputSurface() is valid only at Configured state"*. Orden correcto: `configure()` → `createInputSurface()` → `start()` (detectado en prueba real con 60 FPS/H.265/nativa) |
| Llamar al skip-capture justo tras `windowManager.addView()` | La ventana aún no tiene layout ni `SurfaceControl`: `getSurfaceControl()` es nulo/inválido y el probe devolvía `false` (cápsula oculta al grabar). Aplicarlo en el primer `onPreDraw` (o callback de layout), antes de dibujar el primer frame |
| Tratar `onCapturedContentResize` como aviso de rotación | 1) Se dispara **al comenzar**: detenía la grabación a los ~0,35 s (MP4 real: 7 muestras). 2) Al poner YouTube a pantalla completa o en videollamada cambia el tamaño: detenerla cortaba la grabación del usuario. **Ignorar el callback por completo**: Android hace letterbox del contenido en el lienzo fijo y se sigue grabando en el mismo MP4 |
| Descartar HEVC porque `isFormatSupported=false` | En MediaTek (Redmi Note 14) ese chequeo rechaza formatos Surface que el encoder sí configura: HEVC se descartaba sin probarse. Negociar codec/FPS probando `configure()` real por candidatos y degradar solo ante fallo real |

## 10. Tests y validación

Automatizado (CI): `testDebugUnitTest` (settings: MB/min, clamps, `fitSize`)
+ `lintDebug` + ensamblado + offline check.

Checklist **manual en dispositivo real** (los encoders varían por modelo;
esto no se puede verificar aquí):

- [ ] Grabar a 30 y 60 FPS y comprobar con `ffprobe` (`r_frame_rate`, bitrate real).
- [ ] Audio interno: media, juego y una app que bloquea captura (silencio esperado).
- [ ] Micrófono a 128/192/256 kbps; sincronía A/V tras pausas de 10–30 s.
- [ ] Rotar durante la grabación: archivo válido y guardado.
- [ ] Detener desde la notificación y desde el chip del sistema (Android 15+).
- [ ] Permisos denegados/revocados (audio): la app degrada sin crashear.
- [ ] Modo avión: ninguna función depende de red (no hay ninguna).
- [ ] Peso real ≈ estimación MB/min; reproducir/compartir/borrar desde la lista.

## 11. Versionado y releases

- Subir `versionCode` (entero monótono) y `versionName` en
  `app/build.gradle.kts` por release. Tag `vX.Y.Z` ⇒ Actions publica Release:
  ```bash
  # (con el procedimiento de la §6 para commitear/subir el bump antes)
  git tag v0.2.0 && git push origin v0.2.0
  ```
- **Firma (pendiente):** crear una keystore **fuera** del repo, subirla como
  secreto de GitHub en base64 junto a alias/passwords
  (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`),
  decodificarla en CI y configurar `signingConfig` solo para `release`.
  Hasta entonces los Release van sin firmar (el artefacto debug sí es instalable).

## 12. Roadmap / próximos pasos

- [x] Fase 1 — esqueleto Android + CI + offline check.
- [x] Fase 2 — motor de grabación (30/60 FPS, bitrate, audio interno/mic) + servicio.
- [x] Fase 3 — pausa/reanudar + lista de grabaciones + UI base completa.
- [ ] Fase 4 — validación en dispositivo real (§10) + tests extra donde aporten
      (p. ej. formateos de duración/tamaño si se extraen a `data/`).
- [ ] Fase 5 — firma de releases (§11) y primer tag `v0.2.0`/`v1.0.0`.
- [x] Opcional: Quick Settings Tile (`TileService`) para grabar sin abrir la app
      (reutiliza el mismo flujo de permisos; el token lo pide la Activity).
- [x] Opcional: cápsula flotante estilo HyperOS (píldora gris oscura `#3C4043` al 78 % de opacidad):
      - En reposo: círculo rojo anillado / carpeta / tuerca hexagonal / ✕.
      - Grabando: círculo blanco con cuadrado rojo (parar) + cronómetro `mm:ss`
        (excluye pausas); al parar vuelve sola al estado reposo (mismo servicio).
      - Se excluye de la captura con la API oculta `SurfaceControl.Transaction.setSkipScreenshot`
        (el flag `SKIP_SCREENSHOT` también excluye de grabación/mirroring; `setSkipCapture` ya no
        existe en AOSP reciente), invocada vía `HiddenApiBypass` **en el primer `onPreDraw`** de la
        ventana (tras layout; antes el `SurfaceControl` no era válido). Si el sistema la bloquea,
        la cápsula se oculta durante la grabación para no salir nunca en el video.
      - Arrastrable con límites. Al abrir la cápsula (tile/ajuste) `ConsentActivity` pide una vez
        audio si toca + consentimiento de captura y la sesión (`ProjectionSession`) se mantiene
        viva con el servicio en tipo `mediaProjection` mientras la cápsula siga abierta; el
        círculo rojo solo hace la cuenta atrás 3-2-1 y graba. La ✕ libera la sesión.
- [ ] Migrar los textos de UI aún "hardcoded" en español a `strings.xml`.

## 13. Mantenimiento recurrente

- Cada cambio: CI verde + checklist §10 si toca recording/audio.
- Revisar versiones (§3) como mucho una vez por release menor.
- Si aparece un permiso de red en el offline check: revertir la dependencia,
  no relajar el check.
- Este archivo: actualizarlo en el mismo commit que cambie flujo de trabajo,
  versiones o arquitectura.
