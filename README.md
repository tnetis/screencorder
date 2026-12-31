# ScreenRecorder para Android

Grabadora de pantalla **100 % sin internet**: sin permisos de red, sin analítica,
sin cuentas y sin descargas en tiempo de ejecución. Todo se graba y se guarda
localmente en el dispositivo.

La interfaz de la app está **solo en inglés** (recursos y textos en código).

> Estado: **Fase 3** — grabación completa con pausa/reanudar, lista de
> grabaciones locales (reproducir, compartir, borrar) y ajustes persistentes.
> Compilación solo mediante GitHub Actions. Ver [AGENTS.md](AGENTS.md) para
> desarrollar y mantener el proyecto.

## Funciones

- Grabación de pantalla a **30 o 60 FPS** con **bitrate configurable** para
  grabar a buena calidad (presets y peso estimado en MB/min). El hardware se
  consulta antes de grabar y, si el teléfono no soporta 60 FPS o H.265, se
  degrada a 30 FPS / H.264.
- Resolución nativa o escalada (720p / 1080p / nativa) y códec H.264 o H.265
  según el soporte del hardware.
- Audio opcional, excluyente: **sin audio**, **solo audio del teléfono**
  (audio interno vía `AudioPlaybackCapture`, Android 10+; algunas apps
  bloquean la captura de su audio y se graban en silencio) o **solo micrófono**.
  La pista de audio se codifica en AAC y se sincroniza en el mismo MP4.
- Guardado local en `Movies/ScreenRecorder` con `MediaStore` (sin permisos
  amplios de almacenamiento; la entrada permanece oculta hasta que el archivo
  está completo) y notificación persistente con **Pausar/Reanudar** y **Detener**.
- **Acceso rápido** en el panel de ajustes rápidos (tile «Grabar pantalla») que abre la
  **cápsula flotante** (pequeña y arrastrable por toda la pantalla, con límites en los bordes).
  Al abrir la cápsula se pide una vez el consentimiento de captura (Android lo exige a toda app
  normal; la grabadora de Xiaomi lo evita por ser app de sistema) y la sesión se mantiene viva
  mientras la cápsula siga abierta, de modo que el círculo rojo solo lanza la cuenta atrás de
  3 s y empieza a grabar. Mientras graba, la cápsula muestra el botón de parar y un cronómetro
  como la de HyperOS; si el móvil permite excluir la ventana de la captura sigue visible sin
  La tuerca abre esta pantalla y la ✕ libera la sesión.
- **FPS reales:** el selector 30/60 FPS se aplica con `KEY_MAX_FPS_TO_ENCODER`, de modo que el
  encoder descarta los fotogramas sobrantes que entrega la pantalla (120 Hz en algunos móviles).
- **Pausa/reanudar** sin cortar el archivo: la imagen se congela en la pausa
  y el audio mantiene la sincronía al reanudar.
- **Lista de grabaciones** locales con duración y tamaño, para reproducirlas,
  compartirlas o borrarlas sin salir de la app.

- **Sigue grabando durante rotaciones, vídeo a pantalla completa o
  videollamadas**: el tamaño de salida se fija al empezar y el contenido rotado
  se adapta con barras negras (letterbox). Si una llamada corta el micrófono,
  el video continúa.

## Requisitos

| Elemento | Versión |
| --- | --- |
| Android mínimo | API 29 (Android 10) |
| compileSdk / targetSdk | 36 / 36 |
| JDK | 17 |
| Gradle / Android Gradle Plugin | 8.13 / 8.13.2 |
| Kotlin | 2.2.20 |

## Compilación (GitHub Actions)

La compilación oficial es remota: cada `push` a `main`, cada *pull request* y
cada tag `v*` ejecuta `.github/workflows/build.yml`, que:

1. Corre `./gradlew testDebugUnitTest lintDebug assembleDebug` y compila también
   el **release con R8** (`assembleRelease`, minificado, recursos reducidos y
   firmado con una keystore de CI cacheada en Actions; el artefacto es instalable).
2. Verifica que el `AndroidManifest.xml` fusionado y **ambos APK** (debug y
   release) no declaran `INTERNET`, `ACCESS_NETWORK_STATE` ni `ACCESS_WIFI_STATE`
   (falla el build si alguna dependencia los inyecta).
3. Sube el APK debug y el **release firmado** como artefactos (pestaña
   **Actions → artefactos**); el workflow verifica la firma con `apksigner`.
4. En tags `v*`, publica un GitHub Release con el APK. Mientras no se
   configure una keystore firmada, los APK de release van sin firmar; el
   artefacto debug es instalable tal cual.

### Compilar en local (opcional)

```bash
./gradlew assembleDebug
# APK en app/build/outputs/apk/debug/app-debug.apk
```

Necesitas JDK 17 y el Android SDK con la plataforma 36 instalados
(`local.properties` es local y está en `.gitignore`).

## Privacidad

- **Sin** `android.permission.INTERNET` ni `ACCESS_NETWORK_STATE`.
- Permisos mínimos: servicio en primer plano
  (`FOREGROUND_SERVICE_MEDIA_PROJECTION` / `..._MICROPHONE`), `RECORD_AUDIO`
  (solo si eliges grabar audio) y `POST_NOTIFICATIONS` (Android 13+).
- Las grabaciones quedan solo en tu dispositivo (`Movies/ScreenRecorder`).
  Nada se sube a ningún servidor.

## Licencia

MIT — ver [LICENSE](LICENSE).
