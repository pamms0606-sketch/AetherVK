#!/bin/bash
# AetherVK - Sprint 0: recoge capacidades Vulkan de cada driver (solo lectura).
# Uso: cd ~/Downloads/AetherVK-0.1.0 && bash capabilities.sh
# Escribe todo en ./capabilities/ (no modifica el proyecto).

cd "$(dirname "$0")" || exit 1
OUT="capabilities"
rm -rf "$OUT"
mkdir -p "$OUT"

SDK="${VULKAN_SDK:-}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  SDK="$HOME/VulkanSDK/1.4.363.1/macOS"
fi

{
  echo "fecha UTC: $(date -u)"
  echo "--- macOS ---"
  sw_vers 2>&1
  uname -m
  echo "--- hardware ---"
  system_profiler SPHardwareDataType 2>&1 | grep -E "Model Name|Model Identifier|Chip|Memory"
  echo "--- entorno ---"
  echo "VULKAN_SDK (entorno) = ${VULKAN_SDK:-<no definido>}"
  echo "SDK usado por este script = $SDK"
  echo "VK_DRIVER_FILES (entorno) = ${VK_DRIVER_FILES:-<no definido>}"
  echo "VK_ICD_FILENAMES (entorno) = ${VK_ICD_FILENAMES:-<no definido>}"
  echo "--- vulkaninfo ---"
  ls -la "$SDK/bin/vulkaninfo" 2>&1
  "$SDK/bin/vulkaninfo" --version 2>&1 | head -n 5
  echo "--- loader ---"
  ls -la "$SDK/lib" 2>&1 | grep -iE "vulkan|MoltenVK|kosmic"
  echo "--- ICDs en el SDK ---"
  ls -la "$SDK/share/vulkan/icd.d" 2>&1
  echo "--- ICDs del sistema ---"
  ls -la /usr/local/share/vulkan/icd.d /etc/vulkan/icd.d "$HOME/.local/share/vulkan/icd.d" 2>&1
  echo "--- contenido de cada ICD del SDK ---"
  for f in "$SDK"/share/vulkan/icd.d/*.json; do
    echo "## $f"
    cat "$f" 2>&1
    echo
  done
  echo "--- git ---"
  git rev-parse HEAD 2>&1
  git status --short 2>&1 | head -n 20
} > "$OUT/00-entorno.txt" 2>&1

for f in "$SDK"/share/vulkan/icd.d/*.json; do
  [ -f "$f" ] || continue
  name="$(basename "$f" .json)"
  echo "Probando ICD: $name"
  VK_DRIVER_FILES="$f" "$SDK/bin/vulkaninfo" --summary > "$OUT/summary-$name.txt" 2>&1
  VK_LOADER_DEBUG=driver VK_DRIVER_FILES="$f" "$SDK/bin/vulkaninfo" --summary > "$OUT/loader-debug-$name.txt" 2>&1
  VK_DRIVER_FILES="$f" "$SDK/bin/vulkaninfo" > "$OUT/vulkaninfo-$name.txt" 2>&1
done

echo "--- sin forzar ICD (lo que carga por defecto) ---"
"$SDK/bin/vulkaninfo" --summary > "$OUT/summary-por-defecto.txt" 2>&1
VK_LOADER_DEBUG=driver "$SDK/bin/vulkaninfo" --summary > "$OUT/loader-debug-por-defecto.txt" 2>&1

echo
echo "Listo. Resultados en: $(pwd)/$OUT"
ls -la "$OUT"
