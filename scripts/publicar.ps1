<#
Publica una versión nueva de Descargol en GitHub Releases (jtapiaa22/Descargol).
La app busca ahí las actualizaciones: toma la última release, compara el tag (vX.Y.Z) con
la versión instalada y descarga el .apk adjunto.

Pasos para sacar una versión:
  1. Subí versionCode y versionName en app/build.gradle.kts (ej. 2 y "1.0.1").
  2. Escribí las novedades en docs/novedades/v1.0.1.md (se muestran en la app).
  3. Commit + push de los cambios.
  4. .\scripts\publicar.ps1              (o -Simular para revisar sin publicar)

Necesita la variable de entorno GH_TOKEN_DESCARGOL (o GH_TOKEN): token fine-grained con acceso
al repo Descargol y permiso "Contents: Read and write". No hace falta GitHub CLI.
#>
param([switch]$Simular)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Repo = 'jtapiaa22/Descargol'
$NombreApk = 'Descargol.apk'   # nombre fijo: releases/latest/download/Descargol.apk siempre apunta a la última
$Raiz = Split-Path -Parent $PSScriptRoot

function Fallar($msg) { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

# --- versión desde build.gradle.kts
$gradle = Get-Content -Raw -Encoding UTF8 (Join-Path $Raiz 'app\build.gradle.kts')
$version = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$code = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
if ($version -notmatch '^\d+\.\d+\.\d+$') { Fallar "versionName inválido en app/build.gradle.kts: '$version'" }
$tag = "v$version"
Write-Host "Versión $version (versionCode $code)"

# --- notas
$notasPath = Join-Path $Raiz "docs\novedades\$tag.md"
if (-not (Test-Path $notasPath)) { Fallar "Faltan las novedades: creá docs\novedades\$tag.md" }
# ReadAllText y no Get-Content: en PowerShell 5.1 ConvertTo-Json serializa también las propiedades PS del string.
$notas = [IO.File]::ReadAllText($notasPath, [Text.Encoding]::UTF8).Trim()

# --- firma: nunca publicar con la clave de debug
if (-not (Test-Path (Join-Path $Raiz 'keystore.properties'))) {
    Fallar "No está keystore.properties: el APK saldría firmado con la clave de debug y no actualizaría."
}

# --- token
$token = $env:GH_TOKEN_DESCARGOL
if (-not $token) { $token = [Environment]::GetEnvironmentVariable('GH_TOKEN_DESCARGOL', 'User') }  # consola abierta antes de crear la variable
if (-not $token) { $token = $env:GH_TOKEN }
if (-not $token -and -not $Simular) { Fallar 'Falta la variable de entorno GH_TOKEN_DESCARGOL (o GH_TOKEN).' }
$headers = @{
    Accept                 = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
    'User-Agent'           = 'descargol-publicar'
}
if ($token) { $headers.Authorization = "Bearer $token" }

# --- ¿ya existe esa release?
try {
    Invoke-RestMethod -Headers $headers "https://api.github.com/repos/$Repo/releases/tags/$tag" | Out-Null
    Fallar "La release $tag ya existe. Subí versionName/versionCode antes de publicar."
} catch {
    if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -ne 404) { throw }
}

# --- compilar (Gradle 8.13 necesita JDK 17-21; el JDK de Android Studio puede ser más nuevo)
$javaOk = $false
if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    $ver = cmd /c "`"$env:JAVA_HOME\bin\java.exe`" -version 2>&1" | Out-String
    $javaOk = $ver -match 'version "(17|21)'
}
if (-not $javaOk) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
Write-Host 'Compilando APK release…'
Push-Location $Raiz
try { & .\gradlew.bat assembleRelease -q; if ($LASTEXITCODE -ne 0) { Fallar 'Falló la compilación' } }
finally { Pop-Location }
$apk = Join-Path $Raiz 'app\build\outputs\apk\release\app-release.apk'
$tam = [math]::Round((Get-Item $apk).Length / 1KB)
Write-Host "APK listo: $tam KB"

if ($Simular) {
    Write-Host "[Simulación] Se crearía la release $tag en $Repo con $NombreApk y estas notas:" -ForegroundColor Yellow
    Write-Host $notas
    exit 0
}

# --- crear release y subir el APK
$body = @{ tag_name = $tag; name = "Descargol $version"; body = $notas; draft = $false; prerelease = $false } | ConvertTo-Json
$rel = Invoke-RestMethod -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' `
    -Body ([Text.Encoding]::UTF8.GetBytes($body)) "https://api.github.com/repos/$Repo/releases"
Write-Host "Release creada: $($rel.html_url)"
$up = Invoke-RestMethod -Method Post -Headers $headers -ContentType 'application/vnd.android.package-archive' `
    -InFile $apk "https://uploads.github.com/repos/$Repo/releases/$($rel.id)/assets?name=$NombreApk"
Write-Host "APK subido: $($up.browser_download_url)" -ForegroundColor Green
Write-Host 'Listo. Las apps instaladas lo van a ofrecer al tocar "Actualizar" (o solas, en hasta 12 horas).'
