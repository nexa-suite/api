# Local Tenant business database provisioning

This opt-in local workflow creates one PostgreSQL database and persistent
Docker volume for a Tenant that already exists in the Modern central database.
The CLI provisions local infrastructure; the Modern API has a separate
local-profile Tenant router for explicitly enabled business paths. A routed
path requires a READY binding and verified schema manifest, and fails closed
when its Tenant route is unavailable. This is local development infrastructure;
it does not extract production data or perform a deployment or cloud cutover.

Start the existing Modern local environment first so its central Tenant,
Workspace, and V146 binding schema are available. Then provide the central
Tenant UUID, a Workspace UUID belonging to that Tenant, and an unused
loopback port. The tool requires a local Docker socket context and refuses
remote Docker contexts:

```bash
./ops/scripts/provision-local-tenant-database.sh \
  <tenant-uuid> <workspace-uuid> 5547
```

Tenant activation and local bootstrap enqueue idempotent provisioning and
Workspace-anchor tasks in the central database. `modern-up.sh` starts the local
worker that claims these tasks and invokes the provisioner; enqueueing alone
does not make a Tenant database ready. The command above remains available for
explicit local provisioning. `modern-down.sh` stops the worker before stopping
Compose services.

The default path reads the existing private `.env.local` and Modern Compose
service. Disposable integration harnesses can instead pass both
`--central-configfile <path>` and `--local-state-dir <path>`. The central config
must be a mode-`0600` file in a mode-`0700` directory containing exactly one
entry, `container-id=<64 lowercase hexadecimal characters>`. The referenced
container must be running, use the official PostgreSQL image, and provide
`psql`; the active Docker context must still be a local Unix/npipe socket. The
explicit state directory must be an absolute path beneath a mode-`0700` parent
and is created mode `0700` during provisioning. Read-only READY verification
requires the directory to exist and never creates it. This isolated path uses
the target container's local PostgreSQL socket and accepts no database host URL
or credentials in the config.
The normal application attachment target is `nexa-modern-api`. The E2E harness
may set `NEXA_LOCAL_API_CONTAINER_NAME` and `NEXA_LOCAL_API_COMPOSE_PROJECT` to
its unique disposable container name and project; the provisioner requires a
running container with the exact `modern-api` service and configured project
labels before attaching it. The unique project keeps `modern-down.sh` from
matching the disposable API anchor.

The integration-only worker path accepts `--once --task-id <uuid>` with the
same central config and an existing mode-`0700` state directory outside
`.local`. The initial provisioning run requires an empty state directory. A
retry with `--include-workspace-anchor` may contain only the selected Tenant's
owner-only state and private lock directory. That flag also processes the exact
anchor task for the selected task's Tenant and Workspace; the worker never
claims an unrelated queue item. The selected central PostgreSQL container must
carry `com.nexa.local-provisioning.disposable-test=true` and must not have
Compose project or service labels. A missing or unclaimable task exits without
claiming another queue item. Before that one-shot path exits successfully, it
rereads the exact provisioning task and Tenant/Workspace anchor and runs the
provisioner's `--verify-ready-only` check. That check confirms the existing
owner-private state matches the central Tenant, Workspace, database identity,
credential references, and port, and that the volume marker and Docker volume
belong to the Tenant's Compose project. It is read-only: missing or mismatched
state/volume fails without regenerating credentials, starting Compose, or
changing either READY task or binding. The continuous local worker remains the
normal path for the Modern Compose database.

Each Tenant uses a separate Compose project and persistent volume named from
the Tenant UUID. PostgreSQL publishes only on `127.0.0.1`. Its bridge network
disables IP masquerading so the host can reach the explicit loopback mapping
without granting the container outbound NAT. The port remains fixed for
retries. The tool refuses a volume without a central binding, a binding without
matching private local state, identity mismatches, and unsafe existing roles.
It never removes a volume or recreates credentials over existing state. Once
volume creation begins, it records that fact; if the volume later disappears,
provisioning stops for manual inspection instead of recreating an empty
database. A `READY` binding also fails if its local volume is missing.

