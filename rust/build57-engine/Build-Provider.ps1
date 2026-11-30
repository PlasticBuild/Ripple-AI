#requires -Version 7.0
[CmdletBinding()]
param([Parameter(Mandatory)][switch]$RootCompileGo,
      [switch]$EnableVulkan,
      [ValidateSet('x86_64-linux-android','aarch64-linux-android')][string]$AndroidTarget='x86_64-linux-android',
      [ValidateSet('Foundation','Check','Build','CheckJni','BuildJni','BuildReleaseJni','CheckVulkan','BuildProbe','BuildReleaseProbe','BuildCoreTests')][string]$Which='Check')
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
if(-not $RootCompileGo){throw 'Root compile lease required'}
$engineRoot=$PSScriptRoot
$workspace=[IO.Path]::GetFullPath((Join-Path $engineRoot '../..'))
$prototype=Join-Path $workspace 'work/tooling/build56-rust-engine-comparison-r1'
$toolchain=Join-Path $prototype 'rustup-home/toolchains/1.99.0-x86_64-pc-windows-gnu'
$ndkRoot=Join-Path $workspace 'work/tooling/android-sdk/ndk/28.2.13676358'
$ndk=Join-Path $ndkRoot 'toolchains/llvm/prebuilt/windows-x86_64'
$cmake=Join-Path $workspace 'work/tooling/android-sdk/cmake/3.31.6/bin'
$targetCargo=$AndroidTarget.Replace('-','_').ToUpperInvariant()
$targetTools=$AndroidTarget.Replace('-','_')
$androidAbi=if($AndroidTarget -eq 'aarch64-linux-android'){'arm64-v8a'}else{'x86_64'}
$keys=@('PATH','CARGO_HOME','RUSTUP_HOME','RUSTC','RUSTDOC','CARGO_TARGET_DIR','RUSTFLAGS',
 'RUSTC_WRAPPER','RIPPLE_HOST_RUSTC_LINKER','RIPPLE_HOST_DLLTOOL',
 'CARGO_ENCODED_RUSTFLAGS','CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER',
 'CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS','CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER',
 'CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS','CC_x86_64_linux_android','CXX_x86_64_linux_android',
 'AR_x86_64_linux_android','CFLAGS_x86_64_linux_android','CXXFLAGS_x86_64_linux_android',
 'CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER','CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS',
 'CC_aarch64_linux_android','CXX_aarch64_linux_android','AR_aarch64_linux_android',
 'CFLAGS_aarch64_linux_android','CXXFLAGS_aarch64_linux_android',
 'CMAKE','CMAKE_GENERATOR','CMAKE_TOOLCHAIN_FILE','ANDROID_NDK','ANDROID_ABI','ANDROID_PLATFORM')
