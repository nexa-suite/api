#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

API_DIRECTORY="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd -- "$API_DIRECTORY"

fail() { printf '%s\n' "$1" >&2; exit 1; }
mask_secret() { printf '::add-mask::%s\n' "$1"; }
random_secret() { openssl rand -hex 32; }
random_base64_secret() { openssl rand -base64 32 | tr -d '\r\n'; }

[[ "${GITHUB_ACTIONS:-}" == true ]] || fail 'This fixture preparation helper is restricted to GitHub Actions.'
[[ -n "${GITHUB_WORKSPACE:-}" && "$(cd -- "$GITHUB_WORKSPACE" && pwd)" == "$API_DIRECTORY" ]] \
	|| fail 'GitHub Actions workspace must be this API checkout.'
[[ -f "${GITHUB_ENV:-}" && ! -L "$GITHUB_ENV" ]] || fail 'GitHub Actions environment file is unavailable.'
BASE_URL=http://127.0.0.1:8080
for path in .env.local .local-keys .local; do
	[[ ! -e "$path" && ! -L "$path" ]] || fail "Refusing to reuse existing CI-local state at $path."
done

unset postgres_password
postgres_password="$(random_secret)"
unset runtime_password
runtime_password="$(random_secret)"
migrator_password="$(random_secret)"
documents_reader_password="$(random_secret)"
workspace_scope_reader_password="$(random_secret)"
internal_operator_database_password="$(random_secret)"
tenant_database_provisioner_password="$(random_base64_secret)"
reset_throttle_key="$(random_secret)"
notification_outbox_key="$(random_secret)"
system_operator_token="$(random_secret)"
minio_root_user="ci$(openssl rand -hex 8)"
minio_root_password="$(random_secret)"
owner_password="$(random_secret)"
tenant_admin_password="$(random_secret)"
sales_password="$(random_secret)"
warehouse_password="$(random_secret)"
logistics_password="$(random_secret)"
buyer_password="$(random_secret)"

for secret in \
	"$postgres_password" "$runtime_password" "$migrator_password" "$documents_reader_password" \
	"$workspace_scope_reader_password" "$internal_operator_database_password" "$tenant_database_provisioner_password" "$reset_throttle_key" \
	"$notification_outbox_key" "$system_operator_token" "$minio_root_user" "$minio_root_password" \
	"$owner_password" "$tenant_admin_password" "$sales_password" \
	"$warehouse_password" "$logistics_password" "$buyer_password"; do
	mask_secret "$secret"
done

mkdir -m 750 .local-keys
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out .local-keys/access-token-private.pem >/dev/null 2>&1
openssl pkey -in .local-keys/access-token-private.pem -pubout -out .local-keys/access-token-public.pem >/dev/null 2>&1
# The API image runs as UID 10001 and belongs to GID 1000; keep signing keys
# private to that runtime group and the owner of the ephemeral CI checkout.
if command -v sudo >/dev/null 2>&1; then
	sudo chgrp 1000 .local-keys/access-token-private.pem .local-keys/access-token-public.pem
else
	chgrp 1000 .local-keys/access-token-private.pem .local-keys/access-token-public.pem
fi
if command -v sudo >/dev/null 2>&1; then
	sudo chgrp 1000 .local-keys
else
	chgrp 1000 .local-keys
fi
chmod 750 .local-keys
chmod 640 .local-keys/access-token-private.pem .local-keys/access-token-public.pem