The central database is consulted to verify the Tenant/Workspace relationship
and to advance the binding lifecycle with a version check. Each business
database has separate passwords for `nexa_tenant_bootstrap_admin`,
`nexa_migrator`, `nexa_runtime`, and `nexa_policy_snapshot_writer`. The
bootstrap password is used only by that isolated PostgreSQL container; Flyway
runs as `nexa_migrator`; API runtime credentials resolve only to
`nexa_runtime`. The snapshot writer has its own private properties file and
gets only the V4 identity/anchor reads plus snapshot SELECT/INSERT/UPDATE
grants. It does not reuse the runtime secret reference. Local provisioning
checks the writer role but does not copy BC01 settings or create snapshot rows.
The central `.env.local` credentials are not written to Tenant files or
supplied to Tenant database pools.

The central database also has a dedicated `nexa_tenant_database_provisioner`
login for the local provisioning worker and its child provisioner. It can read
the Tenant provisioning queues and update only their lifecycle columns; it
cannot create queue tasks or change their Tenant/Workspace ownership. The API's
`nexa_runtime` login retains queue reads and atomic inserts scoped to the active
Tenant/Workspace during organization activation, but cannot update queued work.
The two passwords are separate. The worker reads the provisioner password
from the private local environment and passes it to its child through a private
pipe. Both send the password over stdin to the transient central PostgreSQL
shell, which validates the generated Base64 format and writes a mode-0600
temporary passfile. `psql` receives only the passfile path through `PGPASSFILE`,
not the password in its environment or arguments. An exit trap removes the file
after success or failure; neither container environment nor Docker arguments
contain the password.
Central database access sets the Tenant and Workspace scope for each
provisioning command. This role is local opt-in
plumbing; Render still has no provisioning worker and no production cutover is
implemented.

Credentials and provisioning state live under the ignored
`.local/tenant-databases/<tenant-uuid>/` directory. The tool creates that
directory with mode `0700` and its files with mode `0600`. The local Java
runtime credentials provider accepts only a unique opaque `local-tenant-db:`
reference, owner-only files, the `nexa_runtime` role, a loopback JDBC URL for
host-side provisioning, and the UUID-bound `tenant-db-<uuid>` network alias for
API pools. The separate local policy-snapshot writer provider resolves by
Tenant UUID and physical database identity and accepts only its own owner-only
file, role, and loopback URL. The Modern API container does not mount the host
credential tree. A Compose helper reads that tree read-only, copies runtime,
policy-writer, and enabled worker property files into a named volume with
owner-only permissions for API UID `10001`, then the API mounts that volume
read-only. A network-isolated helper stays alive and syncs each Tenant
directory with staged creation and per-file atomic replacement; a newly
provisioned Tenant becomes visible without Docker socket access or API restart.
Reservation expiry uses a separate `reservation-expiry-worker.properties`
credential, `nexa_warehouse_reservation_expiry_worker` role, and V27 table and
column grants. Its local router is enabled only with Warehouse Operations and
requires the central READY binding, READY Workspace scope, and matching
physical Workspace anchor. It keeps a routed transaction open while each
reservation runs in its own transaction, so its configured maximum pool size
must be at least two; the local configuration rejects smaller values.
Bootstrap-admin and migrator credentials stay on the host. Running
`ops/compose/scripts/modern-up.sh` refreshes the projection and restarts the
helper/API. On the local Spring profile, explicitly enabled paths use the
Tenant router; the central database remains the global default, with no
central fallback for a selected Tenant route. Other profiles do not activate
this local router.

Provisioning records `PROVISIONING` before starting the Tenant database. It
loads the checked-in `tenant-business-migration-requirements.properties`
manifest, verifies the SQL asset for every migration required by the active
Tenant capabilities, applies the available Flyway migrations, and requires
every manifest version to be recorded successfully. Current manifest requires
these versions and capabilities:

