# AetherVK standalone

El mismo cubo de prueba Vulkan, en una aplicación GLFW separada de Minecraft.

- Código compartido con el mod, en `../common/src/main/java`: `TrianglePipeline`, `TextureImage`, `DepthBuffer`,
  `MemoryTypeSelector` y `FragmentShaders`. Un cambio ahí afecta a los dos proyectos; prueba ambos.
- Código propio del standalone (`src/main/java`): `VulkanBootstrap` con su refactor (`VulkanContext`, `Swapchain`,
  `FrameContext`, `Renderer`) y `Main`. El mod tiene su propio `VulkanBootstrap` con el puente de Minecraft.

    bash run.sh --driver kosmickrisp
    bash run.sh --driver moltenvk
    bash run.sh --driver lwjgl          # sin VULKAN_SDK: usa el loader que trae LWJGL
    bash run.sh --driver kosmickrisp --sync   # con validacion de sincronizacion
    bash run.sh --driver kosmickrisp --max-frames 300 # termina tras presentar 300 frames

Cada corrida guarda su log en `logs/` con el hash de git y si el arbol tenia cambios locales.
`--max-frames N` cuenta solo frames que llegaron a presentarse; sin esta opcion, la ventana queda abierta hasta cerrarla.

Para repetir automáticamente dos resizes y alternar entre los formatos BGRA sRGB y BGRA UNORM que exponga el driver:

    bash run.sh --driver kosmickrisp --sync --max-frames 500 --resize-test
    bash run.sh --driver moltenvk --sync --max-frames 500 --resize-test

`--resize-test` es solo una opción de verificación; las ejecuciones normales conservan el tamaño y el formato seleccionados por el driver. Mientras dura el formato UNORM (44), el cubo y el fondo se ven más oscuros: es lo esperado, porque en ese formato los colores se presentan sin la conversión sRGB.

## Cámara libre (P3)

    bash run.sh --driver kosmickrisp --camera

Dibuja una cuadrícula de 16x16 cubos (256 instancias, con columnas más altas en las esquinas) y una cámara libre:

- Haz clic en la ventana para capturar el ratón y mirar alrededor; Esc lo suelta.
- WASD mueve en horizontal según hacia dónde miras, Espacio sube, Shift izquierdo baja y Ctrl izquierdo multiplica la velocidad por 3 (5 unidades/s normal).

`--camera --autopilot` sustituye teclado y ratón por un recorrido fijo y escribe la posición en el log cada segundo, para comprobarlo sin tocar nada. Sin `--camera` se ve el cubo giratorio de siempre.

### Medir el rendimiento

    bash run.sh --driver moltenvk --camera --autopilot --grid 1024 --no-vsync --seconds 10

- `--grid N`: cubos por lado (1 a 2048; 16 por defecto). Todos los cubos se dibujan con una sola llamada instanciada, sin descartar los que quedan fuera de la vista.
- `--no-vsync`: usa IMMEDIATE (o MAILBOX) en lugar de FIFO, para que el tiempo por frame no quede atado a la pantalla.
- `--seconds N`: termina a los N segundos. En modo cámara el log da los FPS de cada segundo y, al salir, un resumen (media, p50, p99, máximo) sin contar los 2 primeros segundos.

Medido el 2026-12-03 (MacBook Air M4 con batería al 34 %, ventana de 640x480, sin validación, 10 s por corrida):

| Cubos | KosmicKrisp | MoltenVK 1.4.2 | MoltenVK 1.2.6 (LWJGL) |
|---|---|---|---|
| 16x16 (256) | 650 fps / 1.5 ms | 787 fps / 1.3 ms | 549 fps / 1.8 ms |
| 64x64 (4096) | 567 fps / 1.8 ms | 803 fps / 1.3 ms | 292 fps / 3.4 ms |
| 256x256 (65 536) | 429 fps / 2.3 ms | 899 fps / 1.1 ms | 473 fps / 2.1 ms |
| 512x512 (262 144) | 343 fps / 2.9 ms | 426 fps / 2.4 ms | 320 fps / 3.1 ms |
| 1024x1024 (1 048 576) | 108 fps / 9.3 ms | 113 fps / 8.8 ms | 111 fps / 9.0 ms |
| 2048x2048 (4 194 304) | 28 fps / 35.5 ms | 28 fps / 35.6 ms | 28 fps / 35.3 ms |

Hasta 256x256 el tiempo por frame es de 1 a 3 ms y varía de una corrida a otra más de lo que cambia con el número de cubos. A partir de 1024x1024 el coste crece en proporción a los cubos (4 veces más cubos, 4 veces más tiempo) y los tres drivers dan lo mismo: lo limita la GPU procesando los vértices de todos los cubos, aunque la mayoría quedan más allá del plano lejano (200 unidades) o fuera de la vista.
