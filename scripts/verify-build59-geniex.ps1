#requires -Version 7.0
[CmdletBinding()]
param([string]$ProjectRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..')))
# Static verification only. App runtime qualification requires separate physical evidence.
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
$ProjectRoot=[IO.Path]::GetFullPath($ProjectRoot)
if(-not [BitConverter]::IsLittleEndian){throw 'Little-endian host required'}
function Bounds([byte[]]$B,[long]$At,[long]$N) {
    if($At -lt 0 -or $N -lt 0 -or $At -gt $B.LongLength -or $N -gt $B.LongLength-$At) { throw 'Invalid ELF range' }
}
function U16([byte[]]$B,[long]$At) { Bounds $B $At 2; [BitConverter]::ToUInt16($B,[int]$At) }
function U32([byte[]]$B,[long]$At) { Bounds $B $At 4; [BitConverter]::ToUInt32($B,[int]$At) }
function U64([byte[]]$B,[long]$At) { Bounds $B $At 8; [BitConverter]::ToUInt64($B,[int]$At) }
function FileRow([string]$Relative) {
    $p=[IO.Path]::GetFullPath((Join-Path $ProjectRoot $Relative))
    if(-not $p.StartsWith($ProjectRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)) { throw 'Input outside project' }
    $f=Get-Item -LiteralPath $p
    if($f.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Reparse point refused' }
    [ordered]@{path=$Relative;bytes=$f.Length;sha256=(Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash.ToLowerInvariant()}
}

$Abi='arm64-v8a'
$relative='app/src/main/jniLibs/arm64-v8a/libripple_geniex.so'
$library=FileRow $relative
$receiptRelative='rust/geniex-build/arm64-v8a.json'
$receiptRow=FileRow $receiptRelative
$receipt=Get-Content -LiteralPath (Join-Path $ProjectRoot $receiptRelative) -Raw | ConvertFrom-Json
if($receipt.schema -ne 1 -or $receipt.build -ne 59 -or $receipt.abi -ne $Abi -or $receipt.installedBytes -ne $library.bytes -or $receipt.installedSha256 -ne $library.sha256 -or $receipt.releaseOptimized -ne $true){throw 'GenieX artifact receipt mismatch'}
$sourcePaths=@('Cargo.lock','Cargo.toml','src/android.rs','src/bin/npu_probe.rs','src/ffi.rs','src/lib.rs','src/policy.rs','tests/abi_layout.c','vendor/geniex.h','vendor/LICENSE.GenieX','vendor/NOTICE.GenieX')|ForEach-Object{"rust/geniex/$_"}
if(@($receipt.compiledInputs).Count -ne $sourcePaths.Count -or @(Compare-Object @($receipt.compiledInputs.path|Sort-Object) @($sourcePaths|Sort-Object)).Count){throw 'Incomplete GenieX compiled source manifest'}
foreach($row in $receipt.compiledInputs){$actual=FileRow $row.path;if($actual.bytes -ne $row.bytes -or $actual.sha256 -ne $row.sha256){throw "Stale GenieX compiled input: $($row.path)"}}
[byte[]]$b=[IO.File]::ReadAllBytes((Join-Path $ProjectRoot $relative))
$machine=if($Abi -eq 'x86_64'){62}else{183}
if($b[0] -ne 127 -or $b[1] -ne 69 -or $b[2] -ne 76 -or $b[3] -ne 70 -or $b[4] -ne 2 -or $b[5] -ne 1 -or $b[6] -ne 1 -or (U16 $b 16) -ne 3 -or (U16 $b 18) -ne $machine) { throw 'Wrong Rust ELF64 ABI' }
$ph=[long](U64 $b 32);$phSize=U16 $b 54;$phCount=U16 $b 56
if($phSize -lt 56 -or $phCount -lt 1 -or $phCount -gt 1024) { throw 'Invalid program table' }
Bounds $b $ph ([long]$phSize*$phCount)
$loads=0
for($i=0;$i -lt $phCount;$i++) {
    $p=$ph+[long]$i*$phSize
    if((U32 $b $p) -ne 1){continue}
    $loads++;$offset=U64 $b ($p+8);$vaddr=U64 $b ($p+16);$align=U64 $b ($p+48)
    if($align -lt 16384 -or ($align -band ($align-1)) -ne 0 -or ($offset % $align) -ne ($vaddr % $align)) { throw 'Rust LOAD segment does not support 16 KiB pages' }
}
if($loads -eq 0){throw 'Rust ELF has no LOAD segments'}
$sh=[long](U64 $b 40);$shSize=U16 $b 58;$shCount=U16 $b 60
if($shSize -lt 64 -or $shCount -lt 1 -or $shCount -gt 8192){throw 'Invalid section table'}
Bounds $b $sh ([long]$shSize*$shCount)
$functions=[Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
for($i=0;$i -lt $shCount;$i++) {
    $s=$sh+[long]$i*$shSize
    if((U32 $b ($s+4)) -ne 11){continue}
    $sym=[long](U64 $b ($s+24));$size=[long](U64 $b ($s+32));$entry=[long](U64 $b ($s+56));$link=U32 $b ($s+40)
    if($entry -ne 24 -or $size%24 -ne 0 -or $link -ge $shCount){throw 'Invalid symbol table'}
    Bounds $b $sym $size
    $strSection=$sh+[long]$link*$shSize
    if((U32 $b ($strSection+4)) -ne 3){throw 'Invalid string table'}
    $str=[long](U64 $b ($strSection+24));$strSize=[long](U64 $b ($strSection+32));Bounds $b $str $strSize
    for($j=0L;$j -lt $size;$j+=24) {
        $at=$sym+$j;$nameOffset=U32 $b $at
        if($nameOffset -ge $strSize){throw 'Invalid symbol offset'}
        if((U16 $b ($at+6)) -eq 0 -or ($b[$at+4] -shr 4) -notin @(1,2) -or ($b[$at+4] -band 15) -ne 2 -or ($b[$at+5] -band 3) -ne 0){continue}
        $start=$str+$nameOffset;$end=$start
        while($end -lt $str+$strSize -and $b[$end] -ne 0 -and $end-$start -le 1024){$end++}
        if($end -ge $str+$strSize -or $end-$start -gt 1024){throw 'Unterminated symbol name'}
        [void]$functions.Add([Text.Encoding]::UTF8.GetString($b,[int]$start,[int]($end-$start)))
    }
}

$required=@('initialize','load','generate','cancel','close')|ForEach-Object{'Java_com_plasticbuild_ripple_GenieXNativeBridge_'+$_}
foreach($name in $required){if(-not $functions.Contains($name)){throw "Missing GenieX JNI export: $name"}}
if(@($functions|Where-Object{$_.StartsWith('Java_') -and $_ -notin $required}).Count){throw 'Unexpected GenieX JNI export'}
$sources=$sourcePaths+@('app/build.gradle.kts','app/geniex-keep.pro','scripts/verify-build59-geniex.ps1','app/src/main/java/com/plasticbuild/ripple/GenieXNativeBridge.kt')
$inputs=@($library,$receiptRow)+@($sources|ForEach-Object{FileRow $_})
$proof=[ordered]@{schema=1;build=59;passed=$true;abi=$Abi;createdUtc=[DateTime]::UtcNow.ToString('o');scope='Static exact compiled-source, ELF64, JNI and 16 KiB alignment gate; independent from Rust inference proof';elf64=$true;alignment16K=$true;jniExportsPassed=$true;releaseOptimized=$true;appRuntimeQualified=($receipt.appRuntimeQualified -eq $true);operatorExecutionProven=$false;inputs=$inputs}
$out=Join-Path $ProjectRoot 'build/geniex-verification-arm64-v8a.json'
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($out))|Out-Null
[IO.File]::WriteAllText($out,($proof|ConvertTo-Json -Depth 8),[Text.UTF8Encoding]::new($false))
Write-Output "BUILD59_GENIEX_STATIC_VERIFICATION=$out"