- V1 `tenant-identity`; V2 `tenant-workspace`; V3 `tenant-business`.
- V4 `sales-purchase-request-expiry`; V5 `buyer-wallet`.
- V7 `wallet-purchase-request-tender`; V8 `fulfillment-dispatch-actor`.
- V9 `buyer-wallet-provider-recharge`; V10 `buyer-wallet-recharge-event-outcomes`.
- V11 `tenant-multiple-workspace-anchors`; V12 `tenant-business-documents-worker`.
- V13 and V21 `tenant-payments-callback-worker`; V14, V17, V18, V19, V20 and V23
  `tenant-business-traceability-worker`.
- V15 and V23 `tenant-business-notification-projection`; V16 `buyer-wallet-refunds`;
  V22, V24, V25 and V33 `tenant-business`; V26 `tenant-parent-scoped-rls`; V27
  `tenant-reservation-expiry-worker`; V28 `tenant-inbox-event-rls`; V29
  `tenant-buyer-catalog-favorites`; V30 `tenant-change-event-append-only`; V31
  `tenant-document-generation-workspace-rls`; V34 `tenant-buyer-sales-messaging`;
  V35 and V41 `tenant-buyer-delivery-acceptance`; V36
  `tenant-buyer-saved-payment-methods`; V37
  `tenant-client-account-buyer-memberships`; V38 and V39
  `tenant-buyer-personal-address-book`; V40 `tenant-catalog-sku-variant-family`;
  V42 `tenant-payments-callback-worker`; V43 `tenant-buyer-personal-address-book`.
- V44 `tenant-driver-coordinate-retention-worker`, V45 `tenant-business-documents-worker`,
  V46 `tenant-business`, V47 `tenant-business-notification-projection` and
  V48 `tenant-catalog-product-family-images`.
- V49 `tenant-business-documents-worker` and `tenant-business-traceability-worker`.
- V50 `tenant-continuation-deliveries` links subsequent deliveries to their
  original fulfillment within the same Tenant and Workspace. Migrate and verify
  existing bindings against the new digest before serving them.
- V51 is required by `tenant-business` for rejected delivery quantities,
  warehouse receipt and subsequent disposition.
- V52 is required by `tenant-business` for the normalized return expectation
  model. Flyway moves the attempt metadata into a header and keeps all receipt
  IDs, quantities, audit fields and disposition state. Conflicting historical
  metadata for one attempt aborts the transaction.
- V53 is required by `tenant-catalog-product-family-images`. Image bytes,
  ordering and command replay records are retained. The family supplies
  Tenant/Workspace scope.
- V54 is required by `tenant-business` and `tenant-reservation-expiry-worker`.
  Lot quantities and versions stay on the lot state row. The warehouse batch
  keys are retained separately, and the storage zone supplies Tenant/Workspace.
  The expiry worker uses the new restricted lot view to release reservations.
- V55 is required by `tenant-buyer-delivery-acceptance`. Delivery attempts
  supply the scope of handoff tokens and Buyer receipts. The migration preserves
  receipt quantities, token hashes and issuance keys, and sealed POD references.
  An incompatible historical POD link aborts the migration.

- V56 is required by `tenant-business`. Prices retain amount, currency and
  validity. Price items and promotion SKU associations inherit their parent
  scope and reject a SKU from another Workspace.
- V57 is required by the document, payment callback and traceability workers.
  Document metadata retains its number, version, replacement and storage
  reference. The Workspace anchor supplies Tenant scope. Native foreign keys
  reject cross-Workspace document, client and object references.

- V58 is required by `tenant-catalog-sku-variant-family`. Variants inherit
  scope from their ProductFamily. A separate key preserves the workspace-wide
  variant code and the SKU's native family/variant relationship.
- V59 normalizes backing lines and their warehouse positions, retaining the
  requested/backed quantities and each placement. Scope is inherited from
  the backing; SKU and warehouse relationships must agree with it.
- V60 normalizes the SKU base-price history. The original temporal overlap
  constraint, currency, cancellation, source metadata and API conflict code
  are retained.
- V61 normalizes Promotion categories, products, Client Accounts and rules.
  Target links retain native existence keys and require the Promotion scope.

