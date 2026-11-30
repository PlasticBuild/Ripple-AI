[CmdletBinding()]
param(
    [ValidatePattern('^emulator-[0-9]+$')][string]$Serial = 'emulator-5554',
    [string]$SdkPath,
    [string]$OutputDirectory,
    [string]$ExpectedAppApk,
    [string]$ExpectedTestApk,
    [ValidatePattern('^[A-Za-z][A-Za-z0-9_.]+$')][string]$Package = 'com.plasticbuild.ripple',
    [ValidateRange(60, 3600)][int]$InstrumentationTimeoutSeconds = 1200
)

# A release gate for an already installed app and androidTest APK on a leased AVD.
# This script does not install/build APKs, select a physical device, or contact AI providers.
# Every named case must really execute and pass; adb exit code alone is insufficient.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$repo = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
$testPackage = "$Package.test"
$testClass = 'com.plasticbuild.ripple.ActivationNavigationInstrumentedTest'
$buttonMethods = @(
    'buttonNavigationKeepsPhysicalHomeBackRecentsResponsiveAndHoldOpensBeforeRelease',
    'buttonActivationRestoresAfterRepeatedScreenOffUnlockWithoutReopeningRipple',
    'savedBottomPreviewReachesPhysicalScreenEdgeWhileDefaultTouchAreaProtectsNavigation',
    'customHomeLongPressRegionShortTapLeavesSourceBeforeHoldThreshold',
    'customHomeReleaseAfterAndroidLongPressButBeforeConfiguredHoldStillOpensHomeImmediately',
    'customButtonHomeRegionReachesPhysicalBottomAndHeldCaptureOpensBeforeRelease',
    'dpHeightAndBottomPlacementSurviveOuterInnerDensityTransitionsWithoutReconnectingService'
)
$gestureMethods = @(
    'gestureNavigationKeepsPhysicalBottomAndShowsHeldCaptureBeforeReleaseThenReturnsFullscreenSource',
    'gestureActivationRestoresAfterRepeatedScreenOffUnlockWithoutReopeningRipple',
    'savedBottomPreviewReachesPhysicalScreenEdgeWhileDefaultTouchAreaProtectsNavigation',
    'dpHeightAndBottomPlacementSurviveOuterInnerDensityTransitionsWithoutReconnectingService'
)
$profiles = @('standard', 'large', 'wide-inner')
$expectedGroupCount = $profiles.Count * 2
$expectedCaseCount = $profiles.Count * ($buttonMethods.Count + $gestureMethods.Count)
$utf8 = [Text.UTF8Encoding]::new($false)

function Write-Text([string]$Path, [string]$Value) {
    [IO.File]::WriteAllText($Path, $Value, $script:utf8)
}

function Write-Json([string]$Path, $Value) {
    Write-Text $Path (($Value | ConvertTo-Json -Depth 40) + [Environment]::NewLine)
}

function Quote-NativeArgument([string]$Value) {
    if ($Value.Length -gt 0 -and $Value -notmatch '[\s"]') { return $Value }
    # Windows CommandLineToArgvW quoting for Windows PowerShell 5.1, which has
    # no ProcessStartInfo.ArgumentList. PowerShell 7 uses ArgumentList instead.
    $quoted = [regex]::Replace($Value, '(\\*)"', '$1$1\"')
    $quoted = [regex]::Replace($quoted, '(\\+)$', '$1$1')
    return '"' + $quoted + '"'
}

function Invoke-AdbProcess([string[]]$Arguments, [int]$TimeoutSeconds = 90) {
    $allArguments = @('-s', $script:Serial) + $Arguments
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $script:adb
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    if ($null -ne $info.PSObject.Properties['ArgumentList']) {
        foreach ($argument in $allArguments) { $info.ArgumentList.Add($argument) }
    } else {
        $info.Arguments = ($allArguments | ForEach-Object { Quote-NativeArgument $_ }) -join ' '
    }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        if (-not $process.Start()) { throw 'adb process did not start' }
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $timedOut = -not $process.WaitForExit($TimeoutSeconds * 1000)
        if ($timedOut) { $process.Kill() }
        $process.WaitForExit()
        [pscustomobject]@{
            Arguments = $allArguments
            ExitCode = $process.ExitCode
            TimedOut = $timedOut
            StandardOutput = $stdout.GetAwaiter().GetResult()
            StandardError = $stderr.GetAwaiter().GetResult()
            ElapsedSeconds = [Math]::Round($watch.Elapsed.TotalSeconds, 3)
        }
    } finally { $process.Dispose() }
}

