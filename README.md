# lisha-dunka
Lisha Dunka is a Zambia-based music platform. The initial product brings together listeners, artists, artist managers, promoters, event organisers and platform operators. It supports music and release management, streaming, playlists, likes, offline listening, discovery, artist earnings, promotions, events, ticketing and awards.

## Repository layout

| Path | Contents |
|---|---|
| `LISHA_DUNKA_TDS.md` | Technical design specification — source of truth for policies, invariants and evidence gates |
| `appDetails.md` | Architecture review that motivated the TDS |
| `backend/` | Kotlin + Spring Boot modular monolith (API, domain, migrations, tests) |
| `infra/` | Local development dependencies (PostgreSQL, Redis, MinIO, Keycloak) |
| `docs/IMPLEMENTATION_STATUS.md` | What is built, which test proves each invariant, and what is next |
| `docs/adr/` | Architecture decision records |
| `oldDocs/` | Obsolete — do not use |

## Backend quick start

Requirements: JDK 21+ and PostgreSQL 14+ (local install or `infra/docker-compose.yml`).

```bash
# Tests: unit, real-PostgreSQL integration, and module-boundary verification
createdb lisha_dunka_test
cd backend && ./gradlew test

# Run locally (needs an OIDC issuer; `docker compose -f infra/docker-compose.yml up keycloak` provides one)
createdb lisha_dunka_dev
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun
curl localhost:8080/actuator/health
```

Test database settings come from `LISHA_TEST_DB_URL`, `LISHA_TEST_DB_USER` and `LISHA_TEST_DB_PASSWORD`. The
defaults are `localhost:5432/lisha_dunka_test` as the current OS user.

Production configuration is supplied through the environment only (`LISHA_DB_*`, `LISHA_OIDC_ISSUER_URI`,
`LISHA_PLAYBACK_GRANT_SECRET`, `LISHA_CDN_BASE_URL`, ...). The service refuses to start without an OIDC issuer
and a grant secret of at least 32 bytes.

## Backend modules

`identity` (accounts, resource-scoped grants, audit) · `catalogue` (artists, releases, publication gates) ·
`playback` (entitlement/territory checks, signed grants) · `streamintegrity` (idempotent evidence, versioned
qualification) · `royalty` (deterministic Streamshare) · `finance` (immutable double-entry ledger) ·
`ticketing` (events, atomic inventory, tickets, check-in) · `monetization` (entitlements) · `shared` (kernel).
