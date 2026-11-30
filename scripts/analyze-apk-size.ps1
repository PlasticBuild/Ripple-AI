param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [string]$Baseline,
    [string]$BuildToolsPath,
    [string]$OutputJson
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (-not ('RippleApkDexClasses' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Text;
public static class RippleApkDexClasses {
    public static string[] Read(byte[] dex) {
        if (dex.Length < 112 || Encoding.ASCII.GetString(dex, 0, 4) != "dex\n")
            throw new InvalidOperationException("Expected a standard DEX file");
        int strings = checked((int)BitConverter.ToUInt32(dex, 56));
        int stringOffset = checked((int)BitConverter.ToUInt32(dex, 60));
        int types = checked((int)BitConverter.ToUInt32(dex, 64));
        int typeOffset = checked((int)BitConverter.ToUInt32(dex, 68));
        int classes = checked((int)BitConverter.ToUInt32(dex, 96));
        int classOffset = checked((int)BitConverter.ToUInt32(dex, 100));
        var result = new List<string>(classes);
        for (int i = 0; i < classes; i++) {
            uint type = BitConverter.ToUInt32(dex, checked(classOffset + i * 32));
            if (type >= types) throw new InvalidOperationException("Invalid DEX class type");
            uint index = BitConverter.ToUInt32(dex, checked(typeOffset + (int)type * 4));
            if (index >= strings) throw new InvalidOperationException("Invalid DEX class string");
            int cursor = checked((int)BitConverter.ToUInt32(dex, checked(stringOffset + (int)index * 4)));
            int lengthBytes = 0;
            while ((dex[cursor++] & 128) != 0) {
                if (++lengthBytes > 4) throw new InvalidOperationException("Invalid DEX string length");
            }
            int start = cursor;
            while (dex[cursor] != 0) cursor++;
            result.Add(Encoding.UTF8.GetString(dex, start, cursor - start));
        }
        return result.ToArray();
    }
}
'@
}

function Get-ClassGroup([string]$Descriptor) {
    switch -Regex ($Descriptor) {
        '^Landroidx/compose/material/icons/' { return 'Material icons' }
        '^Lcom/tom_roush/pdfbox/' { return 'PDFBox' }
        '^Lorg/bouncycastle/' { return 'Bouncy Castle' }
        '^Lcom/google/(mlkit|android/gms/internal/mlkit)' { return 'ML Kit' }
        '^Lorg/maplibre/' { return 'MapLibre' }
        '^Lcom/plasticbuild/ripple/|^Lcom/plasticbuild/ripple/' { return 'Ripple' }
        '^Landroidx/' { return 'Other AndroidX' }
        default { return 'Other libraries' }
    }
}

function Get-ApkReport([string]$Path) {
    $resolved = (Resolve-Path -LiteralPath $Path).Path
    $metadata = $null
    if ($BuildToolsPath) {
        $badging = @(& (Join-Path $BuildToolsPath 'aapt2.exe') dump badging $resolved)
        if ($LASTEXITCODE -ne 0) { throw "Could not inspect APK manifest: $resolved" }
        $certs = @(& (Join-Path $BuildToolsPath 'apksigner.bat') verify --print-certs $resolved)
        if ($LASTEXITCODE -ne 0) { throw "APK signature verification failed: $resolved" }
        $metadata = [pscustomobject]@{
            Package = $badging | Where-Object { $_.StartsWith('package:') } | Select-Object -First 1
            Debuggable = @($badging | Where-Object { $_ -eq 'application-debuggable' }).Count -gt 0
            CertificateSha256 = @($certs | Where-Object { $_ -match 'certificate SHA-256 digest:' } | ForEach-Object { ($_ -split ': ', 2)[1] })
        }
    }
    $archive = [IO.Compression.ZipFile]::OpenRead($resolved)
    try {
        $entries = @($archive.Entries | Where-Object { $_.Name } | ForEach-Object {
            $name = $_.FullName
            $group = if ($name -match '^classes(?:\d+)?\.dex$') { 'DEX' }
                elseif ($name.StartsWith('assets/')) { 'Assets' }
                elseif ($name.StartsWith('lib/')) { 'Native libraries' }
                elseif ($name.StartsWith('res/') -or $name -eq 'resources.arsc') { 'Android resources' }
                else { 'Other entries' }
            [pscustomobject]@{ Name = $name; Group = $group; Bytes = $_.Length; CompressedBytes = $_.CompressedLength }
        })
        $classes = @($archive.Entries | Where-Object { $_.FullName -match '^classes(?:\d+)?\.dex$' } | ForEach-Object {
            $inputStream = $_.Open()
            $buffer = New-Object IO.MemoryStream
            try {
                $inputStream.CopyTo($buffer)
                [RippleApkDexClasses]::Read($buffer.ToArray())
            } finally { $buffer.Dispose(); $inputStream.Dispose() }
        })
        $groups = @($entries | Group-Object Group | ForEach-Object {
            [pscustomobject]@{ Group = $_.Name; Entries = $_.Count;
                Bytes = ($_.Group | Measure-Object Bytes -Sum).Sum;
                CompressedBytes = ($_.Group | Measure-Object CompressedBytes -Sum).Sum }
        } | Sort-Object CompressedBytes -Descending)
        $assets = @($entries | Where-Object Group -eq 'Assets' | Group-Object { ($_.Name -split '/')[1] } | ForEach-Object {
            [pscustomobject]@{ Group = $_.Name; Entries = $_.Count;
                Bytes = ($_.Group | Measure-Object Bytes -Sum).Sum;
                CompressedBytes = ($_.Group | Measure-Object CompressedBytes -Sum).Sum }
        } | Sort-Object CompressedBytes -Descending)
        $classCounts = @($classes | Group-Object { Get-ClassGroup $_ } | ForEach-Object {
            [pscustomobject]@{ Group = $_.Name; Classes = $_.Count }
        } | Sort-Object Classes -Descending)
        [pscustomobject]@{
            Path = $resolved
            ApkBytes = (Get-Item -LiteralPath $resolved).Length
            ContainerBytes = (Get-Item -LiteralPath $resolved).Length - ($entries | Measure-Object CompressedBytes -Sum).Sum
            Sha256 = (Get-FileHash -LiteralPath $resolved -Algorithm SHA256).Hash.ToLowerInvariant()
            Abis = @($entries | Where-Object Group -eq 'Native libraries' | ForEach-Object { ($_.Name -split '/')[1] } | Sort-Object -Unique)
            Metadata = $metadata
            Groups = $groups
            Assets = $assets
            ClassCounts = $classCounts
            Entries = $entries
        }
    } finally { $archive.Dispose() }
}

$current = Get-ApkReport $Apk
$comparison = if ($Baseline) { Get-ApkReport $Baseline } else { $null }
$report = [ordered]@{ Current = $current }
if ($comparison) {
    $report.Baseline = $comparison
    $report.SameAbis = [string]::Join(',', $current.Abis) -eq [string]::Join(',', $comparison.Abis)
    $baselineEntries = @{}
    foreach ($entry in $comparison.Entries) { $baselineEntries[$entry.Name] = $entry }
    $currentEntries = @{}
    foreach ($entry in $current.Entries) { $currentEntries[$entry.Name] = $entry }
    $report.EntryDeltas = @(@($baselineEntries.Keys) + @($currentEntries.Keys) | Sort-Object -Unique | ForEach-Object {
        $before = $baselineEntries[$_]
        $after = $currentEntries[$_]
        [pscustomobject]@{ Name = $_;
            BaselineCompressedBytes = if ($before) { $before.CompressedBytes } else { 0 };
            CurrentCompressedBytes = if ($after) { $after.CompressedBytes } else { 0 };
            CompressedDelta = $(if ($after) { $after.CompressedBytes } else { 0 }) - $(if ($before) { $before.CompressedBytes } else { 0 }) }
    } | Sort-Object CompressedDelta -Descending)
}
if ($OutputJson) { $report | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $OutputJson -Encoding UTF8 }
[pscustomobject]@{ Path = $current.Path; Bytes = $current.ApkBytes; ContainerBytes = $current.ContainerBytes; Abis = $current.Abis -join ', '; Sha256 = $current.Sha256 }
$current.Groups | Format-Table -AutoSize
$current.ClassCounts | Format-Table -AutoSize
if ($comparison) {
    [pscustomobject]@{ BaselinePath = $comparison.Path; BaselineBytes = $comparison.ApkBytes;
        ApkDelta = $current.ApkBytes - $comparison.ApkBytes; SameAbis = $report.SameAbis }
    $report.EntryDeltas | Select-Object -First 25 | Format-Table -AutoSize
}
