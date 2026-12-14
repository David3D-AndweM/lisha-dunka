import { EDGE_SECRET } from "./edge.mjs";

// One definition of the test stack (mock API + production web build), shared by playwright.config.ts and
// scripts/lighthouse.mjs so both measure the same thing.
export const MOCK_ORIGIN = "http://localhost:4010";

export const webServerEnv = {
  LISHA_API_BASE_URL: MOCK_ORIGIN,
  LISHA_WEB_BASE_URL: "http://localhost:3000",
  LISHA_OIDC_ISSUER: `${MOCK_ORIGIN}/realms/test`,
  LISHA_OIDC_CLIENT_ID: "lisha-web",
  LISHA_WEB_SESSION_SECRET: "e2e-only-session-secret-not-for-production-0123",
  LISHA_CDN_BASE_URL: MOCK_ORIGIN,
  LISHA_UPLOAD_ORIGIN: MOCK_ORIGIN,
  // The production build runs without TLS on localhost here.
  LISHA_WEB_INSECURE_LOCAL_MODE: "true",
  LISHA_EDGE_SECRET: EDGE_SECRET,
  PORT: "3000",
  HOSTNAME: "localhost",
  LISHA_WEB_DEV_TERRITORY: "ZM",
};
