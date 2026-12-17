# Aislamiento por tenant con API compartida

Decisión del propietario: una API compartida, con base de datos, credenciales y
recursos aislados por tenant. Se conserva el monolito modular y la propiedad de
los once contextos de negocio. Una base de datos define aislamiento, no un
contexto de dominio ni un microservicio.

## Responsabilidades

| Componente | Responsabilidad | Restricción |
| --- | --- | --- |
| Base central | Identidad, membresías, autorización, registro y aprovisionamiento | No es fallback para datos comerciales |
| Base del tenant | Clientes, catálogo, ventas, inventario, entrega, finanzas, documentos y eventos del tenant | No contiene credenciales de identidad ni datos comerciales de otro tenant |
| API compartida | Verificar autoridad y dirigir cada operación al recurso registrado | No acepta una URL de base de datos elegida por el cliente |
| Aprovisionador | Crear, migrar, verificar y registrar recursos | Credenciales separadas del runtime; reintentos y estados explícitos |
| Workers | Trabajo delimitado por tenant/workspace | Fallo de un tenant no detiene a los demás; comprobar autoridad y binding al ejecutar |
| Clientes | Presentación, estado y borradores seguros | Rechazar respuestas de un contexto anterior; no decidir aislamiento o autorización |

## Invariantes obligatorias

1. Resolver identidad, membresía activa y Tenant/Workspace en el servidor antes
   de abrir la transacción comercial.
2. Exigir un binding READY y verificar identidad física de base, tenant,
   workspace y manifiesto de migraciones. Ausencia o discrepancia deniega acceso.
3. Usar pools delimitados y credenciales propias del recurso. Limpiar el contexto
   RLS al devolver conexiones; RLS se mantiene como defensa adicional.
4. Una transacción comercial pertenece a una sola base de datos. No prometer
   atomicidad entre la base central y la del tenant. Usar contratos explícitos,
   outbox e idempotencia donde corresponda.
5. Aislar almacenamiento y secretos por tenant con permisos efectivos del
   proveedor. Un prefijo de objeto o un UUID en un archivo no prueba ese aislamiento.
6. Separar credenciales de runtime, migración, proyección y workers. No otorgar
   administración ni acceso a otra base para facilitar una operación.
7. Backup, restauración y borrado deben poder ejecutarse por tenant, incluyendo
   objetos y trabajo pendiente. No reproducir eventos externos al restaurar sin
   una estrategia explícita de reconciliación.

## Ciclo de alta local

| Paso | Evidencia y comportamiento |
| --- | --- |
| Solicitud y aprobación | El registro de organización crea un borrador. La activación aprobada en `JdbcOrganizationActivationAdapter` registra el Tenant, su Workspace inicial y el trabajo de aprovisionamiento en la base central. La activación es distinta de la disponibilidad comercial. |
| Trabajo en cola | `modern-up.sh` inicia el worker. Cada tarea se reclama con un token y un vencimiento renovable. Los reintentos conservan el alcance y el puerto registrado. El worker alterna entre creación de bases y habilitación de Workspaces, incluso con altas pendientes. |
| Recurso físico | `provision-local-tenant-database.sh` y `tenant-business.local.compose.yml` crean una instancia PostgreSQL, un volumen y una red por Tenant. El puerto de host escucha en loopback. Los roles de administración, migración, API y workers tienen credenciales propias. El script comprueba el estado de la base antes de completar las credenciales de workers y conecta la API a la red del Tenant después de verificar la base. |
| Esquema inicial | Flyway instala `db/tenant-migration` sobre la base inicial vacía. `V3` contiene la estructura comercial y las referencias geográficas y viales versionadas. La identidad y el ancla son propias del Tenant y su Workspace. Los productos, clientes, ventas y existencias se crean por los casos de uso del Tenant. Los datos de ejemplo tienen un script local independiente. |
| Disponibilidad | El aprovisionador comprueba historial Flyway, manifiesto de capacidades, identidad física, ancla, permisos efectivos y conexión desde la API. La escritura de `READY` exige que sigan vigentes la versión del binding y el reclamo. El Workspace tiene su propia preparación. La API deniega la operación comercial si falta cualquiera de las dos. |
| Actualización | El linaje central y el comercial son independientes. La reconciliación local detecta un manifiesto obsoleto y reencola la misma base, conservando volumen, identidad y datos. El router deniega las capacidades que no tienen un manifiesto compatible. |
| Fallo y recuperación | Los fallos recuperables vuelven a la cola con espera creciente. Un volumen perdido después de iniciar su creación requiere inspección o restauración. Una interrupción abrupta puede dejar un candado local. Revisar que el proceso y sus hijos hayan terminado antes de retirar el candado. Un puerto reservado que entre en conflicto requiere diagnóstico del host. |

