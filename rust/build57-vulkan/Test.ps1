#requires -Version 7.0
[CmdletBinding()]
param([ValidateSet('Host','Android')][string]$Target='Host',[switch]$RunGpu)
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
$taskRoot=$PSScriptRoot
$projectRoot=[IO.Path]::GetFullPath((Join-Path $taskRoot '../..'))
$prototype=Join-Path $projectRoot 'work/tooling/build56-rust-engine-comparison-r1'
$toolchain=Join-Path $prototype 'rustup-home/toolchains/1.99.0-x86_64-pc-windows-gnu'
$ndk=Join-Path $projectRoot 'work/tooling/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64'
$keys=@('CARGO_HOME','RUSTUP_HOME','RUSTC','RUSTDOC','CARGO_TARGET_DIR','RUSTFLAGS','CARGO_ENCODED_RUSTFLAGS','CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER','CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS','CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER','CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS')
$before=@{}
foreach($key in $keys){$before[$key]=[Environment]::GetEnvironmentVariable($key,'Process')}
$result=-1
try {
    $env:CARGO_HOME=Join-Path $taskRoot 'cargo-home'
    $env:RUSTUP_HOME=Join-Path $prototype 'rustup-home'
    $env:RUSTC=Join-Path $toolchain 'bin/rustc.exe'
    $env:RUSTDOC=Join-Path $toolchain 'bin/rustdoc.exe'
    $env:CARGO_TARGET_DIR=Join-Path $taskRoot 'target'
    foreach($key in @('RUSTFLAGS','CARGO_ENCODED_RUSTFLAGS')){if(Test-Path -LiteralPath "Env:$key"){Remove-Item -LiteralPath "Env:$key"}}
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=Join-Path $toolchain 'lib/rustlib/x86_64-pc-windows-gnu/bin/rust-lld.exe'
    $dlltool=(Join-Path $ndk 'bin/llvm-dlltool.exe').Replace('\','/')
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS="-C linker-flavor=ld.lld -C link-self-contained=yes -C dlltool=$dlltool"
    $env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=Join-Path $ndk 'bin/clang.exe'
    $sysroot=(Join-Path $ndk 'sysroot').Replace('\','/')
    $env:CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=--target=x86_64-linux-android29 -C link-arg=--sysroot=$sysroot -C link-arg=-Wl,-z,max-page-size=16384"
    $cargo=Join-Path $toolchain 'bin/cargo.exe'
    if($Target -eq 'Host'){
        & $cargo test --manifest-path (Join-Path $taskRoot 'Cargo.toml') --features vulkan --locked --offline --jobs 2 --target x86_64-pc-windows-gnu 2>&1 | Tee-Object -FilePath (Join-Path $taskRoot 'host-tests.log')
        if($LASTEXITCODE -ne 0){throw "Vulkan crate tests failed: $LASTEXITCODE"}
        if($RunGpu){
            & $cargo run --manifest-path (Join-Path $taskRoot 'Cargo.toml') --features vulkan --locked --offline --jobs 2 --target x86_64-pc-windows-gnu --example validate 2>&1 | Tee-Object -FilePath (Join-Path $taskRoot 'host-vulkan.log')
            if($LASTEXITCODE -ne 0){throw "Actual Vulkan compute validation failed: $LASTEXITCODE"}
        }
    } else {
        if($RunGpu){throw 'Android GPU execution is separate from cross compilation'}
        & $cargo build --manifest-path (Join-Path $taskRoot 'Cargo.toml') --features vulkan --locked --offline --jobs 2 --target x86_64-linux-android --example validate 2>&1 | Tee-Object -FilePath (Join-Path $taskRoot 'android-build.log')
        if($LASTEXITCODE -ne 0){throw "Android Vulkan crate build failed: $LASTEXITCODE"}
    }
    $result=0
} finally {
    foreach($key in $keys){
        if($null -eq $before[$key]){if(Test-Path -LiteralPath "Env:$key"){Remove-Item -LiteralPath "Env:$key"}}
        else {[Environment]::SetEnvironmentVariable($key,$before[$key],'Process')}
    }
    $checks=@($keys|ForEach-Object {[ordered]@{key=$_;restored=([Environment]::GetEnvironmentVariable($_,'Process') -ceq $before[$_])}})
    [IO.File]::WriteAllText((Join-Path $taskRoot "result-$Target.json"),([ordered]@{target=$Target;gpuExecutionRequested=[bool]$RunGpu;exitCode=$result;environment=$checks}|ConvertTo-Json -Depth 5),[Text.UTF8Encoding]::new($false))
    if(@($checks|Where-Object {-not $_.restored}).Count){throw 'Environment restoration failed'}
}
