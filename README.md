# Nexa API

Versión de trabajo: `1.0.0-rc.1`. Monolito modular Java 25 / Spring Boot, con
PostgreSQL y migraciones Flyway. `1.0.0` se reserva para una entrega estable del
conjunto API, web y móvil; un commit guarda un avance y no publica una release.

## Estructura

`src/main/java/com/nexa/api/` agrupa los once contextos de negocio. Cada contexto
encapsula su dominio, casos de uso y adaptadores. `edge` compone HTTP y seguridad;
`bootstrap` compone el runtime; `shared` contiene primitivas técnicas, sin
agregados de negocio. El [aislamiento por tenant](docs/architecture/tenant-isolation.md) define la separación de datos y recursos. El [mapa de módulos](docs/architecture/bounded-context-module-map.md)
detalla interfaces y propiedad de datos.

Las decisiones de negocio, autorización y aislamiento Tenant/Workspace permanecen
en el servidor. Los clientes consumen sus contratos. La arquitectura canónica
está en [Nexa Blueprint](https://github.com/nexa-suite/blueprint).

## Desarrollo local

Requisitos: JDK 25, Docker con Compose y Maven Wrapper incluido.

```sh
./scripts/setup-local-environment.sh
```

El script prepara la configuración ausente y arranca el entorno Compose. Usa
`.env.local` y `.local-keys/`, ambos privados e ignorados por Git. Antes de
arrancar una copia adicional, revisa sus conexiones y puertos: la configuración
recuperada puede apuntar a los mismos servicios que otra copia local.

El bootstrap local admite cuentas independientes para Warehouse, Dispatch y
Driver. Configura los pares privados `NEXA_DEV_DISPATCH_EMAIL` /
`NEXA_DEV_DISPATCH_PASSWORD` y `NEXA_DEV_DRIVER_EMAIL` /
`NEXA_DEV_DRIVER_PASSWORD`. Usa una invitación por trabajador en una instalación
real. Dispatch coordina con los accesos de almacén que recibe de su organización.
Driver ejecuta sus entregas asignadas en Operations Mobile. Las membresías
históricas LOGISTICS quedan disponibles para migración explícita por el administrador.

Consulta [operación local](ops/compose/README.md) para detener o configurar el
entorno y [scripts](scripts/README.md) para las verificaciones disponibles.

## Devoluciones de entrega

En Platform, Almacén abre **Inventory → Delivery returns**. El rechazo
final crea el pendiente por intento y SKU. Almacén identifica el lote que
salió y confirma la cantidad que recibió físicamente. Esta cantidad queda
en HOLD, fuera del stock vendible. Puede recibir en varias tandas hasta el
límite rechazado y despachado.

Cada recepción conserva quién recibió y en qué condición. Almacén registra
una sola disposición con motivo: descartar, devolver al proveedor o liberar
al lote original. Solo la liberación añade stock. Los lotes vencidos,
bloqueados y con control de frío quedan excluidos de esta liberación
mientras no haya evidencia apta para reingreso. La recepción física y la
disposición son independientes del ajuste financiero del intento.

## Verificación

```sh
./mvnw test
./mvnw -Dtest=ArchitectureConstitutionTests test
./mvnw clean verify -Dnexa.integration.enabled=true
```

La integración requiere Docker/Testcontainers y los adaptadores externos de
prueba indicados en la CI. Los tests arquitectónicos verifican módulos cerrados,
interfaces públicas, dependencias y propiedad de tablas. No reescribir las
migraciones existentes para cambiar la versión del producto.

## Contratos y seguridad

- [OpenAPI](docs/openapi/README.md) y [snapshot](docs/openapi/openapi.json).
- [Autenticación](docs/security/authentication.md).
- [Autorización](docs/security/authorization.md).
- [Rol de base de datos](docs/security/runtime-database-role.md).
- [Índice técnico](docs/README.md).

Mantener los contextos dentro de este proceso mientras sea suficiente. Una
extracción a servicio necesita una razón operativa concreta, interfaces estables,
propiedad de datos clara y una estrategia de consistencia; no se crean servicios
por cada entidad o pantalla.