function Invoke-AdbText([string[]]$Arguments, [int]$TimeoutSeconds = 90) {
    $result = Invoke-AdbProcess $Arguments $TimeoutSeconds
    if ($result.TimedOut -or $result.ExitCode -ne 0) {
        throw "adb failed ($($result.ExitCode), timeout=$($result.TimedOut)): $($Arguments -join ' '); $($result.StandardError.Trim()) $($result.StandardOutput.Trim())"
    }
    return $result.StandardOutput
}

function Get-NavigationOverlays([string]$Text) {
    $items = [Collections.Generic.List[object]]::new()
    foreach ($line in ($Text -split '\r?\n')) {
        if ($line.Trim() -match '^\[(?<state>x| )\]\s+(?<name>com\.android\.internal\.systemui\.navbar\.[A-Za-z0-9_.]+)$') {
            $items.Add([pscustomobject]@{ Package = $Matches.name; Enabled = ($Matches.state -ceq 'x') })
        }
    }
    return @($items.ToArray() | Sort-Object Package)
}

function Get-EffectiveDensity([string]$Text) {
    $overrideLines = @($Text -split '\r?\n' | Where-Object { $_ -match '^\s*Override density:' })
    $physicalLines = @($Text -split '\r?\n' | Where-Object { $_ -match '^\s*Physical density:' })
    if ($physicalLines.Count -ne 1 -or $physicalLines[0] -notmatch '^\s*Physical density:\s*([1-9][0-9]*)\s*$') { throw 'Missing, duplicate or malformed physical density' }
    $physicalDensity = [int]$Matches[1]
    if ($overrideLines.Count -gt 1) { throw 'Duplicate density overrides' }
    if ($overrideLines.Count -eq 1) {
        if ($overrideLines[0] -notmatch '^\s*Override density:\s*([1-9][0-9]*)\s*$') { throw 'Malformed density override' }
        return [int]$Matches[1]
    }
    return $physicalDensity
}

function Get-InstalledApk([string]$Name) {
    $paths = @((Invoke-AdbText @('shell', 'pm', 'path', $Name)) -split '\r?\n' | Where-Object { $_.Trim() })
    if ($paths.Count -ne 1 -or $paths[0] -notmatch '^package:(/data/app/[^\s]+/base\.apk)$') {
        throw "Expected one installed base APK for $Name; found: $($paths -join ', ')"
    }
    $path = $Matches[1]
    $hashLine = (Invoke-AdbText @('shell', 'sha256sum', $path)).Trim()
    if ($hashLine -notmatch '^(?<hash>[0-9a-fA-F]{64})\s+') { throw "Missing installed APK SHA256 for $Name" }
    $hash = $Matches.hash.ToLowerInvariant()
    $dump = Invoke-AdbText @('shell', 'dumpsys', 'package', $Name)
    $versionCode = [regex]::Match($dump, '(?m)^\s*versionCode=(\d+)').Groups[1].Value
    $versionName = [regex]::Match($dump, '(?m)^\s*versionName=([^\r\n]+)').Groups[1].Value
    [pscustomobject]@{ Package = $Name; Path = $path; Sha256 = $hash; VersionCode = $versionCode; VersionName = $versionName }
}

function Get-ExpectedApk([string]$Path) {
    if ([string]::IsNullOrWhiteSpace($Path)) { return $null }
    $resolved = (Resolve-Path -LiteralPath $Path).Path
    [pscustomobject]@{ Path = $resolved; Sha256 = (Get-FileHash -LiteralPath $resolved -Algorithm SHA256).Hash.ToLowerInvariant() }
}

function Assert-InstalledIdentity($App, $Tests) {
    if ($App.Sha256 -cne $script:initialApp.Sha256 -or $Tests.Sha256 -cne $script:initialTests.Sha256) {
        throw 'Installed application or test APK changed during the matrix'
    }
    if ($null -ne $script:expectedApp -and $App.Sha256 -cne $script:expectedApp.Sha256) { throw 'Installed application SHA256 differs from ExpectedAppApk' }
    if ($null -ne $script:expectedTests -and $Tests.Sha256 -cne $script:expectedTests.Sha256) { throw 'Installed test SHA256 differs from ExpectedTestApk' }
}