- V62 normalizes seven event/history relations. Each event inherits the scope
  of its owning purchase request, sales order, allocation, dispatch,
  fulfillment, inventory transfer or delivery load. Historical events and
  transfer/load sequence uniqueness are preserved.

- V63 normalizes the delivery attempt lines, continuation lines and delivery
  events. It preserves attempted and received quantities, continuation
  quantities, optional fulfillment references and the current driver arrival
  guard. Parent-local item uniqueness and arrival replay uniqueness remain
  native constraints.

- V64 normalizes payment attempts and events. Both inherit Payment scope;
  attempt sequence and event idempotency keys remain native. The callback
  worker uses its existing restricted grants on the physical records, and
  interactive reads retain the existing SQL interface.

- V65 normalizes commercial push delivery claims and attempts. The subscription
  supplies Tenant and Workspace scope, the claim key is (subscription, event),
  and attempts retain their unique sequence. The traceability worker uses
  restricted columns on the physical records. Runtime projections preserve
  the historical SQL interface.

- V66 normalizes historical product prices. Product supplies the scope,
  and the temporal exclusion constraint remains native. The invoker-security
  view preserves price metadata, cancellation history and existing SQL access.

- V67 normalizes historical product asset references. Product supplies the
  scope, and the asset path remains unique per product. The tenant seed
  importer retains idempotent insertion on the physical key.

- V68 normalizes commitment lines. Commitment provides the scope, preserving
  the quantity, pricing facts, optional purchase request line and the unique
  commitment/SKU key. The write trigger verifies the SKU scope.

- V69 normalizes purchase request and manual sales order draft lines.
  Each draft supplies scope. SKU and product family references retain scoped
  validation, and the unique draft/SKU key and historical snapshots remain.

Drain the old API before applying the candidate migrations through V69.
Validate the new binding before starting the candidate. V54 locks the lot and
referencing tables while it builds and validates the replacement keys. V55
locks the evidence tables and their parents while it validates their links.

The owner authorized a correction to the unreleased RC V54 after CI exposed
an empty scope setting during initial FK validation. The migration owner
temporarily removes FORCE RLS only on each affected child under the DDL
transaction and restores the original state before commit. Earlier V54 RC
checksums were used in disposable tests; any independent developer database
with that earlier checksum must be reconciled before migration. Preserve
historical deployed and restored databases. Use fresh disposable fixtures
for candidate verification.

The read-only `ops/database/audit-normalization.sql` queries catalog constraints
to detect non-superkey functional dependencies implied by validated,
non-null foreign keys. Verify the result on disposable schemas. The method
does not certify all domain dependencies or strict 4NF.

V6 is intentionally absent. V32 is not required by any capability in the
current manifest. The manifest records the exact SQL asset for every required
version. Central V162 `bound_tenant_push_delivery_retry_state` is a
separate migration in the Modern central schema; this manifest applies Tenant
V23 to the Tenant database. Missing assets, unapplied versions, or a manifest digest
mismatch keep the Tenant binding out of `READY`. The CLI repeats these
migration checks during `verify`, before the script can mark the binding
`READY`. It then seeds and verifies the Tenant database identity and Workspace
scope anchor, verifies the runtime role can read those metadata rows but cannot
write them, and checks that the separate policy-snapshot writer role has only
its V4 grants. The provisioner leaves the V4 snapshot empty. An empty local snapshot means no
centrally validated policy projection has been refreshed; it does not mean the
central BC01 policy is absent or undefined. The central source remains
`tenant_management.operational_settings`: a refresh must read its current
version and value, or confirm that the setting is absent (which uses the V4
three-day default), before a business write can use the policy. The business
transaction must also provide the matching snapshot revision. The provisioner
does not perform this refresh. Current Tenant-bound purchase-request
transitions, material-change commands, draft submission, and Purchase Request
conversion invoke the resolver, which refreshes the snapshot and installs its
matching revision in the business transaction. V4's trigger rejects
policy-sensitive writes without a validated, matching snapshot. The
provisioner rechecks the central relationship and
marks the binding `READY` with a compare-and-set version transition. Any
failure after provisioning begins attempts the same version-checked transition
to `FAILED`. Retry a `FAILED` binding only with `--retry-failed` and the same
Tenant, Workspace, port, and private local credentials. A `READY` binding is
left unchanged while its verified schema-manifest digest matches the active
manifest. When `modern-up.sh` detects a changed digest, it requeues only the
matching `READY` provisioning task for that `READY` Tenant binding. The worker
migrates the existing local database, preserving its identity, port, volume,
and Workspace anchors; routing stays fail-closed until the binding is verified
`READY` with the new digest. This reconciliation is part of the local setup
flow; no production provisioning worker or cutover is claimed.