La [guía local](../../ops/tenant-business-database-local.md) contiene los comandos
de operación y el contrato de credenciales. La separación de datos comerciales
conserva la propiedad de cada contexto DDD dentro de la instancia de cada Tenant.

## Estado comprobable del código

El router explícito JDBC revalida autoridad y binding antes de cada transacción;
comprueba identidad física y ancla de workspace, mantiene pools acotados y
rechaza transacciones anidadas o accesos centrales en el hilo enrutado.
Al aprovisionar o volver a verificar una base del tenant, el verificador revisa
los permisos efectivos de tabla y columna. Rechaza escrituras sobre identidad
y ancla, cambios de política con el rol de la API y accesos del escritor de política
a datos ajenos a su tarea.
Las pruebas `TenantBusinessDatabaseRouterIT` usan una base central y dos bases
comerciales diferentes. Los guardas de composición impiden el fallback HTTP
hacia adaptadores centrales cuando falta una ruta comercial.

Las capacidades locales y la composición cloud son diferentes. El perfil
`tenant-cloud` habilita lecturas acotadas y las notificaciones configuradas;
no habilita todas las escrituras ni workers. Consultar la matriz operativa del
[entorno cloud](../../ops/tenant-business-database-cloud.md). Mantener esas
restricciones hasta que exista composición y verificación para cada capacidad.

La composición local de documentos usa un recurso S3-compatible registrado por
tenant y credenciales propias. No hereda el bucket, raíz o credenciales del
adaptador global. La configuración global permanece para adaptadores heredados;
este cambio no elimina todas las credenciales globales del proceso ni habilita
la composición cloud de documentos. La migración y restauración de objetos
existentes siguen pendientes de ensayo.

### Compatibilidad de pedidos manuales

La migración comercial `V46__link_manual_sales_order_commitment.sql` forma
parte del manifiesto de preparación por Tenant. Aplicarla en cada base comercial
y volver a verificar su binding antes de habilitar el candidato. La nueva orden
se inserta con su compromiso, manteniendo la inmutabilidad del snapshot y las
restricciones de alcance ya existentes. Las reservas de inventario y crédito y
el hecho de confirmación comparten la transacción enrutada. La base central
mantiene la restricción histórica y el guardia de rutas comerciales.

## Recursos de documentos

El operador registra un descriptor privado por tenant. Su estado READY, revisión,
identidad del recurso, endpoint, bucket y credenciales son configuración de
infraestructura de confianza, nunca parámetros del cliente. El binding se
prepara después de verificar el acceso central y antes de la transacción del
tenant. Los workers también comprueban el workspace READY antes del preflight.
No hay creación ni reasignación automática de buckets.

La consulta de metadatos valida el descriptor local sin contactar al proveedor.
Las operaciones de archivos hacen un preflight de disponibilidad fuera de la
transacción de negocio y vuelven a comprobar identidad física y descriptor en
cada IO. El adaptador admite solo claves de documentos o evidencias del
Tenant/Workspace exacto y rechaza suspensión o cambios respecto al binding
capturado. La
marca de identidad requiere lectura, pero su escritura y borrado deben estar
prohibidos para las credenciales del runtime por políticas del proveedor.

Los metadatos conservan un alias que incluye UUID del recurso y hash de su
endpoint/bucket. Cambiar el destino no redirige documentos existentes: el alias
debe coincidir antes de abrir, escanear o eliminar un objeto. Los registros con
el alias anterior `nexa-private` necesitan una migración explícita de objetos y
metadatos; no se convierten al leerlos.