cat > .env.local <<EOF
NEXA_DATABASE_URL=jdbc:postgresql://localhost:5432/nexa
NEXA_DATABASE_USERNAME=nexa_runtime
NEXA_DATABASE_PASSWORD=$postgres_password
NEXA_MODERN_POSTGRES_DB=nexa
NEXA_MODERN_POSTGRES_USER=nexa
NEXA_MODERN_POSTGRES_PASSWORD=$postgres_password
NEXA_DATABASE_RUNTIME_PASSWORD=$runtime_password
NEXA_DATABASE_MIGRATOR_USERNAME=nexa_migrator
NEXA_DATABASE_MIGRATOR_PASSWORD=$migrator_password
NEXA_BUSINESS_DOCUMENTS_SCOPE_READER_PASSWORD=$documents_reader_password
NEXA_WORKSPACE_SCOPE_READER_PASSWORD=$workspace_scope_reader_password
NEXA_INTERNAL_OPERATOR_DATABASE_PASSWORD=$internal_operator_database_password
NEXA_TENANT_DATABASE_PROVISIONER_PASSWORD=$tenant_database_provisioner_password
NEXA_MINIO_ROOT_USER=$minio_root_user
NEXA_MINIO_ROOT_PASSWORD=$minio_root_password
NEXA_OBJECT_STORAGE_BUCKET=nexa-private
NEXA_TENANT_BUSINESS_OBJECT_STORAGE_REGISTRY_DIRECTORY=/run/secrets/tenant-object-storage
NEXA_MODERN_SPRING_PROFILE=local,minio
NEXA_SECURITY_ISSUER=http://127.0.0.1:8080
NEXA_SECURITY_AUDIENCE=nexa-local
NEXA_PASSWORD_RESET_THROTTLE_KEY=$reset_throttle_key
NEXA_NOTIFICATION_OUTBOX_KEY=$notification_outbox_key
NEXA_SYSTEM_OPERATOR_TOKEN=$system_operator_token
NEXA_SECURITY_RSA_PUBLIC_KEY=./.local-keys/access-token-public.pem
NEXA_SECURITY_RSA_PRIVATE_KEY=./.local-keys/access-token-private.pem
NEXA_BCRYPT_STRENGTH=12
NEXA_DEV_BOOTSTRAP_ENABLED=true
NEXA_DEV_TENANT_NAME=ICISA
NEXA_DEV_TENANT_SLUG=icisa
NEXA_DEV_WORKSPACE_NAME=ICISA
NEXA_DEV_WORKSPACE_SLUG=icisa
NEXA_DEV_OWNER_EMAIL=owner@icisa.test
NEXA_DEV_OWNER_PASSWORD=$owner_password
NEXA_DEV_TENANT_ADMIN_EMAIL=tenant-admin@icisa.test
NEXA_DEV_TENANT_ADMIN_PASSWORD=$tenant_admin_password
NEXA_DEV_SALES_EMAIL=sales@icisa.test
NEXA_DEV_SALES_PASSWORD=$sales_password
NEXA_DEV_WAREHOUSE_EMAIL=warehouse@icisa.test
NEXA_DEV_WAREHOUSE_PASSWORD=$warehouse_password
NEXA_DEV_LOGISTICS_EMAIL=logistics@icisa.test
NEXA_DEV_LOGISTICS_PASSWORD=$logistics_password
NEXA_DEV_BUYER_EMAIL=buyer@icisa.test
NEXA_DEV_BUYER_PASSWORD=$buyer_password
NEXA_ALLOWED_ORIGINS=http://localhost:4200,http://localhost:4300
NEXA_SMTP_HOST=modern-mailpit
NEXA_SMTP_REQUIRED=false
NEXA_OTEL_METRICS_ENABLED=false
NEXA_PAYMENTS_PROVIDER=deterministic
NEXA_CLAMAV_HOST=modern-clamav
EOF
chmod 600 .env.local