`READY` means the local physical database, schema versions in the active
capability manifest, identity, Workspace anchor, runtime role, and dedicated
writer role passed provisioning checks. Any newly enabled Tenant capability
must add its required versions and exact SQL assets to that manifest before
the local provisioner can mark a database `READY`. This is schema-provisioning
evidence, not proof that every API path is wired or accepted. A routed
purchase-request command also depends on the current BC01 policy source and a
matching per-transaction revision; the request-time resolver performs that
refresh. See the
[routing foundation](../docs/architecture/tenant-database-routing-foundation.md)
for the broader boundary and cutover limits.

The local provider and `READY` state are provisioning evidence for this local
database only. They do not establish production readiness, business-data
extraction, complete system acceptance, or API cutover. Local secret rotation
is not automated by this tool; do not edit the binding or credential files to
simulate a rotation.

## Retención de coordenadas por tenant

Con `local` y `nexa.tenant-business.fulfillment-delivery.enabled=true`, el
scheduler de BC-06 recorre workspaces READY y ejecuta lotes de hasta 1000
coordenadas vencidas cada 30 segundos (configurable mediante
`nexa.fulfillment.coordinate-retention-worker-delay-ms`). Un bloqueo de filas se
interrumpe tras dos segundos; cada operación SQL tiene un límite de cinco
segundos y la transacción, de diez segundos. El barrido pagina 50 workspaces;
no garantiza un plazo exacto de borrado cuando hay varios lotes o indisponibilidad.

V44 y el manifiesto actualizado requieren el rol dedicado y el secreto
`driver-coordinate-retention-worker.properties`, propietario exclusivo con
modo 600 dentro del directorio del tenant de modo 700. El aprovisionador local
prepara el rol antes de migrar y la proyección de credenciales incluye el
archivo. La API no recibe la contraseña de administración. Un estado READY con
manifiesto anterior es rechazado hasta completar la actualización.

Para instalaciones locales existentes, usar el procedimiento de actualización
del aprovisionador descrito en este documento, con respaldo y configuración
revisados. No ejecutar SQL manual para marcar READY o copiar el secreto de otro
tenant. Credenciales parcialmente presentes o un rol sin su secreto privado
exigen revisión; el script no los regenera silenciosamente. Cloud sigue sin
activar este worker.

## Tenant document object storage

The local Tenant document composition requires an explicitly provisioned private
S3-compatible resource for each Tenant. It does not inherit the global
`nexa.object-storage` bucket, filesystem root or credentials. The shared API
process still holds these credentials; this is resource and credential
separation, not a separate operating-system process per Tenant.

Set `nexa.tenant-business.object-storage.registry-directory` (or
`NEXA_TENANT_BUSINESS_OBJECT_STORAGE_REGISTRY_DIRECTORY`) to an absolute,
operator-managed registry directory, owned by the API process user with mode
`0700`. A host-only option is the ignored `.local/tenant-object-storage/`; a private
directory outside the checkout is also supported. Mount it read-only into the API when using Compose; it is not populated
by the database provisioner. For the current API image, descriptor ownership must
match runtime UID `10001` (`nexa`), including the registry directory; mount the
explicit absolute container path read-only and set the configuration to that
path. Do not change the runtime user or relax permissions to make access work.
Keep private bindings out of tracked source and build artifacts; copy them only
to a backup destination explicitly approved for secrets. No existing Tenant
bucket, credential or marker is provisioned by this change.
Modern Compose mounts `nexa-modern-tenant-object-storage-registry` read-only at
`/run/secrets/tenant-object-storage`. The GitHub fixture alone generates a
dedicated bucket, limited credentials and identity marker, verifies the scoped
object policy, and starts a pinned loopback-only proxy for the disposable MinIO
service. Existing local resources require explicit operator provisioning.