Las descargas vuelven a resolver autorización, ruta y metadatos al abrir el
contenido diferido. Después de abrir un stream no se promete revocación continua
ni atomicidad entre PostgreSQL y el proveedor de objetos. Los cambios de
políticas, restauración y migración siguen siendo operaciones explícitas.
El acceso del operador al host o a las credenciales es una frontera de confianza;
los descriptores no protegen contra el compromiso completo del proceso.

## Retención de coordenadas

La composición local de Fulfillment & Delivery registra un scheduler explícito
para bases READY; no depende de anotaciones en adaptadores creados manualmente.
El worker de BC-06 reutiliza verificación física, ancla de workspace, pools
acotados y limpieza RLS. Revalida el binding después de adquirir el pool y usa
una transacción por lote, de hasta 1000 coordenadas vencidas. Los bloqueos tienen
un límite de espera; una base no disponible no detiene a los demás tenants.

La migración aditiva V44 concede al login exclusivo
`nexa_driver_coordinate_retention_worker` lectura de identificadores y expiración,
y DELETE con una política restrictiva que impide borrar coordenadas vigentes.
No concede lectura de latitud/longitud, modificación de expiración ni ejecución
del purge global. El aprovisionamiento local genera y proyecta su secreto
privado; la credencial no pertenece al runtime comercial ni a otro worker.

El nuevo manifiesto exige V44. Los tenants locales existentes necesitan completar
el aprovisionamiento y migración antes de recuperar un binding compatible; no
basta con reiniciar el proceso. No se han actualizado bases existentes en este
trabajo. La activación cloud de Fulfillment & Delivery sigue rechazada hasta
completar su composición. Este cambio no completa el aislamiento del proveedor
de almacenamiento.

## Ensayo local de recuperación de PostgreSQL

`TenantDatabaseRestoreIT` usa tres servidores PostgreSQL desechables. Respalda la
base de un tenant con `pg_dump` y restaura el archivo en un servidor vacío con
`pg_restore` dentro de una sola transacción. Prepara los roles del destino con
contraseñas nuevas y conserva propietarios, permisos, políticas RLS e historial
Flyway del respaldo. La prueba comprueba identidad física y ancla de workspace,
rechazo de la contraseña anterior y acceso restringido por tenant y workspace.

La categoría restaurada conserva el valor capturado antes de un cambio en el
origen. El evento sintético pendiente conserva su estado y número de intentos.
El segundo tenant conserva su propia categoría. El ensayo termina con las tres
bases desechables y no activa un binding central ni inicia workers.

Desde la raíz de la API, con Docker local y JDK 25:

```sh
./mvnw -B -ntp -Dtest=TenantDatabaseRestoreIT -Dnexa.integration.enabled=true test
```

La recuperación de objetos privados, la reconciliación de trabajos con efectos
externos y el corte de un binding real requieren sus propios ensayos. El tiempo
y la pérdida de datos aceptables en producción (RTO y RPO) siguen abiertos.

## Orden de construcción

1. Mantener la denegación ante rutas ausentes y pruebas de dos bases físicas.
2. Corregir fallos de contexto y de contención entre tenants con regresiones.
3. Mantener el worker de retención de BC-06 implementado para la composición
   local. Antes de desplegarlo fuera de local, completar su composición y
   aprovisionamiento cloud con las mismas pruebas de aislamiento.
4. Aprovisionar los recursos y políticas de almacenamiento del entorno real y
   ensayar la migración de objetos existentes antes de habilitar documentos.
5. Completar comandos y workers cloud conservando sus mismas invariantes.
6. Mantener el ensayo de restauración PostgreSQL y completar objetos privados,
   reconciliación y corte en un entorno aislado antes de migrar datos existentes.

El alta administrada cloud y el alta de recursos de documentos siguen
pendientes. Para producción también falta verificar la rotación de secretos,
definir y medir objetivos de pérdida de datos y recuperación por Tenant, y
ensayar la baja con retención, restauración y reconciliación de eventos externos.

No reescribir migraciones existentes ni extraer servicios para eludir estos
pasos. Una extracción futura requiere una necesidad operativa medida, propiedad
de datos clara e interfaces y consistencia verificadas.
