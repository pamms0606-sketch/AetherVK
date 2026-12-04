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
