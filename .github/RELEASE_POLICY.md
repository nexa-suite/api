# Versiones y entregas

La versión de trabajo comienza en `0.2.0`. Un commit conserva cambios y puede
permanecer local. Una release identifica una entrega estable elegida por el
propietario; requiere una instrucción explícita para publicar.

`1.0.0` se reserva para cuando el conjunto API, web y móvil cumpla los criterios
de estabilidad acordados. La versión por sí sola no acredita pruebas,
aceptación, despliegue ni preparación para producción.

Antes de una entrega: verificar el diff, las pruebas de arquitectura y seguridad,
las integraciones afectadas, la compatibilidad OpenAPI y la coherencia entre
Maven, OpenAPI y configuración de despliegue. Las etiquetas del flujo
automatizado requieren firma válida; no cambiar la identidad o configuración de
firma sin instrucción del propietario.

Las migraciones publicadas no se reescriben. Un cambio incompatible requiere
análisis de consumidores y estrategia de migración, aunque la versión sea 0.x.
