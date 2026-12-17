# Authentication and session application contract

## Use cases

- `SignInUseCase` verifies a login identifier and password through `UserAccountQueryPort` and `PasswordVerificationPort`, resolves the surface policy, issues tokens through `AuthenticationTokenPort` and starts a session through `SessionPort`.
- `RefreshSessionUseCase` looks up the presented refresh token, checks session time using `Clock`, issues replacement tokens and atomically rotates the token. Reuse raises `RefreshTokenReuseDetectedException` after family revocation.
- `SignOutUseCase` revokes the refresh-token family identified by the access token, including a concurrent rotation's successor. Missing access tokens are a no-op so logout is idempotent.
- `CurrentSessionUseCase` returns the active session projection without exposing access or refresh token material.

## Security boundaries

The application layer is token-format agnostic. JWT signing, opaque-token generation, token hashing and persistence belong to adapters that implement the ports. The `BCryptPasswordVerifier` is the only credential adapter in this task and safely returns `false` for malformed encoded hashes.

Both sign-in entrypoints use the central IAM failure ledger. Within the
15-minute window, the default thresholds are 5 failures for an identifier and
source pair, 15 for the normalized identifier, and 100 for the source. A
successful sign-in clears the pair. Shared counters expire with the window.
Expected credential denials in identity-first sign-in commit their failure
counters. Unexpected application failures roll back the transaction.
The source uses the servlet-resolved address, hashed before persistence.
Changing the User-Agent, workspace or authentication transport does not
change the resolved source. When forwarding headers are enabled, restrict
API ingress to trusted proxies and have them replace incoming forwarding
headers. Without address forwarding, callers received through the same proxy
share its source limit.

The API returns a generic credential failure for missing, disabled and
incorrect accounts. Missing or inactive accounts perform a BCrypt check
against a process-local placeholder hash. This reduces timing differences
and does not guarantee identical latency for all outcomes. Password
creation, reset and changes validate the BCrypt limit of 72 UTF-8 bytes.

Refresh-token storage must make `SessionPort.rotateRefreshToken(...)` atomic and retain enough token-family metadata to distinguish a consumed token from an unknown token. It must not store clear refresh tokens in persistent storage; the presented value should be matched through an adapter-owned hash or equivalent protected lookup. Reuse is a family-level security event, not merely a failed login.

The browser transport uses the surface-specific `HttpOnly; Secure; SameSite=Strict` refresh cookie and an allowed `Origin`. A native client may use the same BC-01 session model through the explicit `X-Nexa-Client: NATIVE` transport: it sends no `Origin`, receives the opaque rotated token in `X-Nexa-Refresh-Token`, and presents that header on the existing `/api/v1/authentication/refresh` route together with `X-Nexa-Surface`. This session transport does not set a cookie and applies only to its supported session routes; it keeps the same rotation, reuse detection, revocation and membership revalidation semantics. The refresh-token header is deliberately not part of browser CORS allowlisting.

The Buyer Portal native app may submit `POST /api/v1/auth/password-reset-requests` without an `Origin` only with `X-Nexa-Client: NATIVE` and `X-Nexa-Surface: PORTAL`, and its body must also target `PORTAL`. This request-only exception does not authenticate the caller; generic responses and password-reset rate limits still apply. It does not permit native token consumption: `POST /api/v1/auth/password-resets` remains bound to an allowed browser `Origin`.

Browser `POST` requests to sign-in, refresh and sign-out also require a CSRF token. The browser obtains it from `GET /api/v1/authentication/csrf` with credentials enabled, then sends the response token in `X-Nexa-CSRF` together with the `NEXA_CSRF` cookie. The endpoint marks the response `Cache-Control: no-store`; the cookie is `HttpOnly`, `Secure`, `SameSite=Strict`, and scoped to `/api/v1/authentication`. Allowed `Origin` validation remains in force. CSRF is excluded only for the validated native session transport, which requires a supported session route, `X-Nexa-Client: NATIVE`, and no `Origin`.

The v0.16.1 freeze-closure patch preserves the existing authentication routes and contracts while correcting sign-out failure handling: a persistence or unexpected application failure propagates to the canonical 5xx ProblemDetail, and browser refresh-cookie clearing happens only after the revoke use case returns successfully. The shared Spring Security filter chain, JWT policy, tenant/workspace membership checks and database transactions remain independently validated by their runtime and integration gates.

## Consistency boundary

Rotation consumes the current refresh token and persists its replacement in
one transaction. Rotation and revocation acquire the account lock before
writing refresh session rows. A refresh requires an active account, and a
family revocation is durable before the reuse error is returned.

The default access token lifetime is 15 minutes. A refresh token expires 30
days after issuance by default, including a replacement token issued by
rotation. The policy for an absolute family lifetime is open.
