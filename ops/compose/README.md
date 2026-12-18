# Nexa local runtimes

Modern builds the API and the two Angular apps from this workspace. It uses
`api/.env.local` and the sibling `web-clients` repo inside `nueva-etapa`.
Run these commands from `api/`.

```bash
./ops/compose/scripts/modern-up.sh
docker compose --env-file .env.local -f ops/compose/modern.compose.yml ps
./ops/compose/scripts/modern-down.sh
```

Modern expone API `8080`, Platform `4200` y Portal `4300`. PostgreSQL no publica puerto y vive en `nexa-modern-data`.

El arranque Modern prepara y aplica V195 en la base central. Si se migra una
base central manualmente desde V194, un operador autorizado debe ejecutar
[`prepare-v195-buyer-catalog-setting.sql`](../database/prepare-v195-buyer-catalog-setting.sql)
antes de lanzar Flyway como `nexa_migrator`. V195 crea la referencia al
tenant, revoca el permiso temporal y protege las filas con RLS.

Para V198, Modern ejecuta
[`prepare-v198-supervised-sales-order-read.sql`](../database/prepare-v198-supervised-sales-order-read.sql)
en la base central al llegar a V197. Flyway aplica el permiso de lectura
para la cartera del BOM y revoca el acceso temporal al procedimiento.
Las bases comerciales por tenant conservan su esquema.

Al llegar a V198, Modern ejecuta
[`prepare-v199-supervised-purchase-request-read.sql`](../database/prepare-v199-supervised-purchase-request-read.sql)
en la base central. Flyway V199 otorga al BOM la lectura de solicitudes
enviadas de su cartera supervisada y revoca el acceso temporal al procedimiento.

Tras V202, Modern prepara [la autorización de cancelación](../database/prepare-v203-sales-order-cancel.sql)
en la base central. V203 habilita `sales.order.cancel` para Company Owner y BOM
y revoca el acceso temporal al procedimiento. El administrador puede desactivar
la herramienta por rol. El BOM necesita además lectura de su cartera supervisada.

Desde V203, Modern prepara [la normalización de membresías y roles](../database/prepare-v204-membership-role-normalization.sql)
en la base central y aplica V204. La migración conserva actores, fechas y
versiones de autorización. Si encuentra una asignación histórica fuera de
alcance, revierte la transacción y requiere revisar el dato de origen.
Detener la API anterior antes del corte y arrancar la candidata con V204.
La migración se aplica únicamente a la base central.

The Modern startup script follows `NEXA_MODERN_SPRING_PROFILE`: profiles that
include `minio` or `s3` build and start the pinned MinIO Community Edition image,
then wait for its health check before starting the API. `local` alone uses the
private filesystem adapter. The security/load workflow uses `local,minio` and
runs the API against MinIO; its independent `minio-storage` job builds the same
image and runs the S3 adapter integration test without Tenant provisioning.
The source build is pinned to MinIO `RELEASE.2025-10-15T17-29-55Z` and `mc`
`RELEASE.2025-08-13T08-35-41Z`; see `minio-community/Dockerfile`. The image
runs MinIO as unprivileged UID 10001. MinIO Community Edition is archived
upstream, so this Compose service supports development and verification only.
Select a maintained object-storage provider before the Production Gate.

Historical comparison scripts need separate ASP.NET and Vue checkouts.
The active stack uses its dedicated `modern.compose.yml`. The optional
`modern.db-admin.compose.yml` override is disabled by default.