{
	printf 'NEXA_SECURITY_LOAD_COMPOSE_STARTED=true\n'
	printf 'BASE_URL=%s\n' "$BASE_URL"
	printf 'NEXA_DEV_WORKSPACE=icisa\nNEXA_LOAD_WORKSPACE=icisa\n'
	printf 'NEXA_DEV_OWNER_EMAIL=owner@icisa.test\nNEXA_LOAD_OWNER_EMAIL=owner@icisa.test\n'
	printf 'NEXA_DEV_OWNER_PASSWORD=%s\nNEXA_LOAD_OWNER_PASSWORD=%s\n' "$owner_password" "$owner_password"
	printf 'NEXA_DEV_TENANT_ADMIN_EMAIL=tenant-admin@icisa.test\n'
	printf 'NEXA_DEV_TENANT_ADMIN_PASSWORD=%s\n' "$tenant_admin_password"
	printf 'NEXA_DEV_SALES_EMAIL=sales@icisa.test\nNEXA_LOAD_SALES_EMAIL=sales@icisa.test\n'
	printf 'NEXA_DEV_SALES_PASSWORD=%s\nNEXA_LOAD_SALES_PASSWORD=%s\n' "$sales_password" "$sales_password"
	printf 'NEXA_DEV_WAREHOUSE_EMAIL=warehouse@icisa.test\nNEXA_LOAD_WAREHOUSE_EMAIL=warehouse@icisa.test\n'
	printf 'NEXA_DEV_WAREHOUSE_PASSWORD=%s\nNEXA_LOAD_WAREHOUSE_PASSWORD=%s\n' "$warehouse_password" "$warehouse_password"
	printf 'NEXA_DEV_LOGISTICS_EMAIL=logistics@icisa.test\nNEXA_LOAD_LOGISTICS_EMAIL=logistics@icisa.test\n'
	printf 'NEXA_DEV_LOGISTICS_PASSWORD=%s\nNEXA_LOAD_LOGISTICS_PASSWORD=%s\n' "$logistics_password" "$logistics_password"
	printf 'NEXA_DEV_BUYER_EMAIL=buyer@icisa.test\nNEXA_LOAD_BUYER_EMAIL=buyer@icisa.test\n'
	printf 'NEXA_DEV_BUYER_PASSWORD=%s\nNEXA_LOAD_BUYER_PASSWORD=%s\n' "$buyer_password" "$buyer_password"
	printf 'NEXA_OBJECT_STORAGE_ENDPOINT=http://127.0.0.1:9000\nNEXA_OBJECT_STORAGE_BUCKET=nexa-private\n'
} >> "$GITHUB_ENV"

./ops/compose/scripts/modern-up.sh api-runtime

api_ready=0
for _ in $(seq 1 300); do
	if curl --fail --silent --show-error --max-time 3 "$BASE_URL/actuator/health/readiness" >/dev/null 2>&1; then
		api_ready=1
		break
	fi
	sleep 2
done
[[ "$api_ready" == 1 ]] || fail 'Compose API did not reach readiness within 10 minutes.'

