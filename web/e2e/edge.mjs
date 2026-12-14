// The e2e stand-in for the edge's origin secret: shared by playwright.config.ts (web server env), the mock API
// (which, like the real API, honours viewer assertions only with it) and tests that play the edge.
export const EDGE_SECRET = "e2e-only-edge-secret-not-for-production-0123";
