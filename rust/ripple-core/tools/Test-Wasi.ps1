param(
    [Parameter(Mandatory=$true)][string]$Node,
    [string]$CargoHome,
    [string]$RustupHome
)
$ErrorActionPreference = 'Stop'
$project = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if (-not $CargoHome) { $CargoHome = [System.IO.Path]::GetFullPath((Join-Path $project '../tooling/rust56-cargo')) }
if (-not $RustupHome) { $RustupHome = [System.IO.Path]::GetFullPath((Join-Path $project '../tooling/rust56-rustup')) }
$Node = (Resolve-Path -LiteralPath $Node).Path
$cargo = Join-Path $CargoHome 'bin/cargo.exe'
if (-not (Test-Path -LiteralPath $cargo) -or -not (Test-Path -LiteralPath (Join-Path $RustupHome 'toolchains/1.99.0-x86_64-pc-windows-msvc/lib/rustlib/wasm32-wasip1'))) {
    throw 'Provision the documented isolated Rust1.99.0/wasip1 toolchain first. This script does not install anything.'
}
$keys = @('CARGO_HOME','RUSTUP_HOME','RUSTC','RUSTDOC','CARGO_TARGET_WASM32_WASIP1_RUNNER')
$previous = @{}
foreach ($key in $keys) { $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process') }
try {
    $env:CARGO_HOME = $CargoHome
    $env:RUSTUP_HOME = $RustupHome
    $env:RUSTC = Join-Path $CargoHome 'bin/rustc.exe'
    $env:RUSTDOC = Join-Path $CargoHome 'bin/rustdoc.exe'
    $env:CARGO_TARGET_WASM32_WASIP1_RUNNER = $null
    # Cargo's environment runner string does not preserve quoted paths. An explicit
    # TOML array keeps the executable and script as two arguments, including spaces.
    $runnerConfig = 'target.wasm32-wasip1.runner=' + (ConvertTo-Json -InputObject @($Node, (Join-Path $PSScriptRoot 'run-wasi.mjs')) -Compress)
    Push-Location -LiteralPath $project
    try {
        & $cargo --config $runnerConfig test --locked --offline --jobs 1 --target wasm32-wasip1 -- --test-threads=1
        if ($LASTEXITCODE -ne 0) { throw "Rust WASI tests failed with exit $LASTEXITCODE" }
    } finally { Pop-Location }
} finally {
    foreach ($key in $keys) {
        if ($null -eq $previous[$key]) {
            if (Test-Path -LiteralPath "Env:$key") { Remove-Item -LiteralPath "Env:$key" }
        } else {
            [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
        }
    }
}