compose_file=ops/compose/modern.compose.yml
compose() { docker compose --env-file .env.local -f "$compose_file" "$@"; }
central_psql() {
	{
		printf '%s\n' "$runtime_password"
		cat
	} | compose exec -T modern-postgres sh -ec '
		unset password PGPASSWORD
		umask 077
		passfile="$(mktemp)" || exit 70
		cleanup() {
			status=$?
			trap - EXIT HUP INT TERM
			rm -f -- "$passfile" || status=70
			exit "$status"
		}
		trap cleanup EXIT
		trap "exit 129" HUP
		trap "exit 130" INT
		trap "exit 143" TERM
		chmod 600 "$passfile" || exit 70
		IFS= read -r password || exit 70
		case "$password" in *[!A-Fa-f0-9]*) exit 70 ;; esac
		[ "${#password}" -eq 64 ] || exit 70
		printf "localhost:*:*:nexa_runtime:%s\\n" "$password" > "$passfile" || exit 70
		unset password
		PGPASSFILE="$passfile" psql -X -qAt -w -v ON_ERROR_STOP=1 \
			-U nexa_runtime -d nexa "$@"
	' sh "$@"
}
report_provisioning_failure() {
	local diagnostic worker_log safe_lines tenant_database_container_id tenant_database_state tenant_database_log
	local -a tenant_database_containers=()
	if diagnostic="$(central_psql -v tenant_id="$tenant_id" -v workspace_id="$workspace_id" <<'SQL' 2>/dev/null
SET app.current_tenant_id = :'tenant_id';
SET app.current_workspace_id = :'workspace_id';
SELECT coalesce(binding.lifecycle_state, 'MISSING') || '|'
       || coalesce(provisioning.status, 'MISSING') || '|'
       || coalesce(provisioning.attempt_count::text, '-') || '|'
       || coalesce(provisioning.failure_code, '-') || '|'
       || coalesce(anchor.status, 'MISSING') || '|'
       || coalesce(anchor.attempt_count::text, '-') || '|'
       || coalesce(anchor.failure_code, '-')
  FROM (SELECT :'tenant_id'::UUID AS tenant_id, :'workspace_id'::UUID AS workspace_id) scope
  LEFT JOIN tenant_management.tenant_business_database_binding binding
    ON binding.tenant_id=scope.tenant_id
  LEFT JOIN tenant_management.tenant_business_database_provisioning_task provisioning
    ON provisioning.tenant_id=scope.tenant_id AND provisioning.workspace_id=scope.workspace_id
  LEFT JOIN tenant_management.tenant_business_database_workspace_anchor_task anchor
    ON anchor.tenant_id=scope.tenant_id AND anchor.workspace_id=scope.workspace_id;
SQL
	)"; then
		printf 'Provisioning diagnostic (binding|task|attempt|task-code|anchor|attempt|anchor-code): %s\n' \
			"$(printf '%s' "$diagnostic" | tr -cd 'A-Za-z0-9_|.-')" >&2
	else
		printf '%s\n' 'Provisioning diagnostic query failed; no database error details were emitted.' >&2
	fi
	mapfile -t tenant_database_containers < <(docker ps -aq \
		--filter "label=com.docker.compose.project=nexa-tenant-db-$tenant_id" \
		--filter 'label=com.docker.compose.service=tenant-database' || true)
	if [[ "${#tenant_database_containers[@]}" == 1 ]]; then
		tenant_database_container_id="${tenant_database_containers[0]}"
		tenant_database_state="$(docker inspect --format '{{.State.Status}}|{{.State.ExitCode}}|{{.State.OOMKilled}}|{{.RestartCount}}|{{if .State.Health}}{{.State.Health.Status}}{{else}}no-healthcheck{{end}}' \
			"$tenant_database_container_id" 2>/dev/null || printf 'unavailable')"
		printf 'Tenant PostgreSQL container state (status|exit|oom|restarts|health): %s\n' \
			"$(printf '%s' "$tenant_database_state" | tr -cd 'A-Za-z0-9_|.-')" >&2
		tenant_database_log="$(docker logs --tail 100 "$tenant_database_container_id" 2>&1 \
			| grep -Ei 'FATAL:|PANIC:|database system|no space|permission denied|could not|killed|shut down|ready to accept' \
			| tail -n 12 \
			| sed -E \
				-e 's/[[:alnum:]._%+-]+@[[:alnum:].-]+\.[[:alpha:]]{2,}/[EMAIL]/g' \
				-e 's/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/[UUID]/g' \
				-e 's/(password|secret|token|credential|authorization)[^:= ]*([:=])[[:space:]]*[^[:space:]]+/\1=[REDACTED]/Ig' \
				-e 's#jdbc:[^[:space:]]+#[JDBC_URL]#Ig' \
			| cut -c 1-320 || true)"
		if [[ -n "$tenant_database_log" ]]; then
			printf 'Sanitized Tenant PostgreSQL diagnostics:\n%s\n' "$tenant_database_log" >&2
		else
			printf '%s\n' 'No safe Tenant PostgreSQL failure lines were available.' >&2
		fi
	else
		printf 'Tenant PostgreSQL container count for scoped project: %s\n' "${#tenant_database_containers[@]}" >&2
	fi
	worker_log="$API_DIRECTORY/.local/tenant-provisioning-worker/worker.log"
	if [[ -f "$worker_log" && ! -L "$worker_log" ]]; then
		safe_lines="$(grep -Ei 'PROVISIONER_FAILURE:|provisioning.*failed|failed to|could not|must be|requires|unsupported|invalid|unavailable|refusing|cannot|unable|error|exception|migration.*(error|fail)' "$worker_log" \
			| tail -n 30 \
			| sed -E \
				-e 's/[[:alnum:]._%+-]+@[[:alnum:].-]+\.[[:alpha:]]{2,}/[EMAIL]/g' \
				-e 's/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/[UUID]/g' \
				-e 's/(password|secret|token|credential|authorization)[^:= ]*([:=])[[:space:]]*[^[:space:]]+/\1=[REDACTED]/Ig' \
				-e 's#jdbc:[^[:space:]]+#[JDBC_URL]#Ig' \
			| cut -c 1-320 || true)"
		if [[ -n "$safe_lines" ]]; then
			printf 'Sanitized provisioning worker diagnostics:\n%s\n' "$safe_lines" >&2
		else
			printf '%s\n' 'No safe provisioning failure lines were available in the worker log.' >&2
		fi
	else
		printf '%s\n' 'Provisioning worker log was unavailable or unsafe; contents were not read.' >&2
	fi
}

