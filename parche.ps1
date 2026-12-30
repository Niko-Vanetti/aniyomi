# Uso: .\parche.ps1 134 para compilar. Agrega -Publicar para crear la release en GitHub.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateRange(134, 2100000000)][int]$Codigo,
    [switch]$Publicar
)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $repo = 'Niko-Vanetti/aniyomi'
    $tag = "patch-$Codigo"
    if ($Publicar) {
        $pendientes = git status --porcelain --untracked-files=no
        if ($LASTEXITCODE -or $pendientes) { throw 'Guarda tus cambios en un commit antes de publicar.' }
        $commit = git rev-parse HEAD
        if ($LASTEXITCODE) { throw 'Falta el commit local.' }
        $anterior = gh release list --repo $repo --limit 100 --json tagName --jq '.[].tagName'
        if ($LASTEXITCODE) { throw 'No se pudo comprobar el historial de parches en GitHub.' }
        foreach ($nombre in $anterior) {
            if ($nombre -match '^patch-(\d+)$' -and [long]$Matches[1] -ge $Codigo) {
                throw "Elige un código superior a $nombre."
            }
        }
    }

    $sdk = $env:ANDROID_HOME
    if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (!$sdk) { $sdk = "$env:LOCALAPPDATA\Android\Sdk" }
    if (!$env:JAVA_HOME -and !(Get-Command java -ErrorAction SilentlyContinue)) {
        $jdk = Get-ChildItem "$sdk\jdk-17*" -Directory | Where-Object { Test-Path "$($_.FullName)\bin\java.exe" } | Select-Object -First 1
        if (!$jdk) { throw 'Indica el JDK 17 en JAVA_HOME.' }
        $env:JAVA_HOME = $jdk.FullName
    }
    $clave = Join-Path $env:USERPROFILE '.android\debug.keystore'
    if (!(Test-Path -LiteralPath $clave)) { throw 'Falta la clave debug original.' }
    .\gradlew.bat :app:assemblePreview "-PpatchCode=$Codigo"
    if ($LASTEXITCODE) { throw 'Falló la compilación.' }
    $carpeta = 'app\build\outputs\apk\preview'
    $meta = Get-Content "$carpeta\output-metadata.json" -Raw | ConvertFrom-Json
    $archivo = 'app-universal-preview.apk'
    $apk = Join-Path $carpeta $archivo
    $universal = $meta.elements | Where-Object { $_.outputFile -eq $archivo }
    if ($meta.applicationId -ne 'xyz.jmir.tachiyomi.mi.debug' -or $universal.versionCode -ne $Codigo) {
        throw 'El paquete o la versión del parche no coinciden.'
    }

    $firma = Get-ChildItem "$sdk\build-tools\*\apksigner.bat" | Sort-Object FullName -Descending | Select-Object -First 1
    if (!$firma) { throw 'Falta apksigner en el SDK de Android.' }
    $cert = & $firma.FullName verify --print-certs $apk
    if ($LASTEXITCODE -or !($cert -match 'SHA-256 digest: 74f503db290f515d97faf13ab34b9e4f61fab6c67291cb03d82b90adee3e8fcb$')) {
        throw 'La firma difiere de la APK base. Se cancela la publicación.'
    }
    # La app elige la APK de su procesador: sin esta, el teléfono baja la universal, tres veces más pesada.
    $ligera = Join-Path $carpeta 'app-arm64-v8a-preview.apk'
    $cert = & $firma.FullName verify --print-certs $ligera
    if ($LASTEXITCODE -or !($cert -match 'SHA-256 digest: 74f503db290f515d97faf13ab34b9e4f61fab6c67291cb03d82b90adee3e8fcb$')) {
        throw 'La firma de la APK arm64 difiere de la APK base. Se cancela la publicación.'
    }
    Write-Host "$tag listo en $((Resolve-Path $apk).Path)"
    if ($Publicar) {
        gh release create $tag $apk $ligera --repo $repo --target $commit --latest --title "Aniyomi $tag" --generate-notes
        if ($LASTEXITCODE) { throw 'Revisa que el commit exista en tu fork y que GitHub CLI tenga acceso.' }
    }
} finally {
    Pop-Location
}
