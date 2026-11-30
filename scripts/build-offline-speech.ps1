param(
    [Parameter(Mandatory=$true)][string]$AndroidSdk,
    [ValidateSet('arm64-v8a','x86_64')][string[]]$Abi=@('arm64-v8a'),
    [string]$CacheDirectory,
    [int]$Jobs=2
)
$ErrorActionPreference='Stop'
$projectRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$nativeRoot=if($CacheDirectory){[IO.Path]::GetFullPath($CacheDirectory)}else{Join-Path $projectRoot 'build/offline-speech'}
$revision='4979e04f5dcaccb36057e059bbaed8a2f5288315'
$hash='2680e3f147301f5497682e29642541f7355170a369ff5fe6207db4141a153194'
$archive=Join-Path $nativeRoot 'whisper.cpp-source.zip'
$source=Join-Path $nativeRoot "whisper.cpp-$revision"
New-Item -ItemType Directory -Path $nativeRoot -Force | Out-Null
if(-not(Test-Path -LiteralPath $archive)) {
    Invoke-WebRequest -Uri "https://codeload.github.com/ggml-org/whisper.cpp/zip/$revision" -OutFile "$archive.partial"
    if((Get-FileHash -LiteralPath "$archive.partial" -Algorithm SHA256).Hash.ToLowerInvariant() -ne $hash){throw 'Whisper source checksum mismatch'}
    Move-Item -LiteralPath "$archive.partial" -Destination $archive
}
if((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $hash){throw 'Whisper source checksum mismatch'}
if(-not(Test-Path -LiteralPath (Join-Path $source 'include/whisper.h'))){
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip=[IO.Compression.ZipFile]::OpenRead($archive)
    try {
        $safeRoot=$nativeRoot+[IO.Path]::DirectorySeparatorChar
        foreach($entry in $zip.Entries){
            $target=[IO.Path]::GetFullPath((Join-Path $nativeRoot $entry.FullName))
            if(-not $target.StartsWith($safeRoot,[StringComparison]::OrdinalIgnoreCase)){throw 'Unsafe source archive entry'}
        }
    }finally{$zip.Dispose()}
    Expand-Archive -LiteralPath $archive -DestinationPath $nativeRoot
}
& (Join-Path $PSScriptRoot 'patch-whisper-cancellation.ps1') -SourceDirectory $source
$ndk=Join-Path $AndroidSdk 'ndk/28.2.13676358'
$cmake=Join-Path $AndroidSdk 'cmake/3.31.6/bin/cmake.exe'
$ninja=Join-Path $AndroidSdk 'cmake/3.31.6/bin/ninja.exe'
foreach($targetAbi in $Abi){
    $output=Join-Path $nativeRoot "build-$targetAbi"
    & $cmake -S (Join-Path $projectRoot 'app/src/main/cpp/whisper') -B $output -G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja" "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" "-DANDROID_ABI=$targetAbi" '-DANDROID_PLATFORM=android-29' '-DANDROID_STL=c++_static' '-DCMAKE_BUILD_TYPE=Release' "-DRIPPLE_WHISPER_SOURCE=$source"
    if($LASTEXITCODE -ne 0){throw 'Offline speech native configuration failed'}
    & $cmake --build $output --target ripple_whisper -j $Jobs
    if($LASTEXITCODE -ne 0){throw 'Offline speech native build failed'}
    $variant=if($targetAbi -eq 'x86_64'){'debug'}else{'main'}
    $destination=Join-Path $projectRoot "app/src/$variant/jniLibs/$targetAbi"
    New-Item -ItemType Directory -Path $destination -Force | Out-Null
    $library=Join-Path $destination 'libripple_whisper.so'
    Copy-Item -LiteralPath (Join-Path $output 'libripple_whisper.so') -Destination $library -Force
    & (Join-Path $ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe') --strip-unneeded $library
    if($LASTEXITCODE -ne 0){throw 'Offline speech runtime stripping failed'}
    Get-FileHash -LiteralPath $library -Algorithm SHA256
}