identity=''
for _ in $(seq 1 60); do
	if identity="$(central_psql -v tenant_slug=icisa -v workspace_slug=icisa \
		-v buyer_email=buyer@icisa.test <<'SQL'
BEGIN;
SET app.bootstrap_tenant_slug = :'tenant_slug';
SET app.workspace_lookup_slug = :'workspace_slug';
SELECT set_config(
	'app.access_context_user_id',
	coalesce((
		SELECT buyer.id::text
		  FROM iam.user_account buyer
		 WHERE buyer.normalized_email=lower(:'buyer_email') AND buyer.status='ACTIVE'
	 LIMIT 1
	), '00000000-0000-0000-0000-000000000000'),
	true
) AS _access_context_user_id \gset
SELECT count(*)::text || '|' || min(tenant.id::text) || '|' || min(workspace.id::text)
       || '|' || min(buyer.id::text) || '|' || min(membership.id::text)
  FROM tenant_management.tenant tenant
  JOIN tenant_management.workspace workspace ON workspace.tenant_id=tenant.id
  JOIN tenant_management.workspace_membership membership ON membership.workspace_id=workspace.id
  JOIN iam.user_account buyer ON buyer.id=membership.user_id
 WHERE tenant.slug=:'tenant_slug' AND tenant.status='ACTIVE'
   AND workspace.slug=:'workspace_slug' AND workspace.status='ACTIVE'
   AND buyer.normalized_email=lower(:'buyer_email') AND buyer.status='ACTIVE'
   AND membership.membership_type='BUYER' AND membership.status='ACTIVE';
COMMIT;
SQL
	)"; then
		IFS='|' read -r identity_count tenant_id workspace_id buyer_user_id buyer_membership_id <<< "$identity"
		if [[ "$identity_count" == 1 ]]; then break; fi
		[[ "$identity_count" == 0 ]] || fail 'Local bootstrap resolved more than one active scoped Buyer identity.'
	fi
	identity=''
	sleep 2
done
[[ -n "$identity" && "${identity_count:-}" == 1 ]] || fail 'Local bootstrap Tenant, Workspace, and Buyer identity did not become available.'
for value in "$tenant_id" "$workspace_id" "$buyer_user_id" "$buyer_membership_id"; do
	[[ "$value" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]] \
		|| fail 'Local bootstrap returned an invalid scoped fixture identity.'
