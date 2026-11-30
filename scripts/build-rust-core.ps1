#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$AndroidSdk,
    [Parameter(Mandatory=$true)][string]$CacheDirectory,
    [string]$CargoHome,
    [string]$RustupHome,
    [ValidateSet('arm64-v8a','x86_64')][string[]]$Abi=@('arm64-v8a','x86_64'),
    [ValidateRange(1,2)][int]$Jobs=2,
    [string]$Node,
    [switch]$WithTests
)
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
$projectRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$nativeRoot=[IO.Path]::GetFullPath($CacheDirectory)
if($nativeRoot.StartsWith($projectRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase) -or $nativeRoot -eq $projectRoot){throw 'Use a separate external native cache, outside the source project'}
if(-not $CargoHome){$CargoHome=[IO.Path]::GetFullPath((Join-Path $projectRoot '../tooling/rust56-cargo'))}
if(-not $RustupHome){$RustupHome=[IO.Path]::GetFullPath((Join-Path $projectRoot '../tooling/rust56-rustup'))}
$cargo=Join-Path $CargoHome 'bin/cargo.exe'
$ndk=Join-Path $AndroidSdk 'ndk/28.2.13676358'
$cmake=Join-Path $AndroidSdk 'cmake/3.31.6/bin/cmake.exe'
$ninja=Join-Path $AndroidSdk 'cmake/3.31.6/bin/ninja.exe'
$toolchain=Join-Path $ndk 'build/cmake/android.toolchain.cmake'
$strip=Join-Path $ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe'
foreach($required in @($cargo,$cmake,$ninja,$toolchain,$strip)){if(-not(Test-Path -LiteralPath $required -PathType Leaf)){throw "Missing pinned build input: $required"}}
foreach($target in @('aarch64-linux-android','x86_64-linux-android')){
    if(-not(Test-Path -LiteralPath (Join-Path $RustupHome "toolchains/1.99.0-x86_64-pc-windows-msvc/lib/rustlib/$target"))){throw "Install official Rust1.99.0 target $target into the isolated RustupHome first"}
}
if($WithTests -and (-not $Node -or -not(Test-Path -LiteralPath $Node -PathType Leaf))){throw 'WithTests requires an explicit Node executable for the existing no-preopens WASI runner'}
[IO.Directory]::CreateDirectory($nativeRoot)|Out-Null
$envKeys=@('CARGO_HOME','RUSTUP_HOME','RUSTC','RUSTDOC','CARGO_TARGET_DIR')
$previous=@{}
foreach($key in $envKeys){$previous[$key]=[Environment]::GetEnvironmentVariable($key,'Process')}
try {
    $env:CARGO_HOME=[IO.Path]::GetFullPath($CargoHome)
    $env:RUSTUP_HOME=[IO.Path]::GetFullPath($RustupHome)
    $env:RUSTC=Join-Path $CargoHome 'bin/rustc.exe'
    $env:RUSTDOC=Join-Path $CargoHome 'bin/rustdoc.exe'
    $env:CARGO_TARGET_DIR=Join-Path $nativeRoot 'cargo-target'
    $crate=Join-Path $projectRoot 'rust/ripple-android/Cargo.toml'
    if($WithTests){
        $runnerConfig='target.wasm32-wasip1.runner='+(ConvertTo-Json -InputObject @([IO.Path]::GetFullPath($Node),(Join-Path $projectRoot 'rust/ripple-core/tools/run-wasi.mjs')) -Compress)
        foreach($manifest in @((Join-Path $projectRoot 'rust/ripple-core/Cargo.toml'),(Join-Path $projectRoot 'rust/ripple-scenarios/Cargo.toml'),$crate)){
            & $cargo +1.99.0 --config $runnerConfig test --manifest-path $manifest --locked --offline --jobs $Jobs --target wasm32-wasip1 -- --test-threads=1
            if($LASTEXITCODE -ne 0){throw 'Rust WASI boundary/core tests failed'}
        }
    }
    $files=@()
    foreach($targetAbi in $Abi){
        $rustTarget=if($targetAbi -eq 'arm64-v8a'){'aarch64-linux-android'}else{'x86_64-linux-android'}
        & $cargo +1.99.0 build --manifest-path $crate --release --locked --offline --jobs $Jobs --target $rustTarget
        if($LASTEXITCODE -ne 0){throw "Rust static library build failed for $targetAbi"}
        $static=Join-Path $env:CARGO_TARGET_DIR "$rustTarget/release/libripple_android.a"
        if(-not(Test-Path -LiteralPath $static -PathType Leaf)){throw 'Rust static archive missing'}
        $output=Join-Path $nativeRoot "jni-$targetAbi"
        & $cmake -S (Join-Path $projectRoot 'app/src/main/cpp/rust_core') -B $output -G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja" "-DCMAKE_TOOLCHAIN_FILE=$toolchain" "-DANDROID_ABI=$targetAbi" '-DANDROID_PLATFORM=android-29' '-DANDROID_STL=c++_static' '-DCMAKE_BUILD_TYPE=Release' "-DRIPPLE_RUST_STATIC=$static"
        if($LASTEXITCODE -ne 0){throw "Rust JNI configuration failed for $targetAbi"}
        & $cmake --build $output --target ripple_core -j $Jobs
        if($LASTEXITCODE -ne 0){throw "Rust JNI link failed for $targetAbi"}
        $variant=if($targetAbi -eq 'x86_64'){'debug'}else{'main'}
        $relative="app/src/$variant/jniLibs/$targetAbi/libripple_core.so"
        $destination=Join-Path $projectRoot $relative
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($destination))|Out-Null
        Copy-Item -LiteralPath (Join-Path $output 'libripple_core.so') -Destination $destination -Force
        & $strip --strip-unneeded $destination
        if($LASTEXITCODE -ne 0){throw "Rust JNI strip failed for $targetAbi"}
        $files += [ordered]@{path=$relative;bytes=(Get-Item -LiteralPath $destination).Length;sha256=(Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash.ToLowerInvariant()}
    }
    $report=[ordered]@{schema=1;createdUtc=[DateTime]::UtcNow.ToString('o');rust='1.99.0';ndk='28.2.13676358';androidApi=29;wireAbi=1;jobs=$Jobs;files=$files;testsRequested=[bool]$WithTests;scope='Native assembly only; run mandatory six-library verifier before APK build, then actual JNI instrumentation'}
    [IO.File]::WriteAllText((Join-Path $nativeRoot 'assembly.json'),($report|ConvertTo-Json -Depth 6),[Text.UTF8Encoding]::new($false))
} finally {
    foreach($key in $envKeys){
        if($null -eq $previous[$key]){
            if(Test-Path -LiteralPath "Env:$key"){Remove-Item -LiteralPath "Env:$key"}
        } else {[Environment]::SetEnvironmentVariable($key,$previous[$key],'Process')}
    }
}
