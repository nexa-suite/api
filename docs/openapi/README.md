# OpenAPI contract

OpenAPI y Swagger UI se habilitan únicamente con el perfil `local`.

Si se agota el presupuesto por instancia de la API, el cliente puede recibir
`429 REQUEST_RATE_LIMITED` con `Retry-After`. Stripe recibe `413` si el cuerpo
del webhook supera 1 MiB.

```bash
SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run
```

El runtime genera contrato desde controladores, DTOs y configuración. `docs/openapi/openapi.json` es snapshot canónico, no fuente separada.

Con aplicación local ejecutándose, exporta snapshot reproducible:

```bash
./docs/openapi/export-local.sh
```

El test `OpenApiContractIT` compara `/v3/api-docs` con snapshot. Si runtime cambia sin actualizar snapshot, `verify` de integración falla.

`info.version` deriva de versión Maven durante tests y de `BuildProperties` en runtime empaquetado. No mantener versión manual adicional.

La compatibilidad de operaciones, parámetros, respuestas y schemas se valida en CI con `.github/scripts/check-openapi-compatibility.py` contra snapshot de rama base.

El contrato asigna el nombre OpenAPI `CatalogPricingPreviewRequest` al cuerpo de `/api/v1/catalog/pricing-preview`; sus campos wire siguen siendo `items` y `asOf`. `/api/v1/public/contact-requests` conserva `Request` para contacto público. `OpenApiContractIT` compara runtime y snapshot rastreado cuando `nexa.openapi.write-snapshot` está desactivado. Si está activado, primero escribe el contrato runtime y luego compara ese archivo; CI usa esta opción sólo en el paso diagnóstico que sigue a un `verify` fallido. Cuando ese paso termina correctamente, CI adjunta el candidato como artifact, pero no actualiza el snapshot rastreado ni verifica su paridad previa. Para actualizarlo, ejecuta `./docs/openapi/export-local.sh` contra la aplicación local y revisa el diff junto con el cambio de API. Los hallazgos de compatibilidad contra snapshots publicados requieren revisión explícita, migración y documentación antes de publicar una nueva versión; el número mayor por sí solo no los exime.

El contrato de instrucciones operativas Driver/Dispatch y sus límites de autorización está descrito en [`delivery-instructions.md`](./delivery-instructions.md).

`GET /api/v1/buyer/delivery-lead-policy` devuelve la política global fija del Buyer: cinco días hábiles de lunes a viernes desde el día siguiente, con fecha calculada en `America/Lima` y sin calendario de feriados. El contrato integrado está en [`buyer-delivery-lead-policy.md`](../integration/buyer-delivery-lead-policy.md).

## Buyer credit visibility

`GET /api/v1/client-accounts/me/credit-exposure` resolves the active account from the verified PORTAL membership and requires `payment.read`. It returns existing BC-07 credit limit, exposure, reservations, outstanding receivables, available credit and timestamp facts, plus `creditEligible`, which requires an active credit account and credit-allowing customer terms. Buyer `availableCredit` is zero when terms are absent or do not allow credit. It accepts no customer-account selector. The existing workforce `/{clientAccountId}/credit-exposure` route retains its `client.read` requirement and unmasked exposure amounts.

This additive read supports Buyer financial visibility in Web and Mobile. It neither creates a stored-value wallet nor changes credit or payment posting rules.

## Buyer Catalog favorites

The API implements the Owner-requested personal Buyer preference on a catalog
offer's `sellableSkuId`. This is an API implementation requested by the Owner
for BC-02; the current Blueprint does not define a favorites feature.
`GET /api/v1/buyer/favorites` returns a bounded page for the verified Buyer
membership, `PUT /api/v1/buyer/favorites/{sellableSkuId}` idempotently saves a
currently active Buyer-visible offer, and `DELETE` on that SKU path idempotently
removes the association. The Tenant database stores only the membership/SKU
association; response offer data is resolved from current BC-03 Catalog
visibility and pricing rules. Page items keep `sellableSkuId` and `favoritedAt`
when an offer is no longer active or visible, with `currentOffer: null`, so the
Buyer can identify and delete the stored association. `totalItems` counts all
stored preferences.
The route is enabled in the `local` profile by
`nexa.tenant-business.catalog-favorites.enabled`.

## Publicación del catálogo de Buyer

`GET /api/v1/settings/tools/buyer-catalog` devuelve `enabled`, `version` y
el ETag. `PATCH` en la misma ruta acepta `{"enabled": false}` o
`{"enabled": true}` y exige ese ETag en `If-Match`. Ambos métodos requieren
una membresía Platform con rol Tenant Admin y `tenant.workspace.manage`.
El contexto autenticado determina el tenant. El estado inicial es publicado.
Al retirar el catálogo, el API deniega la exploración y los favoritos a Buyer
en el tenant afectado, incluso con tokens emitidos antes del cambio. El
catálogo interno y los flujos de solicitudes y pedidos conservan sus permisos.

