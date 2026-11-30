#requires -Version 7.0
[CmdletBinding()]
param([string]$ProjectRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..')))
# Explicit post-rebuild verification only. Does not build, download, sign or install.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$ProjectRoot = [IO.Path]::GetFullPath($ProjectRoot)
if (-not [BitConverter]::IsLittleEndian) { throw 'Little-endian verifier host required' }
function U16([byte[]]$B,[long]$At) { Bounds $B $At 2; [BitConverter]::ToUInt16($B,[int]$At) }
function U32([byte[]]$B,[long]$At) { Bounds $B $At 4; [BitConverter]::ToUInt32($B,[int]$At) }
function U64([byte[]]$B,[long]$At) { Bounds $B $At 8; [BitConverter]::ToUInt64($B,[int]$At) }
function Bounds([byte[]]$B,[long]$At,[long]$Length) {
    if ($At -lt 0 -or $Length -lt 0 -or $At -gt $B.LongLength -or $Length -gt $B.LongLength-$At) { throw 'Invalid ELF range' }
}
function FileRow([string]$Relative) {
    $p = [IO.Path]::GetFullPath((Join-Path $ProjectRoot $Relative))
    if (-not $p.StartsWith($ProjectRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)) { throw 'Path outside project' }
    $f = Get-Item -LiteralPath $p
    if ($f.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Reparse point refused' }
    [ordered]@{path=$Relative;bytes=$f.Length;sha256=(Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash.ToLowerInvariant()}
}
function VerifyElf([string]$Relative,[int]$Machine,[string[]]$Required) {
    $r = FileRow $Relative
    if ($r.bytes -lt 64 -or $r.bytes -gt 134217728) { throw 'Native bridge length outside bound' }
    [byte[]]$b = [IO.File]::ReadAllBytes((Join-Path $ProjectRoot $Relative))
    if ($b[0] -ne 127 -or $b[1] -ne 69 -or $b[2] -ne 76 -or $b[3] -ne 70 -or $b[4] -ne 2 -or $b[5] -ne 1 -or $b[6] -ne 1 -or (U16 $b 16) -ne 3 -or (U16 $b 18) -ne $Machine) { throw "Wrong ELF64 ABI: $Relative" }
    $ph = [long](U64 $b 32); $phSize = U16 $b 54; $phCount = U16 $b 56
    if ($phSize -lt 56 -or $phCount -lt 1 -or $phCount -gt 1024) { throw 'Invalid ELF program table' }
    Bounds $b $ph ([long]$phSize*$phCount)
    $loadCount=0
    for ($i=0;$i -lt $phCount;$i++) {
        $p=$ph+[long]$i*$phSize
        if ((U32 $b $p) -eq 1) {
            $loadCount++
            $offset=U64 $b ($p+8);$vaddr=U64 $b ($p+16);$align=U64 $b ($p+48)
            if ($align -lt 16384 -or ($align -band ($align-1)) -ne 0 -or ($offset % $align) -ne ($vaddr % $align)) { throw "ELF LOAD alignment below 16 KiB: $Relative" }
        }
    }
    if ($loadCount -eq 0) { throw 'ELF has no LOAD segments' }
    $sh=[long](U64 $b 40);$shSize=U16 $b 58;$shCount=U16 $b 60
    if ($shSize -lt 64 -or $shCount -lt 1 -or $shCount -gt 8192) { throw 'Invalid ELF section table' }
    Bounds $b $sh ([long]$shSize*$shCount)
    $exports=[Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $functions=[Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    for ($i=0;$i -lt $shCount;$i++) {
        $s=$sh+[long]$i*$shSize
        if ((U32 $b ($s+4)) -ne 11) { continue }
        $sym=[long](U64 $b ($s+24));$size=[long](U64 $b ($s+32));$entry=[long](U64 $b ($s+56));$link=U32 $b ($s+40)
        if ($entry -ne 24 -or $size % 24 -ne 0 -or $link -ge $shCount) { throw 'Invalid dynamic symbol table' }
        Bounds $b $sym $size
        $strSection=$sh+[long]$link*$shSize
        if ((U32 $b ($strSection+4)) -ne 3) { throw 'Invalid dynamic string section' }
        $str=[long](U64 $b ($strSection+24));$strSize=[long](U64 $b ($strSection+32));Bounds $b $str $strSize
        for ($j=0L;$j -lt $size;$j+=24) {
            $at=$sym+$j;$nameOffset=U32 $b $at
            if ($nameOffset -ge $strSize) { throw 'Invalid symbol name offset' }
            if ((U16 $b ($at+6)) -eq 0 -or (($b[$at+4] -shr 4) -notin @(1,2)) -or (($b[$at+5] -band 3) -ne 0)) { continue }
            $start=$str+$nameOffset;$end=$start
            while ($end -lt $str+$strSize -and $b[$end] -ne 0 -and $end-$start -le 1024) { $end++ }
            if ($end -ge $str+$strSize -or $end-$start -gt 1024) { throw 'Unterminated export name' }
            $name=[Text.Encoding]::UTF8.GetString($b,[int]$start,[int]($end-$start))
            [void]$exports.Add($name)
            if (($b[$at+4] -band 15) -eq 2) { [void]$functions.Add($name) }
        }
    }
    foreach ($name in $Required) { if (-not $functions.Contains($name)) { throw "Missing migrated JNI function export: $name" } }
    if (@($exports | Where-Object { $_.StartsWith('Java_',[StringComparison]::Ordinal) -and -not $_.StartsWith('Java_com_plasticbuild_ripple_',[StringComparison]::Ordinal) }).Count) { throw 'JNI export outside the Ripple namespace remains' }
    [ordered]@{path=$r.path;bytes=$r.bytes;sha256=$r.sha256;machine=$Machine;elf64=$true;alignment16K=$true;requiredExports=$Required;oldJniExportsAbsent=$true}
}
$vision=@('generate','cancel','release') | ForEach-Object { 'Java_com_plasticbuild_ripple_LocalVisionNative_'+$_ }
$speech=@('load','transcribe','cancel','release') | ForEach-Object { 'Java_com_plasticbuild_ripple_WhisperNative_'+$_ }
$rust=@('abiVersion','acceptable','deterministic','decode','planV1') | ForEach-Object { 'Java_com_plasticbuild_ripple_RustCoreNative_'+$_ }
$rust+=@('medianRows','whiteRgb') | ForEach-Object { 'Java_com_plasticbuild_ripple_RustImageNative_'+$_ }
$rust+=@('abi','open','query','read','accept','close') | ForEach-Object { 'Java_com_plasticbuild_ripple_LocalScenarioNative_'+$_ }
$files=@(
    (VerifyElf 'app/src/main/jniLibs/arm64-v8a/libripple_vision.so' 183 $vision),
    (VerifyElf 'app/src/debug/jniLibs/x86_64/libripple_vision.so' 62 $vision),
    (VerifyElf 'app/src/main/jniLibs/arm64-v8a/libripple_whisper.so' 183 $speech),
    (VerifyElf 'app/src/debug/jniLibs/x86_64/libripple_whisper.so' 62 $speech),
    (VerifyElf 'app/src/main/jniLibs/arm64-v8a/libripple_core.so' 183 $rust),
    (VerifyElf 'app/src/debug/jniLibs/x86_64/libripple_core.so' 62 $rust)
)
$sources=@(
    'app/src/main/cpp/local_vision_jni.cpp',
    'app/src/main/cpp/whisper/whisper_jni.cpp',
    'app/src/main/java/com/plasticbuild/ripple/LocalVisionRuntime.kt',
    'app/src/main/java/com/plasticbuild/ripple/WhisperDictation.kt',
    'scripts/verify-build56-native-bridges.ps1',
    'app/build.gradle.kts',
    'scripts/build-rust-core.ps1',
    'app/src/main/cpp/rust_core/CMakeLists.txt',
    'app/src/main/cpp/rust_core/rust_core_jni.cpp',
    'app/src/main/java/com/plasticbuild/ripple/RustCoreNative.kt',
    'app/src/main/java/com/plasticbuild/ripple/LocalTaskRouter.kt',
    'app/src/main/java/com/plasticbuild/ripple/AutomaticTaskPlan.kt',
    'app/src/main/java/com/plasticbuild/ripple/ChatProviders.kt',
    'app/src/main/java/com/plasticbuild/ripple/AssistantToolInventory.kt',
    'rust/ripple-android/Cargo.toml',
    'rust/ripple-android/Cargo.lock',
    'rust/ripple-android/rust-toolchain.toml',
    'rust/ripple-android/src/lib.rs',
    'rust/ripple-core/Cargo.toml',
    'rust/ripple-core/Cargo.lock',
    'rust/ripple-core/rust-toolchain.toml',
    'rust/ripple-core/src/lib.rs',
    'rust/ripple-core/src/metadata.rs',
    'rust/ripple-core/src/routing.rs',
    'rust/ripple-core/src/privacy_policy.rs',
    'rust/ripple-core/src/image.rs',
    'rust/ripple-android/src/image.rs',
    'app/src/main/cpp/rust_core/image_kernels_jni.cpp',
    'app/src/main/java/com/plasticbuild/ripple/RustImageKernels.kt',
    'app/src/main/java/com/plasticbuild/ripple/AssistantImageUtilities.kt',
    'app/src/main/cpp/rust_core/scenario_jni.cpp',
    'app/src/main/java/com/plasticbuild/ripple/LocalScenarioNative.kt',
    'app/src/main/java/com/plasticbuild/ripple/LocalScenarioCoordinator.kt',
    'app/src/main/java/com/plasticbuild/ripple/LocalScenarioTool.kt',
    'rust/ripple-android/src/scenario.rs',
    'rust/ripple-scenarios/Cargo.toml',
    'rust/ripple-scenarios/Cargo.lock',
    'rust/ripple-scenarios/src/lib.rs'
) | ForEach-Object { FileRow $_ }
$report=Join-Path $ProjectRoot 'build/native-bridge-verification.json'
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($report)) | Out-Null
$record=[ordered]@{schema=1;passed=$true;createdUtc=[DateTime]::UtcNow.ToString('o');rustWireAbi=1;scope='Six-library ELF/JNI/hash prebuild gate including Rust routing and bounded image kernels; actual Android execution remains a separate required gate';files=$files;sources=$sources}
[IO.File]::WriteAllText($report,($record|ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
Write-Output "BUILD56_NATIVE_STATIC_VERIFICATION=$report"
