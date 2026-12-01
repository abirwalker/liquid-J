<#
Builds a portable Liquid-J for Windows: a folder with Liquid-J.exe, its own Java (Temurin 25 with javac
and JavaFX) and its own Git (PortableGit), zipped as dist\Liquid-J-windows-x64.zip. Unzip it on any
64-bit Windows PC and run Liquid-J.exe; nothing needs to be installed.

Run from this folder:  powershell -ExecutionPolicy Bypass -File package.ps1
Needs Maven. Downloads go to dist\cache and are reused; delete that folder to fetch new versions.
#>
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Windows PowerShell's progress bar slows downloads to a crawl
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$JavaVersion = 25
$FxVersion = '21.0.2'                      # the JavaFX version the pom compiles against
$Root = $PSScriptRoot
$Dist = Join-Path $Root 'dist'
$Cache = Join-Path $Dist 'cache'
New-Item -ItemType Directory -Force $Cache | Out-Null

function Get-Download($Url, $File) {
    $target = Join-Path $Cache $File
    if (-not (Test-Path $target)) {
        Write-Host "Downloading $File"
        Invoke-WebRequest -Uri $Url -OutFile "$target.part" -UseBasicParsing
        Move-Item "$target.part" $target
    }
    return $target
}

function Expand-Once($Archive, $Folder) {
    $target = Join-Path $Cache $Folder
    if (-not (Test-Path $target)) {
        New-Item -ItemType Directory $target | Out-Null
        tar -xf $Archive -C $target
        if ($LASTEXITCODE -ne 0) { throw "Could not unpack $Archive" }
    }
    # Each archive holds a single top folder (jdk-25..., javafx-jmods-...).
    return (Get-ChildItem $target -Directory | Select-Object -First 1).FullName
}

# 1. Java: Temurin JDK, and JavaFX as jmods so it can be linked into the same runtime.
$jdkZip = Get-Download "https://api.adoptium.net/v3/binary/latest/$JavaVersion/ga/windows/x64/jdk/hotspot/normal/eclipse" "temurin-$JavaVersion-jdk.zip"
$Jdk = Expand-Once $jdkZip "temurin-$JavaVersion"
$fxZip = Get-Download "https://download2.gluonhq.com/openjfx/$FxVersion/openjfx-${FxVersion}_windows-x64_bin-jmods.zip" "javafx-$FxVersion-jmods.zip"
$FxJmods = Expand-Once $fxZip "javafx-$FxVersion"

# 2. Git: PortableGit, the no-install Git for Windows. Its usr\bin also gives the terminal ls, cat and grep.
$PortableGit = Join-Path $Cache 'PortableGit'
if (-not (Test-Path (Join-Path $PortableGit 'cmd\git.exe'))) {
    $release = Invoke-RestMethod 'https://api.github.com/repos/git-for-windows/git/releases/latest' -UseBasicParsing
    $asset = $release.assets | Where-Object { $_.name -match '^PortableGit-.*-64-bit\.7z\.exe$' } | Select-Object -First 1
    if (-not $asset) { throw 'No 64-bit PortableGit in the latest Git for Windows release' }
    $sfx = Get-Download $asset.browser_download_url $asset.name
    Write-Host "Unpacking $($asset.name)"
    # A 7-Zip self-extractor: -o is the target folder, -y answers yes to everything.
    $unpack = Start-Process -FilePath $sfx -ArgumentList "-o`"$PortableGit`"", '-y' -Wait -PassThru
    if ($unpack.ExitCode -ne 0) { throw "PortableGit did not unpack (exit $($unpack.ExitCode))" }
}

# 3. The app: its jar plus RichTextFX and the libraries it needs. JavaFX comes from the runtime instead.
if (-not $env:MAVEN_OPTS) { $env:MAVEN_OPTS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT' }
Push-Location $Root
try {
    mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'mvn package failed' }
    $deps = Join-Path $Dist 'deps'
    if (Test-Path $deps) { Remove-Item -Recurse -Force $deps }
    mvn -q dependency:copy-dependencies "-DoutputDirectory=$deps" -DincludeScope=runtime
    if ($LASTEXITCODE -ne 0) { throw 'mvn dependency:copy-dependencies failed' }
} finally {
    Pop-Location
}
$jar = Get-ChildItem (Join-Path $Root 'target') -Filter 'liquid-j-core-sandbox-*.jar' | Select-Object -First 1
$AppInput = Join-Path $Dist 'input'
if (Test-Path $AppInput) { Remove-Item -Recurse -Force $AppInput }
New-Item -ItemType Directory $AppInput | Out-Null
Copy-Item $jar.FullName $AppInput
Get-ChildItem $deps -Filter '*.jar' | Where-Object { $_.Name -notlike 'javafx-*' } | Copy-Item -Destination $AppInput

# 4. The runtime: every JDK module, so students' programs can use any of Java (javac included),
#    plus JavaFX, which the IDE needs and students can use too.
$Runtime = Join-Path $Dist 'runtime'
if (Test-Path $Runtime) { Remove-Item -Recurse -Force $Runtime }
$jdkModules = & (Join-Path $Jdk 'bin\java.exe') --list-modules | ForEach-Object { ($_ -split '@')[0] }
$jmods = Join-Path $Jdk 'jmods'
if (Test-Path $jmods) {
    $modulePath = "$jmods;$FxJmods"
} else {
    # Temurin 25 has no jmods and links from its own files, which can't carry jlink (or jpackage) along.
    # Students never need either.
    $modulePath = $FxJmods
    $jdkModules = $jdkModules | Where-Object { $_ -notin @('jdk.jlink', 'jdk.jpackage') }
}
$modules = ($jdkModules + @('javafx.base', 'javafx.graphics', 'javafx.controls', 'javafx.fxml')) -join ','
& (Join-Path $Jdk 'bin\jlink.exe') --module-path $modulePath --add-modules $modules `
    --strip-debug --no-man-pages --no-header-files --compress zip-6 --output $Runtime
if ($LASTEXITCODE -ne 0) { throw 'jlink failed' }

# 5. The app folder: Liquid-J.exe with the runtime, then Git next to it in tools\git.
$Image = Join-Path $Dist 'image'
if (Test-Path $Image) { Remove-Item -Recurse -Force $Image }
& (Join-Path $Jdk 'bin\jpackage.exe') --type app-image --name Liquid-J --app-version 0.1.0 `
    --input $AppInput --main-jar $jar.Name --main-class com.liquidj.LiquidJ `
    --runtime-image $Runtime --dest $Image `
    --java-options '-Dfile.encoding=UTF-8' `
    --java-options '--enable-native-access=javafx.graphics' `
    --java-options '--sun-misc-unsafe-memory-access=allow'
if ($LASTEXITCODE -ne 0) { throw 'jpackage failed' }
$App = Join-Path $Image 'Liquid-J'
New-Item -ItemType Directory (Join-Path $App 'tools') | Out-Null
Copy-Item -Recurse $PortableGit (Join-Path $App 'tools\git')

# 6. The zip to hand over.
$Zip = Join-Path $Dist 'Liquid-J-windows-x64.zip'
if (Test-Path $Zip) { Remove-Item -Force $Zip }
tar -a -c -f $Zip -C $Image Liquid-J
if ($LASTEXITCODE -ne 0) { throw 'Could not create the zip' }
$size = [math]::Round((Get-Item $Zip).Length / 1MB)
Write-Host "Done: $Zip ($size MB). Unzip it and run Liquid-J\Liquid-J.exe."
