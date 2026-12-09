#!/bin/bash
# Uso: bash run.sh --driver kosmickrisp|moltenvk|lwjgl [--sync] [--max-frames N] [--seconds N] [--resize-test] [--camera [--autopilot] [--grid N] [--no-vsync] [--no-cull]]
# Compila los shaders, abre el cubo con el driver elegido y guarda el log en logs/.
cd "$(dirname "$0")"
SDK="${AETHERVK_SDK:-$HOME/VulkanSDK/1.4.363.1/macOS}"
MODE=""
SYNC=0
MAX_FRAMES=""
SECONDS_LIMIT=""
RESIZE_TEST=0
CAMERA=0
AUTOPILOT=0
GRID=""
NO_VSYNC=0
NO_CULL=0
while [ $# -gt 0 ]; do
    case "$1" in
        --driver) MODE="$2"; shift 2 ;;
        --sync) SYNC=1; shift ;;
        --resize-test) RESIZE_TEST=1; shift ;;
        --camera) CAMERA=1; shift ;;
        --autopilot) AUTOPILOT=1; shift ;;
        --no-vsync) NO_VSYNC=1; shift ;;
        --no-cull) NO_CULL=1; shift ;;
        --grid)
            if [ $# -lt 2 ]; then echo "Falta N después de --grid"; exit 2; fi
            GRID="$2"; shift 2 ;;
        --seconds)
            if [ $# -lt 2 ]; then echo "Falta N después de --seconds"; exit 2; fi
            SECONDS_LIMIT="$2"; shift 2 ;;
        --max-frames)
            if [ $# -lt 2 ]; then echo "Falta N después de --max-frames"; exit 2; fi
            MAX_FRAMES="$2"; shift 2 ;;
        *) echo "Argumento desconocido: $1"; exit 2 ;;
    esac
done

case "$MODE" in
    kosmickrisp)
        export VULKAN_SDK="$SDK"
        export VK_DRIVER_FILES="$SDK/share/vulkan/icd.d/libkosmickrisp_icd.json" ;;
    moltenvk)
        export VULKAN_SDK="$SDK"
        export VK_DRIVER_FILES="$SDK/share/vulkan/icd.d/MoltenVK_icd.json" ;;
    lwjgl)
        unset VULKAN_SDK VK_DRIVER_FILES VK_ICD_FILENAMES ;;
    *)
        echo "Uso: bash run.sh --driver kosmickrisp|moltenvk|lwjgl [--sync] [--max-frames N] [--seconds N] [--resize-test] [--camera [--autopilot] [--grid N] [--no-vsync] [--no-cull]]"; exit 2 ;;
esac

if [ -n "$MAX_FRAMES" ]; then
    if [[ ! "$MAX_FRAMES" =~ ^[1-9][0-9]*$ ]]; then
        echo "--max-frames requiere un entero positivo"
        exit 2
    fi
    export AETHERVK_MAX_FRAMES="$MAX_FRAMES"
else
    unset AETHERVK_MAX_FRAMES
fi

if [ "$CAMERA" = 1 ]; then
    export AETHERVK_CAMERA=1
else
    unset AETHERVK_CAMERA
fi
if [ -n "$SECONDS_LIMIT" ]; then
    if [[ ! "$SECONDS_LIMIT" =~ ^[1-9][0-9]*$ ]]; then
        echo "--seconds requiere un entero positivo"
        exit 2
    fi
    export AETHERVK_MAX_SECONDS="$SECONDS_LIMIT"
else
    unset AETHERVK_MAX_SECONDS
fi
if [ -n "$GRID" ]; then
    if [[ ! "$GRID" =~ ^[1-9][0-9]*$ ]] || [ "$GRID" -gt 2048 ]; then
        echo "--grid requiere un entero de 1 a 2048"
        exit 2
    fi
    export AETHERVK_GRID="$GRID"
else
    unset AETHERVK_GRID
fi
if [ "$NO_VSYNC" = 1 ]; then
    export AETHERVK_NO_VSYNC=1
else
    unset AETHERVK_NO_VSYNC
fi
if [ "$NO_CULL" = 1 ]; then
    export AETHERVK_NO_CULL=1
else
    unset AETHERVK_NO_CULL
fi
if [ "$AUTOPILOT" = 1 ]; then
    export AETHERVK_CAMERA_AUTOPILOT=1
else
    unset AETHERVK_CAMERA_AUTOPILOT
fi

if [ "$RESIZE_TEST" = 1 ]; then
    export AETHERVK_RESIZE_TEST=1
else
    unset AETHERVK_RESIZE_TEST
fi

export VK_LOADER_LAYERS_ENABLE='*validation'
unset VK_LAYER_ENABLES VK_LAYER_VALIDATE_SYNC
if [ "$SYNC" = 1 ]; then
    export VK_LAYER_VALIDATE_SYNC=1
fi

SH=src/main/resources/assets/aethervk/shaders
echo "Compilando shaders..."
for s in triangle.vert triangle.frag grid.vert; do
    if ! glslc $SH/$s -o $SH/$s.spv; then
        echo "FALLO EL SHADER ($s); revisa el mensaje de error anterior."
        exit 1
    fi
done

mkdir -p logs
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG="logs/$STAMP-$MODE$([ "$SYNC" = 1 ] && echo -sync)$([ "$CAMERA" = 1 ] && echo -camera)$([ -n "$GRID" ] && echo "-grid$GRID")$([ "$NO_VSYNC" = 1 ] && echo -novsync)$([ "$NO_CULL" = 1 ] && echo -nocull).txt"
REPO="$(git rev-parse --show-toplevel 2>/dev/null)"
{
    echo "== AetherVK standalone =="
    echo "fecha: $(date)"
    echo "driver pedido: $MODE  sync: $SYNC  camara: $CAMERA  autopiloto: $AUTOPILOT  grid: ${GRID:-16}  no-vsync: $NO_VSYNC  no-cull: $NO_CULL"
    echo "max frames: ${AETHERVK_MAX_FRAMES:-sin limite}"
    echo "macOS: $(sw_vers -productVersion 2>/dev/null)"
    echo "git HEAD: $(git -C "$REPO" rev-parse HEAD 2>/dev/null)"
    DIRTY="$(git -C "$REPO" status --porcelain -- standalone src 2>/dev/null | grep -v -E ' standalone/(logs|build|\.gradle)/?')"
    if [ -n "$DIRTY" ]; then
        # Hash del diff de archivos seguidos + contenido de los no seguidos (sin logs ni build).
        H="$( { git -C "$REPO" diff HEAD -- standalone src 2>/dev/null; \
                git -C "$REPO" ls-files -o --exclude-standard -- standalone src 2>/dev/null \
                  | grep -v -E '^standalone/(logs|build|\.gradle)/' \
                  | while read -r f; do shasum "$REPO/$f"; done; } | shasum | cut -c1-12 )"
        echo "arbol: CON cambios locales (hash: $H)"
    else
        echo "arbol: limpio"
    fi
    echo "VULKAN_SDK=${VULKAN_SDK:-<no definida>}"
    echo "VK_DRIVER_FILES=${VK_DRIVER_FILES:-<no definida>}"
    echo "======================="
} | tee "$LOG"

echo "Abriendo el cubo (cierra la ventana cuando termines)..."
gradle run --console=plain 2>&1 | tee -a "$LOG"
echo "Terminado. Log: standalone/$LOG."
