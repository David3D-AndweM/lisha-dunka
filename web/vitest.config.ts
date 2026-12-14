import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react()],
  resolve: { alias: { "@": fileURLToPath(new URL("./src", import.meta.url)) } },
  test: {
    environment: "jsdom",
    include: ["tests/unit/**/*.test.{ts,tsx}"],
    coverage: {
      provider: "v8",
      // Pure logic is unit-tested here; pages and routes are covered end-to-end by Playwright.
      include: ["src/lib/**/*.ts", "src/components/**/*.tsx"],
      // Server-only modules (session, OIDC, API client, async server components) need a request context and are
      // exercised by the Playwright suite against the mock OIDC provider and API.
      exclude: ["src/lib/api/schema.d.ts", "src/lib/api/server.ts", "src/lib/auth/oidc.ts", "src/lib/auth/session.ts", "src/lib/auth/tokens.ts",
        "src/lib/log.ts", "src/lib/studio/server.ts", "src/components/layout/SiteHeader.tsx"],
      thresholds: { lines: 80, functions: 80, branches: 80, statements: 80 },
    },
  },
});
