#version 450

// [DELTA] S4-decies-septies (2026-11-22) - **SONDA DEL PASE ADITIVO** del bloom de LUMINA.
//
// QUE ES ESTO Y POR QUE EXISTE: antes de escribir una piramide de blur hay que saber si LUMINA
// puede DIBUJAR dentro del pase del mundo. Los tres caminos por los que un pase llega a la imagen
// final estan cerrados por un motivo distinto:
//   * escribir con imageStore (compute) exige `VK_IMAGE_USAGE_STORAGE_BIT` en el color attachment,
//     y las imagenes del framebuffer del vendor se crean SIN ese flag;
//   * copiar la escena exige `VK_IMAGE_USAGE_TRANSFER_SRC_BIT`, que tampoco esta;
//   * tocar `Framebuffer`/`SwapChain`/`RenderPass` hoy es pisar trabajo sin commitear de otro
//     agente (landmine 47: los tres ficheros estan sucios).
// Queda el camino que SI usa la niebla: un `PipelineDefinition` propio dibujado con estado de
// blend aditivo dentro del pase que ya esta abierto. Esta sonda lo comprueba con un gradiente:
// si la foto sale tenida de rojo, la puerta esta abierta y se construye el bloom encima. (x_x)
//
// EL GRADIENTE (y no un color plano) prueba DOS cosas de una vez: que el draw llega y que la uv
// del triangulo cubre la pantalla en el sentido correcto (una uv invertida se veria como el
// gradiente al reves... y con un plano no se veria). (o_-)

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    // [DELTA] SONDA: rojo en rampa horizontal. El alfa no se usa (el blend deja el alfa del
    // destino intacto: ONE/ONE en rgb y ZERO/ONE en alfa). (^_^)
    fragColor = vec4(texCoord.x * 0.35, 0.0, 0.0, 1.0);
}