Each `<tenant-uuid>.properties` file must be owned by that same user, mode
`0600` or `0400`, with no symlinks. It contains exactly these properties:

| Property | Meaning |
| --- | --- |
| `tenant-id` | Exact canonical Tenant UUID |
| `resource-id` | Independently provisioned resource UUID |
| `revision` | Positive descriptor revision; advance for an approved change |
| `state` | `READY` to permit IO; any other state rejects access |
| `endpoint` | Explicit HTTPS S3 endpoint; HTTP permitted only on loopback for local fixtures |
| `bucket` | Dedicated private Tenant bucket |
| `region` | Configured signing region |
| `access-key`, `secret-key` | Dedicated Tenant credentials, never root/admin credentials |

The operator provisions the bucket and its identity object before configuring a
READY descriptor. The identity key is
`.nexa-resource-identity/<resource-uuid>`; its exact UTF-8 content is the Tenant
UUID, newline, resource UUID, newline. The Tenant credential may read this
identity object but must not overwrite or delete it. Its policy must permit
GetObject/PutObject/DeleteObject only on its own ordinary document/evidence
objects, with no other Tenant bucket access or resource-administration rights.
The runtime reads the identity marker during explicit IO preflight and before each IO; it does not create or
modify buckets, users, policies or markers. A marker alone is not evidence that
the provider policy enforces these restrictions. The [S3 policy examples](https://docs.aws.amazon.com/AmazonS3/latest/userguide/example-policies-s3.html) describe resource-specific authorization.

Server authority and the READY database route are checked before preparing a
request storage capability; workers check READY scope before storage preflight
and again through their database router. Metadata-only document operations validate the private descriptor without requiring a provider network probe. Uploads, deletes, lazy stream opens and background IO preflight the physical marker before their Tenant transaction. The captured capability accepts only
`documents/<tenant>/<workspace>/<uuid>.<extension>` and
`evidence/quarantine/<tenant>/<workspace>/<uuid>/<uuid>.bin` keys for its exact
scope. Every IO rereads the descriptor and checks its captured revision and
identity. A missing descriptor, unknown Tenant, suspended resource, changed
binding or identity mismatch fails closed. A lazy download repeats server
access and object authorization before opening its stream. An already opened
stream has its normal stream lifetime; no continuous revocation guarantee is
claimed.

The existing `bucket_name` metadata field stores a logical resource alias:
`tenant-resource:<resource-uuid>:<SHA-256 of endpoint, newline, bucket>`. It is
not the literal bucket name. Reads, evidence scans and deletes require that
persisted alias to match the current binding, so changing the resource or its
locator does not silently redirect existing objects. Existing singleton
`nexa-private` metadata is not automatically migrated. Resource replacement or
relocation requires an explicit object/metadata migration and verification;
changing descriptors or copying a marker does not perform that migration.
Trusted operators can replace configuration and provider state, so this is not
an immutability guarantee against an authorized operator changing both.

This resolver is local-profile composition. Cloud Tenant document capabilities
remain disabled until their resource registry, dedicated credentials and
provider authorization are explicitly composed and verified. The database
provisioner does not certify object-storage readiness.

The disposable provider-policy check is:

```sh
./mvnw -Dnexa.tenant-storage.integration.enabled=true -Dtest=TenantMinioObjectStorageIsolationIT test
```

It requires Docker and the local test image built from
`ops/compose/minio-community`. It verifies the local fixture's two buckets and
two dedicated users, including cross-bucket denial and immutable identity
markers; it does not verify an AWS account or a deployed storage policy.
Tenant migration V45 adds the document worker's SELECT on only
`object_key`, `tenant_id`, `workspace_id` and `bucket_name` for resource identity
verification. Forced RLS remains active; no content metadata SELECT is added.
