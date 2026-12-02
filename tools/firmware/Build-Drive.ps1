# Builds firmware/sen0325-drive (v0.8-DRIVE) into a RAM-only .uf2 for the app.
# Tools in %USERPROFILE%\.tagalong-tools\pico (see firmware/README_ZH.md). pioasm/picotool are not used.
$ErrorActionPreference = 'Stop'
$T = Join-Path $env:USERPROFILE '.tagalong-tools\pico'
$env:PICO_SDK_PATH = Join-Path $T 'pico-sdk'
$env:PICO_TOOLCHAIN_PATH = Join-Path $T 'armgcc'
$env:Path = (Join-Path $T 'armgcc\bin') + ';' + (Join-Path $T 'ninja') + ';' + (Join-Path $T 'cmake\cmake-3.31.6-windows-x86_64\bin') + ';' + $env:Path
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$src = Join-Path $root 'firmware\sen0325-drive'
$build = Join-Path $T 'build-v08'
cmake -S $src -B $build -G Ninja -DPICO_BOARD=pico -DPICO_NO_FLASH=ON -DCMAKE_BUILD_TYPE=Debug
if ($LASTEXITCODE -ne 0) { throw 'CMake configuration failed.' }
cmake --build $build --parallel 4
if ($LASTEXITCODE -ne 0) { throw 'Compilation failed.' }
$elf = Join-Path $build 'sen0325_setup.elf'
python -I (Join-Path $PSScriptRoot 'check_pio.py') $elf
$out = Join-Path $root 'firmware\sen0325_setup-v0.8-DRIVE-RAM'
Copy-Item $elf "$out.elf" -Force
python -I (Join-Path $PSScriptRoot 'elf2uf2_ram.py') $elf "$out.uf2"
if ($LASTEXITCODE -ne 0) { throw 'UF2 conversion failed.' }
Write-Host ("SHA-256 " + (Get-FileHash "$out.uf2").Hash.ToLower() + "  (update usb/PicoBoot.kt and copy to app/src/main/assets)")