$before=@{}
foreach($key in $keys){$before[$key]=[Environment]::GetEnvironmentVariable($key,'Process')}
$exitCode=-1
$started=[DateTimeOffset]::UtcNow.ToString('o')
$runLabel=if($EnableVulkan -and $Which -ne 'CheckVulkan'){"$Which-Vulkan"}else{$Which}
if($AndroidTarget -eq 'aarch64-linux-android'){$runLabel+='-Arm64'}
try {
    $env:CARGO_HOME=Join-Path $engineRoot 'provider-cargo-home'
    $env:RUSTUP_HOME=Join-Path $prototype 'rustup-home'
    $env:RUSTC=Join-Path $toolchain 'bin/rustc.exe'
    $env:RUSTDOC=Join-Path $toolchain 'bin/rustdoc.exe'
    $env:CARGO_TARGET_DIR=Join-Path $engineRoot 'provider-target'
    $env:PATH="$cmake;$(Join-Path $ndk 'bin');$(Join-Path $toolchain 'bin');$($before['PATH'])"
    foreach($key in @('RUSTFLAGS','CARGO_ENCODED_RUSTFLAGS')){
        if(Test-Path -LiteralPath "Env:$key"){Remove-Item -LiteralPath "Env:$key"}
    }
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=Join-Path $toolchain 'lib/rustlib/x86_64-pc-windows-gnu/bin/rust-lld.exe'
    $dlltool=(Join-Path $ndk 'bin/llvm-dlltool.exe').Replace('\','/')
    $env:RIPPLE_HOST_RUSTC_LINKER=$env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER
    $env:RIPPLE_HOST_DLLTOOL=$dlltool
    $wrapper=Join-Path $engineRoot 'tooling/host_rustc_wrapper.exe'
    & $env:RUSTC --edition=2021 (Join-Path $engineRoot 'tooling/host_rustc_wrapper.rs') -o $wrapper `
        -C "linker=$env:RIPPLE_HOST_RUSTC_LINKER" -C linker-flavor=ld.lld -C link-self-contained=yes -C "dlltool=$dlltool"
    if($LASTEXITCODE -ne 0){throw 'Isolated host rustc wrapper failed'}
    $env:RUSTC_WRAPPER=$wrapper
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS="-C linker-flavor=ld.lld -C link-self-contained=yes -C dlltool=$dlltool"
    [Environment]::SetEnvironmentVariable("CARGO_TARGET_${targetCargo}_LINKER",(Join-Path $ndk 'bin/clang.exe'),'Process')
    $sysroot=(Join-Path $ndk 'sysroot').Replace('\','/')
    [Environment]::SetEnvironmentVariable("CARGO_TARGET_${targetCargo}_RUSTFLAGS","-C link-arg=--target=${AndroidTarget}29 -C link-arg=--sysroot=$sysroot -C link-arg=-Wl,-z,max-page-size=16384",'Process')
    [Environment]::SetEnvironmentVariable("CC_${targetTools}",(Join-Path $ndk 'bin/clang.exe'),'Process')
    [Environment]::SetEnvironmentVariable("CXX_${targetTools}",(Join-Path $ndk 'bin/clang++.exe'),'Process')
    [Environment]::SetEnvironmentVariable("AR_${targetTools}",(Join-Path $ndk 'bin/llvm-ar.exe'),'Process')
    [Environment]::SetEnvironmentVariable("CFLAGS_${targetTools}","--target=${AndroidTarget}29 --sysroot=$sysroot",'Process')
    [Environment]::SetEnvironmentVariable("CXXFLAGS_${targetTools}","--target=${AndroidTarget}29 --sysroot=$sysroot",'Process')
    $env:CMAKE=Join-Path $cmake 'cmake.exe'
    $env:CMAKE_GENERATOR='Ninja'
    $env:CMAKE_TOOLCHAIN_FILE=Join-Path $ndkRoot 'build/cmake/android.toolchain.cmake'
    $env:ANDROID_NDK=$ndkRoot
    $env:ANDROID_ABI=$androidAbi
    $env:ANDROID_PLATFORM='android-29'
    $manifest=if($Which -in @('CheckJni','BuildJni','BuildReleaseJni')){'jni/Cargo.toml'}else{'provider/Cargo.toml'}
    $cargoArgs=@('check','--manifest-path',(Join-Path $engineRoot $manifest),
                 '--target',$AndroidTarget,'--jobs','4')
    if($Which -eq 'Foundation'){$cargoArgs+=@('-p','candle-core')}
    if($Which -eq 'Build'){$cargoArgs[0]='build';$cargoArgs+='--release'}
    if($Which -in @('BuildJni','BuildReleaseJni')){$cargoArgs[0]='build'}
    if($Which -eq 'BuildReleaseJni'){$cargoArgs+='--release'}
    if($Which -eq 'CheckVulkan' -or $EnableVulkan){$cargoArgs+=@('--features','vulkan')}
    if($Which -in @('BuildProbe','BuildReleaseProbe')){$cargoArgs[0]='build';$cargoArgs+=@('--example','android_probe')}
    if($Which -eq 'BuildReleaseProbe'){$cargoArgs+='--release'}
    if($Which -eq 'BuildCoreTests'){
        if($EnableVulkan){throw 'Core numerical harness is a CPU reference; do not enable Vulkan for this mode'}
        $cargoArgs[0]='test'
        # The provider already selects no default features on mistralrs. Cargo
        # forbids --no-default-features for its dependency package; keep this
        # manifest so the harness uses the exact shipping dependency lock.
        $cargoArgs+=@('-p','mistralrs-core','--lib','--no-run','--locked','--offline')
    }
    & (Join-Path $toolchain 'bin/cargo.exe') @cargoArgs 2>&1 |
        Tee-Object -FilePath (Join-Path $engineRoot "provider-$runLabel.log")
    $exitCode=$LASTEXITCODE
} finally {
    $restored=[ordered]@{}
    foreach($key in $keys){
        if($null -eq $before[$key]){
            if(Test-Path -LiteralPath "Env:$key"){Remove-Item -LiteralPath "Env:$key"}
        }else{[Environment]::SetEnvironmentVariable($key,$before[$key],'Process')}
        $restored[$key]=[Environment]::GetEnvironmentVariable($key,'Process') -ceq $before[$key]
    }
    [ordered]@{startedUtc=$started;finishedUtc=[DateTimeOffset]::UtcNow.ToString('o');which=$Which;
        androidTarget=$AndroidTarget;androidAbi=$androidAbi;
        enableVulkan=($EnableVulkan -or $Which -eq 'CheckVulkan');exitCode=$exitCode;environmentRestored=$restored} | ConvertTo-Json -Depth 8 |
        Set-Content -LiteralPath (Join-Path $engineRoot "provider-$runLabel-result.json") -Encoding utf8NoBOM
}
exit $exitCode
