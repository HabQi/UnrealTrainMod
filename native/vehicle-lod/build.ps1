param([string]$Jdk = $env:JAVA_HOME, [string]$Zig)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$build = Join-Path $repo 'build/vehicle-lod-native'
$resources = Join-Path $repo 'src/main/resources'
$native = Join-Path $resources 'assets/unrealtrainmod/natives/windows-x86_64'
$licenses = Join-Path $resources 'META-INF/licenses'
New-Item -ItemType Directory -Force -Path $build, $native, $licenses | Out-Null

if (!$Jdk) {
    $settings = & cmd.exe /d /c 'java -XshowSettings:properties -version 2>&1'
    $Jdk = ($settings | Select-String '^\s*java\.home\s*=\s*(.+)$').Matches[0].Groups[1].Value.Trim()
}
if (!(Test-Path -LiteralPath (Join-Path $Jdk 'include/jni.h'))) {
    throw 'Pass the JDK installation directory with -Jdk.'
}

$archive = Join-Path $build 'meshoptimizer-v1.3.zip'
if (!(Test-Path -LiteralPath $archive)) {
    curl.exe --fail --location --silent --show-error --output $archive 'https://codeload.github.com/zeux/meshoptimizer/zip/refs/tags/v1.3'
    if ($LASTEXITCODE -ne 0) { throw 'Could not download meshoptimizer v1.3.' }
}
$expected = '5DD9E840781CD4B30105A7FC03617418DAD3638DAF5B1A878511EC5D57631EA8'
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $expected) {
    throw "Unexpected meshoptimizer archive checksum. Check or remove $archive before retrying."
}
$upstream = Join-Path $build 'meshoptimizer-1.3'
if (!(Test-Path -LiteralPath $upstream)) { Expand-Archive -LiteralPath $archive -DestinationPath $build }

$source = Join-Path $PSScriptRoot 'vehicle_lod.cpp'
$include = Join-Path $upstream 'src'
$dll = Join-Path $build 'utm_vehicle_lod.dll'
$inputs = @($source, (Join-Path $include 'allocator.cpp'), (Join-Path $include 'indexgenerator.cpp'),
    (Join-Path $include 'simplifier.cpp'))
Push-Location -LiteralPath $build
try {
    if ($Zig) {
        $env:ZIG_GLOBAL_CACHE_DIR = Join-Path $build 'zig-cache'
        & $Zig c++ -target x86_64-windows-gnu -std=c++17 -O2 -shared -s -DNDEBUG "-I$Jdk/include" "-I$Jdk/include/win32" "-I$include" @inputs -o $dll
    } else {
        $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
        $vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
        if (!$vs) { throw 'Visual Studio C++ x64 tools and Windows SDK are required, or pass -Zig.' }
        $vcvars = Join-Path $vs 'VC/Auxiliary/Build/vcvars64.bat'
        $command = 'call "{0}" >nul && cl /nologo /std:c++17 /EHsc /O2 /MT /LD /DNDEBUG /I"{1}\include" /I"{1}\include\win32" /I"{2}" "{3}" "{2}\allocator.cpp" "{2}\indexgenerator.cpp" "{2}\simplifier.cpp" /link /OUT:"{4}"' -f $vcvars, $Jdk, $include, $source, $dll
        & cmd.exe /d /c $command
    }
    if ($LASTEXITCODE -ne 0) { throw 'Windows x64 LOD library build failed.' }
} finally {
    Pop-Location
}
Copy-Item -LiteralPath $dll -Destination $native -Force
Copy-Item -LiteralPath (Join-Path $upstream 'LICENSE.md') -Destination (Join-Path $licenses 'meshoptimizer-LICENSE.md') -Force