done
printf '%s\n' 'Resolved one active local Tenant, Workspace, and Buyer membership.'

provision_state=''
for _ in $(seq 1 270); do
	if provision_state="$(central_psql -v tenant_id="$tenant_id" -v workspace_id="$workspace_id" <<'SQL' 2>/dev/null
SET app.current_tenant_id = :'tenant_id';
SET app.current_workspace_id = :'workspace_id';
SELECT coalesce(binding.lifecycle_state, 'MISSING') || '|'
       || coalesce(provisioning.status, 'MISSING') || '|'
       || coalesce(anchor.status, 'MISSING')
  FROM (SELECT :'tenant_id'::UUID AS tenant_id, :'workspace_id'::UUID AS workspace_id) scope
  LEFT JOIN tenant_management.tenant_business_database_binding binding
    ON binding.tenant_id=scope.tenant_id
  LEFT JOIN tenant_management.tenant_business_database_provisioning_task provisioning
    ON provisioning.tenant_id=scope.tenant_id AND provisioning.workspace_id=scope.workspace_id
  LEFT JOIN tenant_management.tenant_business_database_workspace_anchor_task anchor
    ON anchor.tenant_id=scope.tenant_id AND anchor.workspace_id=scope.workspace_id;
SQL
	)"; then
		if [[ "$provision_state" == 'READY|READY|READY' ]]; then break; fi
	else
		provision_state='central-query-unavailable'
	fi
	case "$provision_state" in
		*FAILED*)
			printf 'Tenant provisioning entered a terminal failure state: %s\n' "$provision_state" >&2
			report_provisioning_failure
			fail 'Tenant provisioning failed; inspect the sanitized worker diagnostic above.'
			;;
	esac
	if (( _ % 6 == 0 )); then
		printf 'Waiting for Tenant provisioning and Workspace anchor; current state: %s\n' "$provision_state"
	fi
	sleep 10
done
[[ "$provision_state" == 'READY|READY|READY' ]] \
	|| fail "Tenant binding, provisioning task, and Workspace anchor did not all reach READY within 45 minutes (last state: ${provision_state:-unknown})."

# Provision storage only for the disposable CI tenant. A private descriptor is
# required even for metadata reads; actual object access must prove the resource.
resource_id="$(cat /proc/sys/kernel/random/uuid)"
resource_bucket="nexa-tenant-${tenant_id//-/}"
resource_access_key="tenant$(openssl rand -hex 8)"
resource_secret_key="$(random_secret)"
mask_secret "$resource_access_key"
mask_secret "$resource_secret_key"

