# Desarrollo de Descargol

App Android nativa en Kotlin. No usa AndroidX ni otras librerías: solo el framework, para que el APK pese poco.

- **SDK mínimo:** 24 (Android 7.0).
- **SDK de destino:** 35.
- **Identificador interno:** `com.jgx.downloader`. No hay que cambiarlo: si cambia, las instalaciones existentes no reciben las actualizaciones.

## Estructura

| Archivo | Qué hace |
|---|---|
| `MainActivity` | Pantalla principal: teclado del código, URL, recientes y botón Actualizar. |
| `DownloadActivity` | Resuelve el enlace, descarga con progreso y reintentos, y ofrece instalar. |
| `BrowserActivity` | Navegador (WebView) que detecta enlaces de descarga y bloquea publicidad básica. |
| `FilesActivity` | "Mis archivos": instalar, abrir o borrar descargas. |
| `Resolver` | Convierte un código de AFTVnews (go.aftvnews.com, con aftv.news de respaldo) al enlace real y reescribe enlaces de Drive, Dropbox, GitHub y OneDrive. |
| `Net` | HTTP sobre `HttpURLConnection` con redirecciones manuales. |
| `Fetcher` | Baja el archivo con hasta 4 conexiones a la vez, con reintentos y reanudación. Si falla, deja `<archivo>.part` y `<archivo>.part.info` (tramos que faltan) para continuar después. No depende de Android. |
| `Installer` | Instala con `PackageInstaller`. Si falla, usa el intent clásico mediante `ApkProvider`. |
| `Updater` | Busca la última Release de este repo. |
| `branding/` | `draw_icon.py` dibuja el ícono y `make_assets.py` genera los íconos y el banner de TV. |

## Compilar

Requisitos:
- **JDK 17 o 21.** Gradle 8.13 no funciona con JDK 25, que es el que trae Android Studio, así que hay que elegir otro JDK.
- **Android SDK con plataforma 35.** Su ubicación va en `local.properties`, en la línea `sdk.dir=...`.

```powershell
$env:JAVA_HOME = "<ruta al JDK 21>"
.\gradlew.bat assembleRelease
```

El APK queda en `app/build/outputs/apk/release/app-release.apk`.

## Firma

La versión release se firma con la clave que indica `keystore.properties`: archivo `.jks`, alias y contraseñas. Esos archivos están en `.gitignore` y **no se suben al repo**: guardá una copia de seguridad aparte.

Si se pierde la clave, no se pueden publicar actualizaciones, porque Android rechaza un APK firmado con otra clave. Si `keystore.properties` no existe, el build usa la clave de debug y `publicar.ps1` se niega a publicar.

## Publicar una versión

1. Subir `versionCode` (+1) y `versionName` en `app/build.gradle.kts`.
2. Escribir las novedades en `docs/novedades/vX.Y.Z.md`. Se muestran en la app antes de actualizar.
3. Hacer commit y push.
4. Ejecutar `.\scripts\publicar.ps1`. Con `-Simular`, revisa todo sin publicar.

El script compila, crea la Release `vX.Y.Z` y sube el archivo `Descargol.apk`. El nombre no cambia entre versiones, así que el enlace `releases/latest/download/Descargol.apk` siempre apunta a la última.

Necesita un token de GitHub en la variable `GH_TOKEN_DESCARGOL` (o `GH_TOKEN`). Tiene que ser fine-grained, con acceso a este repo y el permiso **Contents: Read and write**.

## Ícono

Para cambiar el diseño, editar `branding/draw_icon.py` y correr:

```powershell
python branding/make_assets.py
```