## Fotos del catálogo

`GET /api/v1/catalog/product-families/{familyId}/images` lista las fotos en
orden. Las cargas se leen en `GET` con `/{imageId}`. Para Buyer, ambas
consultas requieren `skuId` de una oferta visible de esa familia y vuelven
a comprobar el acceso y la publicación del catálogo. Las cargas requieren
sesión y se sirven con `Cache-Control: no-store`.

En Platform, `catalog.product.manage` permite añadir con `POST` y retirar
con `DELETE /{imageId}`. El alta recibe `multipart/form-data` con `file`,
`altText` opcional e `Idempotency-Key`. Acepta JPG y PNG de hasta 1 MiB y
2048 px por lado, con hasta ocho cargas activas por familia. El servidor
decodifica y vuelve a codificar las imágenes antes de guardarlas en la base
del tenant.

## Inventory lot temperature audit

The read-only BC-05 lot temperature route and its Warehouse/BOM authorization
scope are described in [`inventory-lot-temperature-readings.md`](./inventory-lot-temperature-readings.md).

## Supervisión de Sales

`GET /api/v1/workspace-sales-supervision` lista las asignaciones del workspace
actual para Company Owner. BOM solo recibe sus vendedores con supervisión
vigente. Cada elemento incluye `salesMembershipId`, `bomMembershipId`,
`salesDisplayName` y `active`. Company Owner asigna o reasigna mediante
`PUT /api/v1/workspace-sales-supervision/{salesMembershipId}` con
`{"bomMembershipId":"…"}` y revoca mediante `DELETE` sobre esa ruta.
Ambas operaciones devuelven 204 y registran los cambios efectivos en la
auditoría de seguridad. Una asignación cuyos datos de membresía cambiaron se
muestra como inactiva al Company Owner hasta que la confirme o revoque.

`GET /api/v1/client-accounts` acepta el filtro opcional
`salesOwnerMembershipId` y pagina sobre la cartera visible al solicitante.
Para BOM, las consultas de cuenta, direcciones y conversación requieren un
vendedor con una asignación de supervisión vigente. El acceso a cada capacidad
sigue sujeto a sus permisos.

BOM puede listar pedidos, abrir el detalle y consultar su historial en
`/api/v1/sales-orders` con `sales.order.supervised.read`. La API resuelve la
supervisión en el workspace activo y consulta los pedidos de las cuentas
activas de esos vendedores en la base del tenant. El detalle y el historial
fuera de esa cartera responden 404. Los contratos HTTP conservan sus
parámetros y respuestas.

## Seguridad de invitaciones

Platform usa `GET /api/v1/settings/security` para cargar la política del
tenant activo. Guarda mediante `PATCH` con la versión en `If-Match` y el
permiso `tenant.security.manage`. La vigencia se aplica al emitir o
reenviar invitaciones. El dominio restringe las nuevas invitaciones, y la
longitud mínima de contraseña se verifica al aceptarlas. El mínimo
configurable es de 12 a 72 caracteres. Las credenciales de nuevas cuentas
admiten hasta 72 bytes UTF-8. Platform conserva
`sessionDurationMinutes` al guardar mientras el runtime usa su propia
configuración de sesiones.

## Salud técnica de Nexa Operations

`GET /api/v1/internal/console/runtime-health` requiere la identidad de
operador interno. Devuelve `observedAt`, estados `api` y `database`
(`UP`, `DOWN` o `UNKNOWN`), y el bloque opcional `traffic` con el total
de respuestas HTTP y errores 5xx de la instancia desde su arranque.
La respuesta usa `Cache-Control: no-store`. La consulta utiliza el estado de
arranque y el indicador central de base. Los contadores se agregan en la API
sin exponer rutas, métricas por tenant, componentes ni detalles de conexión.

`GET /api/v1/internal/console/operations-summary` presenta métricas
agregadas del registro central. `databases` cuenta vinculaciones de bases por
estado y `incidents` cuenta las incidencias técnicas abiertas al momento de
la consulta y las aperturas y resoluciones registradas desde
`incidentWindowStart` hasta `observedAt`. La ventana abarca 720 horas. El
operador consulta con el rol SQL restringido y recibe `Cache-Control: no-store`.
La proyección usa los estados registrados y conserva los contadores HTTP de
cada instancia en `/runtime-health`.
