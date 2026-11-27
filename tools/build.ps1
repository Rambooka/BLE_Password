<#
.SYNOPSIS
    Build the BLE_Password firmware for both dongle boards (or one).

.DESCRIPTION
    Sets the NCS v3.0.2 environment via tools\ncs-env.ps1, then runs `west build`
    with --sysbuild (MCUboot). Outputs land in build_nRF52840\ and build_mdbt50q\.
    Run tools\lint.ps1 afterwards (clang-tidy reuses each build's compile DB).

.EXAMPLE
    pwsh -File tools\build.ps1                # both boards, pristine (-p always)

.EXAMPLE
    pwsh -File tools\build.ps1 -Board dongle  # official nRF52840 dongle only

.EXAMPLE
    pwsh -File tools\build.ps1 -NoPristine    # incremental (faster, -p auto)
#>
[CmdletBinding()]
param(
    [ValidateSet('both', 'dongle', 'mdbt50q')]
    [string]$Board = 'both',
    [switch]$NoPristine
)
$ErrorActionPreference = 'Stop'

$repo = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'ncs-env.ps1')
Set-Location $repo

$pristine = if ($NoPristine) { 'auto' } else { 'always' }

function Build-Board($boardId, $dir) {
    Write-Host "=== Building $boardId -> $dir (-p $pristine) ==="
    & west build -b $boardId -d $dir -p $pristine --sysbuild .
    if ($LASTEXITCODE -ne 0) { throw "$boardId build failed (exit $LASTEXITCODE)" }
}

if ($Board -in 'both', 'dongle')  { Build-Board 'nrf52840dongle/nrf52840' 'build_nRF52840' }
if ($Board -in 'both', 'mdbt50q') { Build-Board 'nrf52840dk/nrf52840'     'build_mdbt50q'  }

Write-Host "=== BUILD OK ==="
