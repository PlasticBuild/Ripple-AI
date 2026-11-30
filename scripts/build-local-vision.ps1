param(
    [Parameter(Mandatory = $true)][string]$AndroidSdk,
    [ValidateSet('arm64-v8a', 'x86_64')][string[]]$Abi = @('arm64-v8a'),
    [int]$Jobs = 4,
    [string]$CacheDirectory,
    [switch]$WithTests
)
$ErrorActionPreference = 'Stop'
$projectRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$nativeRoot = if ($CacheDirectory) { [IO.Path]::GetFullPath($CacheDirectory) } else { Join-Path $projectRoot 'build/local-vision' }
$revision = 'bed0a856606ee4a24a164066f73d2379447033f5'
$archiveHash = '01bbacb8ca42458ed9cc2862f866be26d41e177485c81dbf4ec7567c36c32e3b'
$archive = Join-Path $nativeRoot 'llama.cpp-source.zip'
$source = Join-Path $nativeRoot "llama.cpp-$revision"
$ndk = Join-Path $AndroidSdk 'ndk/28.2.13676358'
$cmakeRoot = Join-Path $AndroidSdk 'cmake/3.31.6/bin'
$cmake = Join-Path $cmakeRoot 'cmake.exe'
$ninja = Join-Path $cmakeRoot 'ninja.exe'
$toolchain = Join-Path $ndk 'build/cmake/android.toolchain.cmake'
foreach ($required in @($cmake, $ninja, $toolchain)) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Missing $required. Install NDK 28.2.13676358 and CMake 3.31.6 using Android SDK Manager." }
}
New-Item -ItemType Directory -Path $nativeRoot -Force | Out-Null
if (-not (Test-Path -LiteralPath $archive)) {
    $partial = "$archive.partial"
    Invoke-WebRequest -Uri "https://codeload.github.com/ggml-org/llama.cpp/zip/$revision" -OutFile $partial
    if ((Get-FileHash -LiteralPath $partial -Algorithm SHA256).Hash.ToLowerInvariant() -ne $archiveHash) {
        throw 'llama.cpp source checksum does not match the pinned revision.'
    }
    Move-Item -LiteralPath $partial -Destination $archive
}
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $archiveHash) {
    throw 'Cached llama.cpp source checksum does not match.'
}
if (-not (Test-Path -LiteralPath (Join-Path $source 'CMakeLists.txt'))) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($archive)
    try {
        $safeRoot = [IO.Path]::GetFullPath($nativeRoot) + [IO.Path]::DirectorySeparatorChar
        foreach ($entry in $zip.Entries) {
            $entryPath = [IO.Path]::GetFullPath((Join-Path $nativeRoot $entry.FullName))
            if (-not $entryPath.StartsWith($safeRoot, [StringComparison]::OrdinalIgnoreCase)) { throw 'Unsafe path in source archive.' }
        }
    } finally { $zip.Dispose() }
    Expand-Archive -LiteralPath $archive -DestinationPath $nativeRoot
}
foreach ($targetAbi in $Abi) {
    $output = Join-Path $nativeRoot "build-$targetAbi"
    & $cmake -S (Join-Path $projectRoot 'app/src/main/cpp') -B $output -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$ninja" "-DCMAKE_TOOLCHAIN_FILE=$toolchain" `
        "-DANDROID_ABI=$targetAbi" '-DANDROID_PLATFORM=android-29' '-DANDROID_STL=c++_static' `
        '-DCMAKE_BUILD_TYPE=Release' "-DRIPPLE_LLAMA_SOURCE_DIR=$source" "-DRIPPLE_LOCAL_VISION_TESTS=$(if ($WithTests) { 'ON' } else { 'OFF' })"
    if ($LASTEXITCODE -ne 0) { throw "Native configuration failed for $targetAbi." }
    & $cmake --build $output --target ripple_vision -j $Jobs
    if ($LASTEXITCODE -ne 0) { throw "Native build failed for $targetAbi." }
    if ($WithTests) {
        & $cmake --build $output --target ripple_chat_template_test ripple_text_parity ripple_sampler_contract -j $Jobs
        if ($LASTEXITCODE -ne 0) { throw "Native test build failed for $targetAbi." }
    }
    $variant = if ($targetAbi -eq 'x86_64') { 'debug' } else { 'main' }
    $destination = Join-Path $projectRoot "app/src/$variant/jniLibs/$targetAbi"
    New-Item -ItemType Directory -Path $destination -Force | Out-Null
    $library = Join-Path $destination 'libripple_vision.so'
    Copy-Item -LiteralPath (Join-Path $output 'libripple_vision.so') -Destination $library -Force
    & (Join-Path $ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe') --strip-unneeded $library
    if ($LASTEXITCODE -ne 0) { throw "Native stripping failed for $targetAbi." }
    Get-FileHash -LiteralPath $library -Algorithm SHA256
}