if ! {
    printf '%s\n' "$tenant_id" "$workspace_id" "$resource_id" "$resource_bucket" "$resource_access_key" "$resource_secret_key"
    } | compose exec -T modern-minio sh -ec '
        umask 077
        IFS= read -r tenant
        IFS= read -r workspace
        IFS= read -r resource
        IFS= read -r bucket
        IFS= read -r access_key
        IFS= read -r secret_key
        policy_file="$(mktemp)"
        trap '\''rm -f "$policy_file"'\'' EXIT
        marker=".nexa-resource-identity/$resource"
        probe="documents/$tenant/$workspace/ci-storage-probe"
        mc alias set ci-admin http://127.0.0.1:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD"
        mc mb "ci-admin/$bucket"
        printf "%s\n%s\n" "$tenant" "$resource" | mc pipe "ci-admin/$bucket/$marker"
        cat > "$policy_file" <<EOF
{"Version":"2012-10-17","Statement":[
  {"Effect":"Allow","Action":["s3:GetObject","s3:PutObject","s3:DeleteObject"],"Resource":["arn:aws:s3:::$bucket/documents/$tenant/*","arn:aws:s3:::$bucket/evidence/quarantine/$tenant/*"]},
  {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:::$bucket/$marker"},
  {"Effect":"Deny","Action":["s3:PutObject","s3:DeleteObject"],"Resource":"arn:aws:s3:::$bucket/.nexa-resource-identity/*"}
]}
EOF
        mc admin user add ci-admin "$access_key" "$secret_key"
        mc admin policy create ci-admin "$bucket" "$policy_file"
        mc admin policy attach ci-admin "$bucket" --user "$access_key"
        export MC_HOST_ci_tenant="http://$access_key:$secret_key@127.0.0.1:9000"
        expected_marker="$(printf "%s\n%s" "$tenant" "$resource")"
        [ "$(mc cat "ci_tenant/$bucket/$marker")" = "$expected_marker" ]
        printf "%s" "ci-storage-probe" | mc pipe "ci_tenant/$bucket/$probe"
        [ "$(mc cat "ci_tenant/$bucket/$probe")" = "ci-storage-probe" ]
        mc rm --force "ci_tenant/$bucket/$probe"
        if printf "%s\n%s\n" "$tenant" "$resource" | mc pipe "ci_tenant/$bucket/$marker"; then exit 1; fi
        if mc rm --force "ci_tenant/$bucket/$marker"; then exit 1; fi
        [ "$(mc cat "ci_tenant/$bucket/$marker")" = "$expected_marker" ]
    ' >/dev/null 2>&1; then
    fail 'Disposable Tenant object storage provisioning or scoped policy verification failed.'
fi

compose --profile ci-tenant-storage up -d --no-deps modern-tenant-storage-proxy
storage_ready=0
for _ in $(seq 1 30); do
    if compose exec -T modern-api curl --fail --silent --max-time 3 http://127.0.0.1:19000/minio/health/ready >/dev/null 2>&1; then
        storage_ready=1
        break
    fi
    sleep 2
done
[[ "$storage_ready" == 1 ]] || fail 'Disposable Tenant object storage proxy did not reach readiness.'

if ! {
    printf 'tenant-id=%s\nresource-id=%s\nrevision=1\nstate=READY\n' "$tenant_id" "$resource_id"
    printf 'endpoint=http://127.0.0.1:19000\nbucket=%s\nregion=us-east-1\n' "$resource_bucket"
    printf 'access-key=%s\nsecret-key=%s\n' "$resource_access_key" "$resource_secret_key"
    } | docker run --rm -i --network none --user 0:0 --read-only \
        --cap-drop ALL --cap-add CHOWN --cap-add DAC_OVERRIDE --cap-add FOWNER \
        --security-opt no-new-privileges \
        -v nexa-modern-tenant-object-storage-registry:/registry alpine:3.22 sh -ec '
            umask 077
            [ ! -L /registry ] && [ -d /registry ]
            destination="/registry/$1.properties"
            [ ! -e "$destination" ] && [ ! -L "$destination" ]
            temporary="$(mktemp /registry/.descriptor.XXXXXX)"
            trap '\''rm -f "$temporary"'\'' EXIT
            cat > "$temporary"
            chmod 600 "$temporary"
            chown 10001:10001 "$temporary" /registry
            chmod 700 /registry
            mv "$temporary" "$destination"
        ' sh "$tenant_id"; then
    fail 'Disposable Tenant object storage registry could not be published.'
fi
unset resource_access_key resource_secret_key
printf '%s\n' 'Provisioned and verified disposable Tenant-specific object storage.'

maven_image="$(sed -n '1{s/^FROM //;s/ AS build$//;p;}' Dockerfile)"
[[ "$maven_image" =~ @sha256:[0-9a-f]{64}$ ]] || fail 'API Dockerfile does not pin its Maven image by digest.'
mkdir -p -- "$HOME/.m2"
docker run --rm --network container:nexa-modern-api --user "$(id -u):$(id -g)" \
	--env-file "$API_DIRECTORY/.env.local" \
	-e NEXA_DATABASE_URL=jdbc:postgresql://modern-postgres:5432/nexa \
	-e NEXA_DATABASE_USERNAME=nexa_runtime \
	-e "NEXA_DATABASE_PASSWORD=$runtime_password" \
	-e NEXA_DATABASE_RUNTIME_USERNAME=nexa_runtime \
	-e "NEXA_DATABASE_RUNTIME_PASSWORD=$runtime_password" \
	-e NEXA_DATABASE_REQUIRE_LEAST_PRIVILEGE_RUNTIME=true \
	-e NEXA_FLYWAY_ENABLED=false \
	-e NEXA_TENANT_BUSINESS_LOCAL_CREDENTIALS_DIRECTORY=/workspace/.local/tenant-databases \
	-e MAVEN_USER_HOME=/maven-home/.m2 \
	-e MAVEN_CONFIG=/maven-home/.m2 \
	-e MAVEN_OPTS=-Dmaven.repo.local=/maven-home/.m2/repository \
	-v "$HOME/.m2:/maven-home/.m2" \
	-v "$API_DIRECTORY:/workspace" -w /workspace \
	"$maven_image" ./ops/scripts/seed-local-tenant-business-fixtures.sh \
	"$tenant_id" "$workspace_id" "$buyer_user_id" "$buyer_membership_id" CLI-001

tenant_project="nexa-tenant-db-$tenant_id"
tenant_container="$(docker ps --filter "label=com.docker.compose.project=$tenant_project" \
	--filter label=com.docker.compose.service=tenant-database --format '{{.ID}}')"
[[ -n "$tenant_container" && "$tenant_container" != *$'\n'* ]] \
	|| fail 'The provisioned Tenant database container could not be identified uniquely.'
tenant_sql="SET app.current_tenant_id = '$tenant_id'; SET app.current_workspace_id = '$workspace_id'; SELECT string_agg(warehouse.id::text, ',' ORDER BY warehouse.id) FROM warehouse.warehouse warehouse WHERE warehouse.tenant_id = '$tenant_id'::UUID AND warehouse.workspace_id = '$workspace_id'::UUID AND warehouse.code = 'ICISA-COLD-01' AND warehouse.status = 'ACTIVE';"
warehouse_ids="$(docker exec "$tenant_container" sh -ec '
	unset password PGPASSWORD
	umask 077
	passfile="$(mktemp)" || exit 70
	cleanup() {
		status=$?
		trap - EXIT HUP INT TERM
		rm -f -- "$passfile" || status=70
		exit "$status"
	}
	trap cleanup EXIT
	trap "exit 129" HUP
	trap "exit 130" INT
	trap "exit 143" TERM
	chmod 600 "$passfile" || exit 70
	password="$(cat /run/secrets/bootstrap_admin_password)" || exit 70
	case "$password" in *[!A-Fa-f0-9]*) exit 70 ;; esac
	[ "${#password}" -eq 64 ] || exit 70
	printf "localhost:*:*:%s:%s\\n" "$POSTGRES_USER" "$password" > "$passfile" || exit 70
	unset password
	PGPASSFILE="$passfile" psql -X -qAt -w -v ON_ERROR_STOP=1 \
		-U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"
' sh "$tenant_sql")"
[[ -n "$warehouse_ids" ]] || fail 'Tenant database fixture seed did not create an active ICISA-COLD-01 Warehouse.'
IFS=',' read -r -a warehouse_id_list <<< "$warehouse_ids"
(( ${#warehouse_id_list[@]} > 0 )) || fail 'Tenant database returned no Warehouse identifiers.'
for value in "${warehouse_id_list[@]}"; do
	[[ "$value" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]] \
		|| fail 'Tenant database returned an invalid Warehouse identifier.'
done
printf 'NEXA_LOAD_WAREHOUSE_IDS=%s\n' "$warehouse_ids" >> "$GITHUB_ENV"
printf '%s\n' 'Security-load fixture seed and Tenant database Warehouse resolution completed.'
