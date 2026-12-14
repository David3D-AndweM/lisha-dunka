import nextVitals from "eslint-config-next/core-web-vitals";
import nextTs from "eslint-config-next/typescript";

const config = [
  ...nextVitals,
  ...nextTs,
  {
    rules: {
      // Artwork is served by the CDN as pre-sized derivatives (64/300/640/1000px) with explicit width/height and lazy
      // loading. next/image would re-process those through the Next server and widen the CSP for no benefit.
      "@next/next/no-img-element": "off",
    },
  },
  { ignores: [".next/**", "coverage/**", "playwright-report/**", "test-results/**", "src/lib/api/schema.d.ts", "e2e/mock-api.mjs", "e2e/mock-studio.mjs"] },
];

export default config;
