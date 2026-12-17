# Developer scripts

Script paths stay at their current locations because workflow and developer
commands reference them directly.

## Environment setup

- `setup-local-environment.sh` prepares local runtime configuration.
- `generate-local-env.sh` creates local environment values.
- `generate-local-signing-keys.sh` creates local signing keys.

## Local identities and access

- `reset-local-demo-identities.sh` resets local demo identities.
- `show-local-access.sh` displays local access details.
- `verify-local-access.sh`, `verify-local-demo-logins.sh` and
  `verify-local-workspace.sh` check local access setup.

## Security and evidence

- `verify-local-security.sh` runs local security checks.
- `create-review-snapshot.sh` creates a review evidence snapshot.
- `generate-tenant-business-baseline-v3.sh` regenerates and verifies the additive
  Tenant schema baseline from a fresh central V146 Testcontainers database.

Use only the commands needed for the task. Reset scripts change local demo
data; they are not part of routine verification.

## Disposable HTTP fixture for client checks

`python3 scripts/disposable-http-fixture.py start --seconds 1800` starts a new
loopback HTTP API and only its own disposable central PostgreSQL, two independent
Tenant PostgreSQL servers, an S3-compatible fixture and a local SMTP capture server. It does not load
`.env.local`, use existing Tenant data, or connect to deployed resources. Docker,
JDK 25 and the existing Maven test dependencies are required. Build the local
provider fixture image from `ops/compose/minio-community` first.

The runner prints only the path to a mode-`0600` connection file in its private
`/private/tmp/nexa-http-fixture-*` directory. That file contains the random
fixture password, test identities, Tenant identifiers, and host/Android-emulator
origins. Read it locally; do not paste or commit its contents. The API listens on
host `127.0.0.1` with a dynamically allocated port; Android emulators use the
listed `http://10.0.2.2:<port>` origin. Devices require an explicit ADB reverse
mapping and the host loopback origin, not a LAN bind.

Add `--dispatch` to `start` to prepare a delivery through the API in Tenant A.
The private connection file then includes `dispatch-fulfillment-id` and
`dispatch-delivery-id`. The delivery belongs to the listed Logistics actor
and starts in `DISPATCHED` so the client can start transit.

`start --staging` prepares the separate Dispatch and Driver actors and two
internal operators. Before reporting ready it checks distinct PostgreSQL
clusters for the central database and both Tenants, and verifies an HTTP catalog
write in each physical Tenant database. See [local staging](../ops/staging-and-capacity.md#staging-local-reproducible).

```sh
python3 scripts/disposable-http-fixture.py status --state-directory /private/tmp/nexa-http-fixture-REPLACE
python3 scripts/disposable-http-fixture.py stop --state-directory /private/tmp/nexa-http-fixture-REPLACE
```

Stop sends only a stop marker to that fixture. The Java test closes its owned
resources and removes the connection file. The maximum lifetime is one hour;
provider and database credentials are generated per run. Private runner logs
remain available for diagnosis. A fixture is ready only after its real HTTP
identity, customer-specific catalog offer and document-evidence upload/download smoke checks pass.
The test-only provisioning helper creates a dedicated bucket, restricted user,
read-only physical identity marker and private descriptor for each Tenant. It
never provisions an existing provider or authorizes cloud composition.

The non-interactive verification is:

```sh
./mvnw -Dnexa.integration.enabled=true -Dnexa.http-fixture.enabled=true \
  -Dtest=DisposableHttpTenantFixtureIT test
```

This verifies a reproducible local HTTP path. It does not replace all API
integration tests, mobile device verification or Product/System Acceptance.
