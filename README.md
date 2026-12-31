# ScreenRecorder para Android

Grabadora de pantalla **100 % sin internet**: sin permisos de red, sin analítica,
sin cuentas y sin descargas en tiempo de ejecución. Todo se graba y se guarda
localmente en el dispositivo.

> Estado: **Fase 1** — esqueleto del proyecto Android + CI en GitHub Actions.
> La grabación real (motor `MediaProjection`/`MediaCodec`, ajustes de FPS/bitrate
> y audio) se implementa en las fases siguientes.

## Funciones previstas

- Grabación de pantalla a **30 o 60 FPS** con **bitrate configurable** para
  grabar a buena calidad (presets y peso estimado en MB/min).
- Resolución nativa o escalada (720p / 1080p / nativa) y códec H.264 o H.265
  según el soporte del hardware.
- Audio opcional, excluyente: **sin audio**, **solo audio del teléfono**
  (audio interno vía `AudioPlaybackCapture`, Android 10+) o **solo micrófono**.
- Guardado local en `Movies/ScreenRecorder` con `MediaStore` (sin permisos
  amplios de almacenamiento) y notificación persistente para pausar/detener.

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

1. Corre `./gradlew testDebugUnitTest lintDebug assembleDebug`.
2. Verifica que el `AndroidManifest.xml` fusionado y el APK **no** declaran
   `INTERNET`, `ACCESS_NETWORK_STATE` ni `ACCESS_WIFI_STATE` (falla el build
   si alguna dependencia los inyecta).
3. Sube el APK debug como artefacto (pestaña **Actions → artefactos**) para
   descargarlo e instalarlo directamente.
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
