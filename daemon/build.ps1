$ErrorActionPreference = "Stop"
$clang = "C:\Android\android-ndk-r27c\toolchains\llvm\prebuilt\windows-x86_64\bin\x86_64-linux-android28-clang.cmd"
$outDir = Join-Path $PSScriptRoot "bin"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$src = Join-Path $PSScriptRoot "ldtouchd.c"
$out = Join-Path $outDir "ldtouchd"

& $clang -O2 -Wall -Wextra -fPIE -pie $src -o $out
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "Built: $out ($( (Get-Item $out).Length ) bytes)"
