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
`LISHA_PLAYBACK_GRANT_SECRET`, `LISHA_EDGE_SECRET`, `LISHA_REDIS_URI`, `LISHA_CDN_BASE_URL`, ...). The service refuses
to start without an OIDC issuer, or with a grant or edge secret shorter than 32 bytes. Optional:
`LISHA_RATE_LIMIT_ENABLED` (default `true`), `LISHA_API_DOCS_ENABLED` (default `false`; tests and contract tooling
enable it).

MTN MoMo (off by default; see docs/adr/0002): `LISHA_MTN_ENABLED`, `LISHA_MTN_BASE_URL` (https),
`LISHA_MTN_TARGET_ENVIRONMENT` (`sandbox` or the value MTN assigns), `LISHA_MTN_CALLBACK_URL`
(`https://<api host>/api/v1/webhooks/mtn`), and per product `LISHA_MTN_{COLLECTION,DISBURSEMENT}_{SUBSCRIPTION_KEY,API_USER,API_KEY}`
from the secret manager. When enabled, the service refuses to start if any of these is missing.

Tax rates (VAT, withholding) are data, not configuration: they live in `finance.tax_rates` with effective dates and
are changed by a finance controller through the service, never by editing rows. Payout minimums are configuration
(`lisha.payments.payout-minimums`); a currency without an entry cannot be paid out at all.

Local runs need Redis (`docker compose -f infra/docker-compose.yml up redis`, or any Redis on 6379).

### Edge contract (required in every deployed environment)

The API and the web origin trust facts about the viewer only when the edge (CDN/WAF) proves it sent them. The edge must,
on every request it forwards to **either** origin:

1. **Strip** any client-supplied `X-Lisha-Edge-Secret`, `X-Lisha-Viewer-Country` and `X-Lisha-Client-Address`.
2. **Set** (overwrite, never append: only the first value is read) `X-Lisha-Edge-Secret: <LISHA_EDGE_SECRET>` (the same
   ASCII value configured on the API and the web server), `X-Lisha-Viewer-Country: <ISO 3166-1 alpha-2 from
   geolocation>` and `X-Lisha-Client-Address: <viewer IP>`.
3. Reach the origins over TLS, and be the **only** way to reach them (firewall or private networking). A request that
   bypasses the edge carries no secret: it gets no territory, and its network limit is keyed on the host it came from,
   so everyone bypassing through one host would share one allowance. The same happens if the edge omits the address.

Without a valid secret the API ignores the country (playback is refused: TDS: client-reported territory is untrusted)
and keys per-network rate limits on the connecting host. The web server forwards both facts, with the secret, on its
server-side API calls. The secret must never reach a browser.

Edge secrets are at least 32 printable ASCII characters with no whitespace (both servers refuse anything else at
startup); a random base64url string is ideal.

Rotating the secret without downtime (`LISHA_EDGE_SECRET_PREVIOUS` is accepted inbound, never sent, and must differ
from the current secret). The order matters: a server must accept the new value before anything sends it to it.

1. **API first**: set `LISHA_EDGE_SECRET=<new>` and `LISHA_EDGE_SECRET_PREVIOUS=<old>`, and deploy. It accepts both.
2. **Web server next**: the same two settings, and deploy. It accepts both from the edge and sends `<new>` to the API.
3. **Edge last**: send `<new>`, and wait until every edge location has picked it up.
4. Remove `LISHA_EDGE_SECRET_PREVIOUS` from both servers and deploy again. The old value is now refused everywhere.
   The API logs a warning at startup for as long as a previous secret is configured.

Rate limits (TDS §7.1) are configured under `lisha.rate-limit` in `application.yml`: per network (checked before the
token is decoded), per account, per OAuth client and per sensitive operation (checkout, ticket reservation, ticket order, upload,
payout details and requests, playback start). Throttled requests get `429` with `Retry-After`. Buckets live in Redis; if
Redis is unreachable every rule is still enforced, with in-memory buckets on each instance (so the effective limit is
per instance until Redis is back), and the outage is logged. Requests never wait on Redis.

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
refused and the CSP allows only this origin), `LISHA_EDGE_SECRET` (≥ 32 chars, same value as the API; see the edge
contract above), `LISHA_EDGE_SECRET_PREVIOUS` (optional, only while rotating), `LISHA_TERRITORY_HEADER` (optional).

The artist studio (`/studio`) uploads masters and artwork from the browser straight to the quarantine bucket. That
bucket needs a CORS rule allowing `PUT` with `content-type` from the web origin only: see
`infra/storage/quarantine-bucket-cors.json` (`aws s3api put-bucket-cors --bucket <quarantine> --cors-configuration file://...`).
Local MinIO is pinned to `http://localhost:3000` via `MINIO_API_CORS_ALLOW_ORIGIN`. `LISHA_WEB_INSECURE_LOCAL_MODE=true` exists
only for running the production build on `localhost` and refuses any other origin.

### Browser, visual and performance checks

- `npm run test:e2e` runs the journeys in Chromium (desktop light, mobile dark), Firefox (dark) and WebKit (mobile light),
  with axe WCAG 2.2 AA scans, plus the `visual` project: screenshots of six surfaces at 320/768/1024/1440 px in both themes,
  and a no-horizontal-overflow check at each width. Baselines live in `e2e/visual.spec.ts-snapshots/` and are per platform;
  only macOS baselines exist so far, so CI skips screenshot comparison (`ignoreSnapshots`) until Linux baselines are
  generated in the same pinned image CI's `e2e` job runs in. Install inside the container (a mounted macOS
  `node_modules` has the wrong native binaries); only the snapshot folder is written back. From `web/`:

  ```bash
  docker run --rm --ipc=host -v "$PWD":/src:ro -v "$PWD/e2e/visual.spec.ts-snapshots":/out \
    mcr.microsoft.com/playwright:v1.65.1-noble bash -c 'cp -r /src /w && cd /w && rm -rf node_modules .next &&
    npm ci --no-fund && npx playwright test --project=visual --update-snapshots &&
    cp e2e/visual.spec.ts-snapshots/*-linux.png /out/'
  ```

  Review the 48 `*-linux.png` images, run the command again without `--update-snapshots` to confirm they are stable,
  then remove `ignoreSnapshots` from `playwright.config.ts` so CI compares them.
  After an intended visual change: `npx playwright test --project=visual --update-snapshots`, then review the images.
- `npm run build && npm run perf` runs Lighthouse (mobile and desktop) on the production build against the mock API and
  fails on any budget breach: LCP < 2.5 s, CLS < 0.1, TBT < 200 ms (lab proxy for INP), FCP < 1.5 s, gzipped JS < 150 KB on
  the landing page and < 300 KB on app pages. It refuses to start if ports 3000 or 4010 are busy.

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
`ticketing` (events, atomic inventory, payment-confirmed ticket orders, tickets, check-in) · `monetization` (plans, revenue, settlement, closes) ·
`rights` (versioned splits) · `media` (upload, scan, transcode, artwork) · `payments` (provider port, checkout,
payouts) · `discovery` (search projection, charts) · `library` (likes, follows, playlists) · `shared` (kernel).
