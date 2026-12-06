# Builds android/build/xreal-live-view.apk with the plain SDK tools (no Gradle).
# Needs an Android SDK (platform 35+ and build-tools) and a JDK 17. It finds Unity's bundled ones
# automatically, or set ANDROID_HOME and JAVA_HOME.
#   pwsh android/build.ps1            # build
#   pwsh android/build.ps1 -Install   # build, then adb install -r
param([switch]$Install)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$out = Join-Path $here 'build'

function Find-Unity-Android {
    $roots = @("$env:ProgramFiles\Unity\Hub\Editor")
    foreach ($r in $roots) {
        if (-not (Test-Path $r)) { continue }
        Get-ChildItem $r -Directory | Sort-Object Name -Descending | ForEach-Object {
            $p = Join-Path $_.FullName 'Editor\Data\PlaybackEngines\AndroidPlayer'
            if (Test-Path "$p\SDK\platforms") { return $p }
        }
    }
}
$unity = Find-Unity-Android
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($unity) { "$unity\SDK" } else { throw 'No Android SDK: set ANDROID_HOME' }
$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } elseif ($unity) { "$unity\OpenJDK" } else { throw 'No JDK: set JAVA_HOME' }

$bt = Get-ChildItem "$sdk\build-tools" -Directory | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
# newest platform the build-tools know (d8 may not read a newer android.jar)
$btMajor = ([version]$bt.Name).Major
$platform = Get-ChildItem "$sdk\platforms" -Directory | Where-Object { Test-Path "$($_.FullName)\android.jar" } |
    Where-Object { [double]($_.Name -replace '[^0-9.]', '') -le $btMajor } |
    Sort-Object { [double]($_.Name -replace '[^0-9.]', '') } -Descending | Select-Object -First 1
$androidJar = "$($platform.FullName)\android.jar"
$env:JAVA_HOME = $jdk   # the d8 / apksigner .bat wrappers need it
Write-Host "SDK $sdk  platform $($platform.Name)  build-tools $($bt.Name)"

Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\classes", "$out\dex" | Out-Null

# 1. manifest -> unsigned apk (assets are added in step 3: aapt2 -A on Windows stores them with
#    backslash paths, which AssetManager cannot open)
& "$($bt.FullName)\aapt2.exe" compile --dir "$here\res" -o "$out\res.zip"
if ($LASTEXITCODE) { throw 'aapt2 compile failed' }
& "$($bt.FullName)\aapt2.exe" link -o "$out\base.apk" --manifest "$here\AndroidManifest.xml" -I $androidJar "$out\res.zip"
if ($LASTEXITCODE) { throw 'aapt2 link failed' }

# 2. java -> classes -> dex
$src = Get-ChildItem "$here\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& "$jdk\bin\javac.exe" -source 11 -target 11 -nowarn -Xlint:-options -encoding UTF-8 -classpath $androidJar -d "$out\classes" @src
if ($LASTEXITCODE) { throw 'javac failed' }
$classes = Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$($bt.FullName)\d8.bat" --release --min-api 29 --lib $androidJar --output "$out\dex" @classes
if ($LASTEXITCODE) { throw 'd8 failed' }

# 3. add classes.dex and the page (the repo's web/ folder, unchanged) as assets/web/...
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\base.apk", 'Update')
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", 'classes.dex') | Out-Null
$web = (Resolve-Path "$here\..\web").Path
Get-ChildItem $web -Recurse -File | ForEach-Object {
    $rel = $_.FullName.Substring($web.Length + 1).Replace('\', '/')
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, "assets/web/$rel") | Out-Null
}
$zip.Dispose()

# 4. align + sign (a local debug key, created once next to the build)
& "$($bt.FullName)\zipalign.exe" -p -f 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw 'zipalign failed' }
$ks = Join-Path $here 'debug.keystore'
if (-not (Test-Path $ks)) {
    & "$jdk\bin\keytool.exe" -genkeypair -keystore $ks -storepass android -keypass android -alias debug `
        -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Android Debug,O=Android,C=US' 2>&1 | Out-Null
}
& "$($bt.FullName)\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --out "$out\xreal-live-view.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw 'apksigner failed' }
& "$($bt.FullName)\apksigner.bat" verify "$out\xreal-live-view.apk"
if ($LASTEXITCODE) { throw 'apksigner verify failed' }
Write-Host "built $out\xreal-live-view.apk ($([math]::Round((Get-Item "$out\xreal-live-view.apk").Length / 1MB, 1)) MB)"

if ($Install) {
    $adb = "$sdk\platform-tools\adb.exe"
    & $adb install -r "$out\xreal-live-view.apk"
}
