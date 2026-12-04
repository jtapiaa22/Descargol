# Descargol

App liviana (~150 KB) para Android y Android TV (7.0+) que descarga e instala apps con códigos de
[AFTVnews](https://go.aftvnews.com) (`aftv.news/<código>`) o con cualquier enlace. Pensada para TV Box
viejitos: sin librerías pesadas, manejable con el control remoto.

**Descargar:** [Descargol.apk (última versión)](https://github.com/jtapiaa22/Descargol/releases/latest/download/Descargol.apk)

## Funciones
- Teclado numérico en pantalla para el código (también acepta las teclas numéricas del control).
- Resuelve enlaces de Google Drive, Dropbox, GitHub, OneDrive y Mediafire a descarga directa.
- Si el enlace es una página, abre un navegador liviano que detecta los botones de descarga.
- Reintenta y continúa descargas cortadas; instala APKs al terminar.
- "Mis archivos" para reinstalar o borrar descargas.
- Botón **Actualizar**: busca versiones nuevas en las Releases de este repo.

## Compilar
Requiere JDK 17 o 21 (el JDK 25 de Android Studio no sirve con Gradle 8.13) y el SDK de Android.

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot"
.\gradlew.bat assembleRelease
```

La firma de release sale de `keystore.properties` + `jgx-release.jks` (no se suben al repo: guardalos aparte).

## Publicar una versión
1. Subir `versionCode` y `versionName` en `app/build.gradle.kts`.
2. Escribir las novedades en `docs/novedades/vX.Y.Z.md`.
3. Commit y push.
4. `.\scripts\publicar.ps1` (con `-Simular` para probar). Usa el token de la variable `GH_TOKEN_DESCARGOL` o `GH_TOKEN`.