function Get-StrictInstrumentationResult([string]$Text, [string[]]$Methods) {
    $errors = [Collections.Generic.List[string]]::new()
    $expected = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($method in $Methods) { [void]$expected.Add("$script:testClass#$method") }
    $active = [Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
    $seen = [Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
    $attempts = [Collections.Generic.List[object]]::new()
    $declared = [Collections.Generic.HashSet[int]]::new()
    $terminalCodes = [Collections.Generic.List[int]]::new()
    $okCounts = [Collections.Generic.List[int]]::new()
    $block = @{}
    $diagnostics = 0
    $starts = 0
    $terminals = 0
    $lineNumber = 0
    foreach ($line in ($Text -split '\r?\n')) {
        $lineNumber++
        if ($line -match '^INSTRUMENTATION_STATUS: ([^=]+)=(.*)$') {
            $key = $Matches[1]; $value = $Matches[2]
            if ($block.ContainsKey($key)) { $errors.Add("Duplicate status field $key at line $lineNumber") }
            $block[$key] = $value
            continue
        }
        if ($line -match '^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$') {
            $code = [int]$Matches[1]
            if ($block.ContainsKey('numtests')) {
                $count = 0
                if ([int]::TryParse($block.numtests, [ref]$count)) { [void]$declared.Add($count) }
                else { $errors.Add("Invalid numtests at line $lineNumber") }
            }
            if (-not $block.ContainsKey('class') -or -not $block.ContainsKey('test')) {
                if ($code -eq 0 -and -not $block.ContainsKey('class') -and -not $block.ContainsKey('test')) { $diagnostics++ }
                else { $errors.Add("Unnamed/incomplete test status $code at line $lineNumber") }
                $block = @{}
                continue
            }
            $identity = "$($block['class'])#$($block['test'])"
            if (-not $expected.Contains($identity)) { $errors.Add("Unexpected test $identity") }
            if ($code -eq 1) {
                $starts++
                if ($active.ContainsKey($identity) -or $seen.ContainsKey($identity)) { $errors.Add("Duplicate test start $identity") }
                $attempt = [ordered]@{ Class = $block['class']; Test = $block['test']; StartLine = $lineNumber; TerminalLine = $null; TerminalStatus = $null; Passed = $false }
                $active[$identity] = $attempt
                $attempts.Add($attempt)
            } else {
                $terminals++
                if (-not $active.ContainsKey($identity)) { $errors.Add("Terminal status without a unique start: $identity") }
                else {
                    $attempt = $active[$identity]
                    $attempt['TerminalLine'] = $lineNumber; $attempt['TerminalStatus'] = $code; $attempt['Passed'] = ($code -eq 0)
                    [void]$active.Remove($identity)
                    $seen[$identity] = $attempt
                }
                if ($code -ne 0) { $errors.Add("Test failed, errored, skipped or unknown status ($code): $identity") }
            }
            $block = @{}
            continue
        }
        if ($line -match '^INSTRUMENTATION_CODE: (-?\d+)\s*$') {
            $terminalCodes.Add([int]$Matches[1])
            if ($block.Count -ne 0) { $errors.Add('Unterminated status block at instrumentation termination') }
            continue
        }
        if ($line -match '^INSTRUMENTATION_RESULT: (shortMsg|longMsg)=(.+)$' -or
            $line -match '^INSTRUMENTATION_(FAILED|ABORTED):' -or
            $line -match '^\s*(FAILURES!!!|Tests run:)' -or
            $line -match '^INSTRUMENTATION_RESULT: stream=.*(Process crashed|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED)') {
            $errors.Add("Runner failure evidence at line ${lineNumber}: $line")
        }
        $okLine = $line -replace '^INSTRUMENTATION_RESULT: stream=', ''
        if ($okLine -match '^\s*OK\s*\((\d+)\s+tests?\)\s*$') { $okCounts.Add([int]$Matches[1]) }
        if ($line -match '^INSTRUMENTATION_(STATUS_CODE|CODE):' -and
            $line -notmatch '^INSTRUMENTATION_(STATUS_CODE|CODE): -?\d+\s*$') { $errors.Add("Malformed control line $lineNumber") }
    }
    if ($block.Count -ne 0) { $errors.Add('Unterminated final status block') }
    if ($active.Count -ne 0) { $errors.Add("Started tests without terminal result: $($active.Keys -join ', ')") }
    if ($starts -ne $Methods.Count -or $terminals -ne $Methods.Count -or $seen.Count -ne $Methods.Count) {
        $errors.Add("Wrong status counts: expected $($Methods.Count), starts=$starts, terminals=$terminals, distinctCompleted=$($seen.Count)")
    }
    foreach ($identity in $expected) { if (-not $seen.ContainsKey($identity)) { $errors.Add("Missing expected test $identity") } }
    if ($declared.Count -ne 1 -or -not $declared.Contains($Methods.Count)) { $errors.Add('Missing, inconsistent or wrong declared numtests') }
    if ($terminalCodes.Count -ne 1 -or $terminalCodes[0] -ne -1) { $errors.Add('Requires exactly one successful terminal INSTRUMENTATION_CODE: -1') }
    if ($okCounts.Count -ne 1 -or $okCounts[0] -ne $Methods.Count) { $errors.Add('Requires exactly one matching final JUnit OK count') }
    [pscustomobject]@{
        Passed = ($errors.Count -eq 0)
        ExpectedCount = $Methods.Count
        NamedStarts = $starts
        NamedTerminals = $terminals
        DiagnosticStatusBlocksIgnored = $diagnostics
        DeclaredNumtests = @($declared)
        TerminalInstrumentationCodes = @($terminalCodes)
        JunitOkCounts = @($okCounts)
        Attempts = @($attempts.ToArray())
        Errors = @($errors.ToArray())
    }
}

function Get-FreshArtifacts([string]$Folder, [string[]]$Methods, [long]$DeviceStarted, [string]$Mode) {
    $remote = "/sdcard/Android/data/$script:Package/files"
    $external = Join-Path $Folder 'external'
    [void][IO.Directory]::CreateDirectory($external)
    $records = [Collections.Generic.List[object]]::new()
    $validationErrors = [Collections.Generic.List[string]]::new()
    $names = (Invoke-AdbText @('shell', 'ls', '-1', $remote)) -split '\r?\n'
    $methodPattern = ($Methods | ForEach-Object { [regex]::Escape($_) }) -join '|'
    $pattern = '^ripple126-navigation-(?<method>' + $methodPattern + ')(?<suffix>\.json|-[A-Za-z0-9_-]+\.png)$'
    foreach ($name in $names) {
        $name = $name.Trim()
        if ($name -notmatch $pattern) { continue }
        $method = $Matches.method
        $mtime = [long](Invoke-AdbText @('shell', 'stat', '-c', '%Y', "$remote/$name")).Trim()
        if ($mtime -lt $DeviceStarted) { continue } # Includes stale *-held-unverified.png from previous runs.
        $local = Join-Path $external $name
        [void](Invoke-AdbText @('pull', "$remote/$name", $local))
        $records.Add([pscustomobject]@{
            Name = $name; Test = $method; DeviceModifiedEpochSeconds = $mtime
            Bytes = (Get-Item -LiteralPath $local).Length
            Sha256 = (Get-FileHash -LiteralPath $local -Algorithm SHA256).Hash.ToLowerInvariant()
            ReportPassed = $false; ReportPassedDeclared = $false; ReportSelector = $null; ReportMode = $null
        })
    }
    foreach ($method in $Methods) {
        $name = "ripple126-navigation-$method.json"
        $matches = @($records | Where-Object Name -CEQ $name)
        if ($matches.Count -ne 1) { $validationErrors.Add("Missing fresh JSON report for $method"); continue }
        try {
            $json = Get-Content -LiteralPath (Join-Path $external $name) -Raw | ConvertFrom-Json
            $selector = $json.PSObject.Properties['selector']
            $passed = $json.PSObject.Properties['passed']
            $actualMode = $json.PSObject.Properties['mode']
            if ($null -ne $selector) { $matches[0].ReportSelector = $selector.Value }
            if ($null -ne $passed) {
                $matches[0].ReportPassedDeclared = $true
                $matches[0].ReportPassed = ($passed.Value -is [bool] -and $passed.Value -eq $true)
            }
            if ($null -ne $actualMode) { $matches[0].ReportMode = $actualMode.Value }
            if ($null -eq $selector -or $selector.Value -cne $method -or -not $matches[0].ReportPassed) {
                $validationErrors.Add("Fresh test report did not declare passed for $method (failed/incomplete reports and PNGs retained)")
            }
            $expectedMode = if ($Mode -ceq 'threebutton') { 'buttons' } else { 'gestures' }
            if ($null -eq $actualMode -or $actualMode.Value -cne $expectedMode) { $validationErrors.Add("Fresh test report has missing/wrong actual navigation mode for $method") }
        } catch { $validationErrors.Add("Invalid fresh JSON report for ${method}: $($_.Exception.Message)") }
    }
    [pscustomobject]@{ Records = @($records.ToArray()); ValidationErrors = @($validationErrors.ToArray()) }
}

function Invoke-MatrixGroup([string]$Profile, [string]$Mode) {
    $folder = Join-Path $script:output "$Profile-$Mode"
    [void][IO.Directory]::CreateDirectory($folder)
    $methods = if ($Mode -ceq 'threebutton') { $script:buttonMethods } else { $script:gestureMethods }
    $execution = [ordered]@{
        Profile = $Profile; Mode = $Mode; Selectors = @($methods); TestClass = $script:testClass
        StartedUtc = [DateTime]::UtcNow.ToString('o'); Passed = $false
        DeviceStartedEpochSeconds = $null; AdbExit = $null; TimedOut = $false
        InstalledAppBefore = $null; InstalledTestsBefore = $null; InstalledAppAfter = $null; InstalledTestsAfter = $null
        ElapsedSeconds = $null; StrictResult = $null; Artifacts = @(); Errors = @()
    }
    try {
        if ($Profile -ceq 'large') {
            [void](Invoke-AdbText @('shell', 'wm', 'size', '1440x3120'))
            [void](Invoke-AdbText @('shell', 'wm', 'density', '560'))
        } elseif ($Profile -ceq 'wide-inner') {
            [void](Invoke-AdbText @('shell', 'wm', 'size', '2160x1920'))
            [void](Invoke-AdbText @('shell', 'wm', 'density', '420'))
        } else {
            [void](Invoke-AdbText @('shell', 'wm', 'size', 'reset'))
            [void](Invoke-AdbText @('shell', 'wm', 'density', 'reset'))
        }
        $modePackage = "com.android.internal.systemui.navbar.$Mode"
        [void](Invoke-AdbText @('shell', 'cmd', 'overlay', 'enable-exclusive', '--category', $modePackage))
        Start-Sleep -Seconds 3
        [void](Invoke-AdbText @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'))
        [void](Invoke-AdbText @('shell', 'wm', 'dismiss-keyguard'))
        $size = Invoke-AdbText @('shell', 'wm', 'size')
        $density = Invoke-AdbText @('shell', 'wm', 'density')
        $overlays = Invoke-AdbText @('shell', 'cmd', 'overlay', 'list')
        Write-Text (Join-Path $folder 'display-size.txt') $size
        Write-Text (Join-Path $folder 'display-density.txt') $density
        Write-Text (Join-Path $folder 'overlays.txt') $overlays
        if (@(Get-NavigationOverlays $overlays | Where-Object { $_.Package -ceq $modePackage -and $_.Enabled }).Count -ne 1) { throw "Actual navigation overlay $modePackage is not enabled" }
        $effectiveDensity = Get-EffectiveDensity $density
        $execution['ActualDensityDpi'] = $effectiveDensity
        if ($Profile -ceq 'large' -and ($size -notmatch 'Override size: 1440x3120' -or $effectiveDensity -ne 560)) { throw 'Large display size/density was not applied' }
        if ($Profile -ceq 'wide-inner' -and ($size -notmatch 'Override size: 2160x1920' -or $effectiveDensity -ne 420)) { throw 'Wide inner-display size/density was not applied' }
        if ($Profile -ceq 'standard' -and ($size -match 'Override size:' -or $density -match 'Override density:')) { throw 'Standard display must use the physical AVD size/density without overrides' }
        $execution['InstalledAppBefore'] = Get-InstalledApk $script:Package
        $execution['InstalledTestsBefore'] = Get-InstalledApk $script:testPackage
        Assert-InstalledIdentity $execution.InstalledAppBefore $execution.InstalledTestsBefore
        # Cross a device-clock second before starting. Every pre-existing report
        # is strictly older, even when a previous run ended within this second.
        $deviceStart = [long](Invoke-AdbText @('shell', 'date', '+%s')).Trim() + 1
        $clockDeadline = [DateTime]::UtcNow.AddSeconds(10)
        while ([long](Invoke-AdbText @('shell', 'date', '+%s')).Trim() -lt $deviceStart) {
            if ([DateTime]::UtcNow -gt $clockDeadline) { throw 'Device clock did not advance; fresh artifact timestamps cannot be established' }
            Start-Sleep -Milliseconds 100
        }
        $execution['DeviceStartedEpochSeconds'] = $deviceStart
        $selectors = ($methods | ForEach-Object { "$script:testClass#$_" }) -join ','
        $arguments = @('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', $selectors,
            '-e', 'navigationOverlay', 'true', "$script:testPackage/androidx.test.runner.AndroidJUnitRunner")
        $run = Invoke-AdbProcess $arguments $script:InstrumentationTimeoutSeconds
        Write-Text (Join-Path $folder 'instrumentation.log') $run.StandardOutput
        Write-Text (Join-Path $folder 'instrumentation.stderr.log') $run.StandardError
        $execution['CommandArguments'] = $run.Arguments
        $execution['AdbExit'] = $run.ExitCode; $execution['TimedOut'] = $run.TimedOut; $execution['ElapsedSeconds'] = $run.ElapsedSeconds
        if ($run.TimedOut) { [void](Invoke-AdbText @('shell', 'am', 'force-stop', $script:Package)) }
        $execution['StrictResult'] = Get-StrictInstrumentationResult $run.StandardOutput $methods
        try {
            $fresh = Get-FreshArtifacts $folder $methods $deviceStart $Mode
            $execution['Artifacts'] = @($fresh.Records)
            $execution['Errors'] += @($fresh.ValidationErrors)
        }
        catch { $execution['Errors'] += $_.Exception.Message }
        $execution['InstalledAppAfter'] = Get-InstalledApk $script:Package
        $execution['InstalledTestsAfter'] = Get-InstalledApk $script:testPackage
        Assert-InstalledIdentity $execution.InstalledAppAfter $execution.InstalledTestsAfter
        if ($run.TimedOut -or $run.ExitCode -ne 0) { $execution['Errors'] += "adb execution failed: exit=$($run.ExitCode), timeout=$($run.TimedOut)" }
        $execution['Errors'] += @($execution.StrictResult.Errors)
        $execution['Passed'] = ($execution.Errors.Count -eq 0 -and $execution.StrictResult.Passed)
    } catch { $execution['Errors'] += $_.Exception.Message }
    finally {
        $execution['FinishedUtc'] = [DateTime]::UtcNow.ToString('o')
        Write-Json (Join-Path $folder 'execution.json') $execution
        $script:groups.Add([pscustomobject]$execution)
    }
    if (-not $execution.Passed) { throw "$Profile/$Mode release gate failed; inspect $folder\execution.json and instrumentation.log" }
    Write-Host "$Profile/$Mode passed: $($methods.Count) executed cases"
}

# Resolve adb from explicit SDK, standard Android SDK variables, PATH, then the
# normal per-user Windows SDK location. No machine-specific path is embedded.
$sdkCandidates = @($SdkPath, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)
$adb = $null
foreach ($candidate in $sdkCandidates) {
    if ([string]::IsNullOrWhiteSpace($candidate)) { continue }
    $path = Join-Path $candidate 'platform-tools/adb.exe'
    if (Test-Path -LiteralPath $path -PathType Leaf) { $adb = (Resolve-Path -LiteralPath $path).Path; break }
}
if ($null -eq $adb) {
    $command = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($null -eq $command) { $command = Get-Command adb -ErrorAction SilentlyContinue }
    if ($null -ne $command) { $adb = $command.Source }
}
if ($null -eq $adb -and -not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
    $path = Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe'
    if (Test-Path -LiteralPath $path -PathType Leaf) { $adb = (Resolve-Path -LiteralPath $path).Path }
}
if ($null -eq $adb) { throw 'adb not found. Pass -SdkPath or set ANDROID_HOME/ANDROID_SDK_ROOT or PATH.' }
if ((Invoke-AdbText @('get-state')).Trim() -cne 'device') { throw 'The explicit emulator serial is not connected' }
if ((Invoke-AdbText @('shell', 'getprop', 'ro.kernel.qemu')).Trim() -cne '1') { throw 'This release gate requires a synthetic emulator; physical devices are refused' }
if ((Invoke-AdbText @('shell', 'getprop', 'sys.boot_completed')).Trim() -cne '1') { throw 'Emulator boot is incomplete' }
$sdk = [int](Invoke-AdbText @('shell', 'getprop', 'ro.build.version.sdk')).Trim()
if ($sdk -lt 30) { throw 'Activation capture/navigation regression tests require Android API 30 or newer' }
$expectedApp = Get-ExpectedApk $ExpectedAppApk
$expectedTests = Get-ExpectedApk $ExpectedTestApk
$initialApp = Get-InstalledApk $Package
$initialTests = Get-InstalledApk $testPackage
Assert-InstalledIdentity $initialApp $initialTests
if ([string]::IsNullOrWhiteSpace($OutputDirectory)) {
    $OutputDirectory = Join-Path $repo ("build/activation-navigation/" + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ') + '-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
}
$output = [IO.Path]::GetFullPath($OutputDirectory)
if ((Test-Path -LiteralPath $output) -and @(Get-ChildItem -LiteralPath $output -Force).Count -gt 0) { throw 'OutputDirectory must be new or empty; previous evidence is never silently reused' }
[void][IO.Directory]::CreateDirectory($output)
$originalSize = Invoke-AdbText @('shell', 'wm', 'size')
$originalDensity = Invoke-AdbText @('shell', 'wm', 'density')
$originalOverlays = Invoke-AdbText @('shell', 'cmd', 'overlay', 'list')
$originalNavigation = @(Get-NavigationOverlays $originalOverlays)
foreach ($mode in @('threebutton', 'gestural')) {
    if (@($originalNavigation | Where-Object Package -CEQ "com.android.internal.systemui.navbar.$mode").Count -ne 1) { throw "Required real $mode navigation overlay is unavailable on this AVD" }
}
Write-Text (Join-Path $output 'original-display-size.txt') $originalSize
Write-Text (Join-Path $output 'original-display-density.txt') $originalDensity
Write-Text (Join-Path $output 'original-overlays.txt') $originalOverlays
$sourcePaths = [Collections.Generic.List[string]]::new()
Get-ChildItem -LiteralPath (Join-Path $repo 'app/src') -Recurse -File | ForEach-Object { $sourcePaths.Add($_.FullName) }
foreach ($relative in @('build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'app/build.gradle.kts', 'scripts/test-activation-navigation.ps1')) {
    $path = Join-Path $repo $relative
    if (Test-Path -LiteralPath $path -PathType Leaf) { $sourcePaths.Add([IO.Path]::GetFullPath($path)) }
}
$sourceInventory = @($sourcePaths | Sort-Object -Unique | ForEach-Object {
    [pscustomobject]@{ Path = $_.Substring($repo.Length + 1).Replace('\', '/'); Bytes = (Get-Item -LiteralPath $_).Length; Sha256 = (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash.ToLowerInvariant() }
})
Write-Json (Join-Path $output 'source-inventory.json') $sourceInventory
$environment = [ordered]@{
    Serial = $Serial; Adb = $adb; Api = $sdk
    Release = (Invoke-AdbText @('shell', 'getprop', 'ro.build.version.release')).Trim()
    Model = (Invoke-AdbText @('shell', 'getprop', 'ro.product.model')).Trim()
    Abi = (Invoke-AdbText @('shell', 'getprop', 'ro.product.cpu.abi')).Trim()
    InstalledApp = $initialApp; InstalledTests = $initialTests
    ExpectedApp = $expectedApp; ExpectedTests = $expectedTests
    SourceInventorySha256 = (Get-FileHash -LiteralPath (Join-Path $output 'source-inventory.json') -Algorithm SHA256).Hash.ToLowerInvariant()
    Scope = 'Installed APK hashes are verified before/after each group and against optional expected APK files. Source inventory captures this checkout; these hashes alone do not prove APK build derivation. Large logical geometry is not Samsung firmware emulation. No physical device is selected.'
}
Write-Json (Join-Path $output 'environment.json') $environment
$groups = [Collections.Generic.List[object]]::new()
$gateFailure = $null
$restoration = [ordered]@{ Attempted = $false; Passed = $false; Errors = @() }
try {
    foreach ($profile in $profiles) {
        foreach ($mode in @('threebutton', 'gestural')) { Invoke-MatrixGroup $profile $mode }
    }
} catch { $gateFailure = $_.Exception.Message }
finally {
    $restoration['Attempted'] = $true
    $sizeArgument = if ($originalSize -match 'Override size:\s*(\d+x\d+)') { $Matches[1] } else { 'reset' }
    $densityArgument = if ($originalDensity -match 'Override density:\s*(\d+)') { $Matches[1] } else { 'reset' }
    try { [void](Invoke-AdbText @('shell', 'wm', 'size', $sizeArgument)) }
    catch { $restoration['Errors'] += "Restore display size: $($_.Exception.Message)" }
    try { [void](Invoke-AdbText @('shell', 'wm', 'density', $densityArgument)) }
    catch { $restoration['Errors'] += "Restore display density: $($_.Exception.Message)" }
    try {
        # Disable changed navigation overlays, then restore the exact original
        # enabled set. Other overlay categories are never altered.
        $currentNavigation = @(Get-NavigationOverlays (Invoke-AdbText @('shell', 'cmd', 'overlay', 'list')))
        foreach ($item in $currentNavigation) {
            $wasEnabled = @($originalNavigation | Where-Object { $_.Package -ceq $item.Package -and $_.Enabled }).Count -eq 1
            if ($item.Enabled -and -not $wasEnabled) {
                try { [void](Invoke-AdbText @('shell', 'cmd', 'overlay', 'disable', $item.Package)) }
                catch { $restoration['Errors'] += "Disable changed navigation overlay $($item.Package): $($_.Exception.Message)" }
            }
        }
        foreach ($item in $originalNavigation) {
            if ($item.Enabled) {
                try { [void](Invoke-AdbText @('shell', 'cmd', 'overlay', 'enable', $item.Package)) }
                catch { $restoration['Errors'] += "Enable original navigation overlay $($item.Package): $($_.Exception.Message)" }
            }
        }
    } catch { $restoration['Errors'] += "Read/restore navigation overlays: $($_.Exception.Message)" }
    try {
        Start-Sleep -Seconds 2
        $afterSize = Invoke-AdbText @('shell', 'wm', 'size')
        $afterDensity = Invoke-AdbText @('shell', 'wm', 'density')
        $afterOverlays = Invoke-AdbText @('shell', 'cmd', 'overlay', 'list')
        Write-Text (Join-Path $output 'restored-display-size.txt') $afterSize
        Write-Text (Join-Path $output 'restored-display-density.txt') $afterDensity
        Write-Text (Join-Path $output 'restored-overlays.txt') $afterOverlays
        $afterNavigation = @(Get-NavigationOverlays $afterOverlays)
        $restoration['SizeBefore'] = $originalSize.Trim(); $restoration['SizeAfter'] = $afterSize.Trim()
        $restoration['DensityBefore'] = $originalDensity.Trim(); $restoration['DensityAfter'] = $afterDensity.Trim()
        $restoration['NavigationBefore'] = $originalNavigation; $restoration['NavigationAfter'] = $afterNavigation
        if ($originalSize.Trim() -cne $afterSize.Trim()) { $restoration['Errors'] += 'Original wm size was not restored exactly' }
        if ($originalDensity.Trim() -cne $afterDensity.Trim()) { $restoration['Errors'] += 'Original wm density was not restored exactly' }
        if (($originalNavigation | ConvertTo-Json -Compress) -cne ($afterNavigation | ConvertTo-Json -Compress)) { $restoration['Errors'] += 'Original navigation overlay enabled set was not restored exactly' }
    } catch { $restoration['Errors'] += $_.Exception.Message }
    $restoration['Passed'] = ($restoration.Errors.Count -eq 0)
    $passedCases = 0
    foreach ($group in $groups) { if ($group.Passed) { $passedCases += $group.Selectors.Count } }
    $summary = [ordered]@{
        Schema = 1; FinishedUtc = [DateTime]::UtcNow.ToString('o'); OutputDirectory = $output
        ExpectedGroupCount = $expectedGroupCount; ExpectedExecutedCases = $expectedCaseCount; PassedExecutedCases = $passedCases
        AllGroupsPassed = ($groups.Count -eq $expectedGroupCount -and @($groups | Where-Object { -not $_.Passed }).Count -eq 0)
        Passed = ($null -eq $gateFailure -and $groups.Count -eq $expectedGroupCount -and $passedCases -eq $expectedCaseCount -and $restoration.Passed)
        Failure = $gateFailure; Groups = @($groups.ToArray()); Restoration = $restoration; Environment = $environment
    }
    Write-Json (Join-Path $output 'matrix-summary.json') $summary
}
if ($null -ne $gateFailure) { throw "$gateFailure (matrix-summary.json retains results and restoration status)" }
if (-not $restoration.Passed) { throw "Emulator restoration failed: $($restoration.Errors -join '; ')" }
Write-Host "Activation navigation release gate passed: $expectedCaseCount executed cases; original display/navigation restored. Evidence: $output"
