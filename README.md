# lisha-dunka enterprise level not prototype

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

## Web client (`web/`)

Next.js 16 listener app using a backend-for-frontend: OIDC sign-in (authorization code + PKCE) runs on the server and
tokens stay in an encrypted httpOnly cookie; the browser talks only to same-origin routes.

```bash
cd web
npm ci
npm run gen:api        # regenerate typed client from docs/api/openapi.json (CI fails if it drifts)
npm run typecheck && npm run lint && npm test   # unit tests enforce 80% coverage
PW_CHANNEL=chrome npm run test:e2e              # e2e against a mock API/OIDC/CDN; omit PW_CHANNEL to use Playwright's Chromium
```

Runtime configuration (all required unless noted): `LISHA_API_BASE_URL`, `LISHA_WEB_BASE_URL`, `LISHA_OIDC_ISSUER`,
`LISHA_OIDC_CLIENT_ID`, `LISHA_OIDC_CLIENT_SECRET` (optional, confidential client), `LISHA_WEB_SESSION_SECRET`
(≥ 32 chars), `LISHA_CDN_BASE_URL`, `LISHA_UPLOAD_ORIGIN` (origin of presigned storage URLs; uploads anywhere else are
refused and the CSP allows only this origin), `LISHA_TERRITORY_HEADER` (optional).

The artist studio (`/studio`) uploads masters and artwork from the browser straight to the quarantine bucket. That
bucket needs a CORS rule allowing `PUT` with `content-type` from the web origin only: see
`infra/storage/quarantine-bucket-cors.json` (`aws s3api put-bucket-cors --bucket <quarantine> --cors-configuration file://...`).
Local MinIO is pinned to `http://localhost:3000` via `MINIO_API_CORS_ALLOW_ORIGIN`. `LISHA_WEB_INSECURE_LOCAL_MODE=true` exists
only for running the production build on `localhost` and refuses any other origin.

## API contract

Clients are generated from `docs/api/openapi.json`. `ApiContractTest` compares the runtime operations **and schemas**
with that file and fails on any drift. Every test run writes the runtime document to `backend/build/openapi-runtime.json`;
after changing the API, format it into the committed contract and regenerate the web client:

```bash
cd backend && ./gradlew test --tests '*ApiContractTest' --rerun   # fails on drift, but writes the runtime document
cd .. && python3 -c "import json; d=json.load(open('backend/build/openapi-runtime.json')); d['servers']=[{'url':'https://api.lishadunka.example','description':'placeholder'}]; json.dump(d,open('docs/api/openapi.json','w'),indent=2,sort_keys=True)"
cd web && npm run gen:api
```

## Backend modules

`identity` (accounts, resource-scoped grants, audit) · `catalogue` (artists, releases, publication gates) ·
`playback` (entitlement/territory checks, signed grants) · `streamintegrity` (idempotent evidence, versioned
qualification) · `royalty` (deterministic Streamshare) · `finance` (immutable double-entry ledger) ·
`ticketing` (events, atomic inventory, tickets, check-in) · `monetization` (plans, revenue, settlement, closes) ·
`rights` (versioned splits) · `media` (upload, scan, transcode, artwork) · `payments` (provider port, checkout,
payouts) · `discovery` (search projection, charts) · `library` (likes, follows, playlists) · `shared` (kernel).
