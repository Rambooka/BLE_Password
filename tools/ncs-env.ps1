# Set the NCS v3.0.2 build environment for BLE_Password (a freestanding app,
# outside the NCS workspace). Dot-source it, don't run it:
#
#     . .\tools\ncs-env.ps1
#
# Then `west`, `clang-tidy`, etc. work in that shell. Mirrors the toolchain's
# own environment.json plus the freestanding-app vars (ZEPHYR_BASE /
# WEST_TOPDIR) and C:\Tools (legacy nrfutil) from CLAUDE.md.
#
# If the SDK moves, override the locations before dot-sourcing:
#     $env:NCS_TOOLCHAIN = 'C:\ncs\toolchains\<id>'; $env:NCS_BASE = 'C:\ncs\vX.Y.Z'

$ncsToolchain = if ($env:NCS_TOOLCHAIN) { $env:NCS_TOOLCHAIN } else { 'C:\ncs\toolchains\0b393f9e1b' }
$ncsBase      = if ($env:NCS_BASE)      { $env:NCS_BASE }      else { 'C:\ncs\v3.0.2' }

if (-not (Test-Path $ncsToolchain)) { throw "NCS toolchain not found: $ncsToolchain (set `$env:NCS_TOOLCHAIN)" }
if (-not (Test-Path $ncsBase))      { throw "NCS base not found: $ncsBase (set `$env:NCS_BASE)" }

# PATH prepend (relative to the toolchain root) — from environment.json.
$prepend = @(
    '.', 'mingw64/bin', 'bin', 'opt/bin', 'opt/bin/Scripts',
    'opt/nanopb/generator-bin',
    'opt/zephyr-sdk/arm-zephyr-eabi/bin',
    'opt/zephyr-sdk/riscv64-zephyr-elf/bin'
) | ForEach-Object { Join-Path $ncsToolchain $_ }

$env:PATH = ($prepend -join ';') + ';C:\Tools;' + $env:PATH
$env:PYTHONPATH = (@('opt/bin', 'opt/bin/Lib', 'opt/bin/Lib/site-packages') |
    ForEach-Object { Join-Path $ncsToolchain $_ }) -join ';'
$env:ZEPHYR_TOOLCHAIN_VARIANT = 'zephyr'
$env:ZEPHYR_SDK_INSTALL_DIR   = Join-Path $ncsToolchain 'opt/zephyr-sdk'
$env:ZEPHYR_BASE = Join-Path $ncsBase 'zephyr'
$env:WEST_TOPDIR = $ncsBase

Write-Host "NCS env ready (toolchain=$ncsToolchain, base=$ncsBase)"
