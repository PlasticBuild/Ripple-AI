#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ProjectRoot,
    [string]$EngineRoot,
    [Parameter(Mandatory)][string]$RustToolchain,
    [Parameter(Mandatory)][string]$AndroidSdk,
    [Parameter(Mandatory)][string]$CargoHome,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [ValidateSet('x86_64-linux-android','aarch64-linux-android')][string]$AndroidTarget='x86_64-linux-android',
    [ValidateSet('CheckJni','BuildReleaseJni','BuildReleaseProbe','BuildCoreTests')][string]$Which='CheckJni',
    [ValidateRange(1,4)][int]$Jobs=2,
    [switch]$EnableVulkan,
    [switch]$Offline,
    [switch]$Execute
)
# A Windows GNU-host wrapper with explicit external tool/cache paths. Default: plan only.
# It never installs a JNI library, edits receipts, or qualifies a release/runtime result.
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
function Absolute([string]$Value) { [IO.Path]::GetFullPath($Value) }
function IsWithin([string]$Child,[string]$Parent) {
    $Child.Equals($Parent,[StringComparison]::OrdinalIgnoreCase) -or
        $Child.StartsWith($Parent.TrimEnd([IO.Path]::DirectorySeparatorChar)+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)
}
function NoReparse([string]$Value) {
    $cursor=Absolute $Value
    while($cursor) {
        if(Test-Path -LiteralPath $cursor) {
            if((Get-Item -LiteralPath $cursor -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Reparse path refused: $cursor" }
        }
        $next=[IO.Path]::GetDirectoryName($cursor)
        if($next -eq $cursor){break}
        $cursor=$next
    }
}
if(-not $IsWindows){throw 'This wrapper supports the documented Windows x86_64 GNU host only'}
$ProjectRoot=Absolute $ProjectRoot
if(-not $EngineRoot){$EngineRoot=Join-Path $ProjectRoot 'rust/build57-engine'}
$EngineRoot=Absolute $EngineRoot
$RustToolchain=Absolute $RustToolchain
$AndroidSdk=Absolute $AndroidSdk
$CargoHome=Absolute $CargoHome
$OutputDirectory=Absolute $OutputDirectory
foreach($path in @($ProjectRoot,$EngineRoot,$RustToolchain,$AndroidSdk,$CargoHome,$OutputDirectory)){NoReparse $path}
if(Test-Path -LiteralPath $OutputDirectory){throw 'OutputDirectory must be absent; no results are overwritten'}
$sourceRoots=@($ProjectRoot,$EngineRoot,(Join-Path (Split-Path $EngineRoot -Parent) 'build57-vulkan'))
foreach($source in $sourceRoots){
    NoReparse $source
    if(-not (Test-Path -LiteralPath $source -PathType Container)){throw "Missing source root: $source"}
    if((IsWithin $OutputDirectory $source) -or (IsWithin $source $OutputDirectory) -or (IsWithin $CargoHome $source) -or (IsWithin $source $CargoHome)){throw 'Build output/Cargo cache must be outside source roots'}
}
if((IsWithin $OutputDirectory $CargoHome) -or (IsWithin $CargoHome $OutputDirectory)){throw 'Use separate CargoHome and fresh OutputDirectory'}
if($Which -eq 'BuildCoreTests' -and $EnableVulkan){throw 'BuildCoreTests is the CPU numerical reference; Vulkan is a separate test scope'}
$ndkRoot=Join-Path $AndroidSdk 'ndk/28.2.13676358'
$ndk=Join-Path $ndkRoot 'toolchains/llvm/prebuilt/windows-x86_64'
$cmake=Join-Path $AndroidSdk 'cmake/3.31.6/bin'
$rustc=Join-Path $RustToolchain 'bin/rustc.exe'
$cargo=Join-Path $RustToolchain 'bin/cargo.exe'
$hostLinker=Join-Path $RustToolchain 'lib/rustlib/x86_64-pc-windows-gnu/bin/rust-lld.exe'
$dlltool=(Join-Path $ndk 'bin/llvm-dlltool.exe').Replace('\','/')
$sysroot=(Join-Path $ndk 'sysroot').Replace('\','/')
$manifest=Join-Path $EngineRoot $(if($Which -in @('CheckJni','BuildReleaseJni')){'jni/Cargo.toml'}else{'provider/Cargo.toml'})
foreach($file in @($rustc,$cargo,(Join-Path $RustToolchain 'bin/rustdoc.exe'),$hostLinker,$dlltool,
    (Join-Path $ndk 'bin/clang.exe'),(Join-Path $ndk 'bin/clang++.exe'),(Join-Path $ndk 'bin/llvm-ar.exe'),
    (Join-Path $cmake 'cmake.exe'),(Join-Path $cmake 'ninja.exe'),(Join-Path $ndkRoot 'build/cmake/android.toolchain.cmake'),
    (Join-Path $EngineRoot 'tooling/host_rustc_wrapper.rs'),$manifest,(Join-Path (Split-Path $manifest -Parent) 'Cargo.lock'))){
    if(-not (Test-Path -LiteralPath $file -PathType Leaf)){throw "Required tool/source/lock missing: $file"}
}
if(-not (Test-Path -LiteralPath (Join-Path $RustToolchain "lib/rustlib/$AndroidTarget/lib") -PathType Container)){throw "Install Rust target $AndroidTarget into the explicit toolchain first"}
$abi=if($AndroidTarget -eq 'aarch64-linux-android'){'arm64-v8a'}else{'x86_64'}
$cargoArgs=@($(if($Which -eq 'CheckJni'){'check'}elseif($Which -eq 'BuildCoreTests'){'test'}else{'build'}),
    '--manifest-path',$manifest,'--target',$AndroidTarget,'--jobs',"$Jobs",'--locked')
if($Which -in @('BuildReleaseJni','BuildReleaseProbe')){$cargoArgs+='--release'}
if($Which -eq 'BuildReleaseProbe'){$cargoArgs+=@('--example','android_probe')}
if($Which -eq 'BuildCoreTests'){$cargoArgs+=@('-p','mistralrs-core','--lib','--no-run')}
if($EnableVulkan){$cargoArgs+=@('--features','vulkan')}
if($Offline){$cargoArgs+='--offline'}
$plan=[ordered]@{schema=1;mode=if($Execute){'build'}else{'plan'};which=$Which;androidTarget=$AndroidTarget;androidAbi=$abi;
    engineRoot=$EngineRoot;outputDirectory=$OutputDirectory;cargo=$cargo;cargoArguments=$cargoArgs;
    enableVulkan=[bool]$EnableVulkan;offlineRequested=[bool]$Offline;offlineComplete=$false;
    installsLibrary=$false;qualifiesRelease=$false;runtimeTested=$false}
if(-not $Execute){$plan|ConvertTo-Json -Depth 6;return}
# Absolute binaries bypass a machine-local rustup default. Require the documented compiler.
$version=& $rustc -vV
if($LASTEXITCODE -ne 0 -or -not ($version -match '^release: 1\.99\.0$') -or -not ($version -match '^host: x86_64-pc-windows-gnu$')){throw 'Rust 1.99.0 x86_64-pc-windows-gnu is required by this recipe'}
[void][IO.Directory]::CreateDirectory($OutputDirectory)
[void][IO.Directory]::CreateDirectory($CargoHome)
$targetCargo=$AndroidTarget.Replace('-','_').ToUpperInvariant()
$targetTools=$AndroidTarget.Replace('-','_')
$keys=@('PATH','CARGO_HOME','RUSTC','RUSTDOC','CARGO_TARGET_DIR','RUSTFLAGS','RUSTC_WRAPPER',
    'RIPPLE_HOST_RUSTC_LINKER','RIPPLE_HOST_DLLTOOL','CARGO_ENCODED_RUSTFLAGS',
    'CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER','CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS',
    "CARGO_TARGET_${targetCargo}_LINKER","CARGO_TARGET_${targetCargo}_RUSTFLAGS",
    "CC_${targetTools}","CXX_${targetTools}","AR_${targetTools}","CFLAGS_${targetTools}","CXXFLAGS_${targetTools}",
    'CMAKE','CMAKE_GENERATOR','CMAKE_TOOLCHAIN_FILE','ANDROID_NDK','ANDROID_ABI','ANDROID_PLATFORM')
$before=@{}
foreach($key in $keys){$before[$key]=[Environment]::GetEnvironmentVariable($key,'Process')}
$exitCode=-1
$started=[DateTimeOffset]::UtcNow.ToString('o')
$failure=$null
Push-Location -LiteralPath $EngineRoot
try {
    $env:CARGO_HOME=$CargoHome
    $env:RUSTC=$rustc
    $env:RUSTDOC=Join-Path $RustToolchain 'bin/rustdoc.exe'
    $env:CARGO_TARGET_DIR=Join-Path $OutputDirectory 'cargo-target'
    $env:PATH="$cmake;$(Join-Path $ndk 'bin');$(Join-Path $RustToolchain 'bin');$($before['PATH'])"
    foreach($key in @('RUSTFLAGS','CARGO_ENCODED_RUSTFLAGS')){[Environment]::SetEnvironmentVariable($key,$null,'Process')}
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=$hostLinker
    $env:RIPPLE_HOST_RUSTC_LINKER=$hostLinker
    $env:RIPPLE_HOST_DLLTOOL=$dlltool
    $wrapper=Join-Path $OutputDirectory 'host_rustc_wrapper.exe'
    & $rustc --edition=2021 (Join-Path $EngineRoot 'tooling/host_rustc_wrapper.rs') -o $wrapper `
        -C "linker=$hostLinker" -C linker-flavor=ld.lld -C link-self-contained=yes -C "dlltool=$dlltool"
    if($LASTEXITCODE -ne 0){throw 'Host rustc wrapper compilation failed'}
    $env:RUSTC_WRAPPER=$wrapper
    # The wrapper injects host flags as whole arguments; encoded target flags also
    # preserve SDK paths containing spaces. No whitespace-split RUSTFLAGS remain.
    [Environment]::SetEnvironmentVariable('CARGO_TARGET_X86_64_PC_WINDOWS_GNU_RUSTFLAGS',$null,'Process')
    [Environment]::SetEnvironmentVariable("CARGO_TARGET_${targetCargo}_LINKER",(Join-Path $ndk 'bin/clang.exe'),'Process')
    [Environment]::SetEnvironmentVariable("CARGO_TARGET_${targetCargo}_RUSTFLAGS",$null,'Process')
    $env:CARGO_ENCODED_RUSTFLAGS=@('-C',"link-arg=--target=${AndroidTarget}29",'-C',"link-arg=--sysroot=$sysroot",'-C','link-arg=-Wl,-z,max-page-size=16384') -join [char]31
    [Environment]::SetEnvironmentVariable("CC_${targetTools}",(Join-Path $ndk 'bin/clang.exe'),'Process')
    [Environment]::SetEnvironmentVariable("CXX_${targetTools}",(Join-Path $ndk 'bin/clang++.exe'),'Process')
    [Environment]::SetEnvironmentVariable("AR_${targetTools}",(Join-Path $ndk 'bin/llvm-ar.exe'),'Process')
    $ccFlags="--target=${AndroidTarget}29 --sysroot=`"$sysroot`""
    [Environment]::SetEnvironmentVariable("CFLAGS_${targetTools}",$ccFlags,'Process')
    [Environment]::SetEnvironmentVariable("CXXFLAGS_${targetTools}",$ccFlags,'Process')
    $env:CMAKE=Join-Path $cmake 'cmake.exe'
    $env:CMAKE_GENERATOR='Ninja'
    $env:CMAKE_TOOLCHAIN_FILE=Join-Path $ndkRoot 'build/cmake/android.toolchain.cmake'
    $env:ANDROID_NDK=$ndkRoot
    $env:ANDROID_ABI=$abi
    $env:ANDROID_PLATFORM='android-29'
    & $cargo @cargoArgs 2>&1 | Tee-Object -FilePath (Join-Path $OutputDirectory 'build.log')
    $exitCode=$LASTEXITCODE
    if($exitCode -ne 0){throw "Cargo failed with exit $exitCode"}
} catch {
    $failure=$_.Exception.Message
    throw
} finally {
    Pop-Location
    $restored=[ordered]@{}
    foreach($key in $keys){
        [Environment]::SetEnvironmentVariable($key,$before[$key],'Process')
        $restored[$key]=[Environment]::GetEnvironmentVariable($key,'Process') -ceq $before[$key]
    }
    $plan['startedUtc']=$started
    $plan['finishedUtc']=[DateTimeOffset]::UtcNow.ToString('o')
    $plan['exitCode']=$exitCode
    $plan['failure']=$failure
    $plan['environmentRestored']=$restored
    $plan['rustcVersion']=$version
    [IO.File]::WriteAllText((Join-Path $OutputDirectory 'build-result.json'),($plan|ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
}
