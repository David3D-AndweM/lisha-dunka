import type { NextConfig } from "next";
import { fileURLToPath } from "node:url";

// Pin the project root so a stray lockfile elsewhere on a machine can never change what gets traced or bundled.
const projectRoot = fileURLToPath(new URL(".", import.meta.url));

/**
 * Static security headers for every response. The Content-Security-Policy is per-request (nonce) and is set in
 * src/proxy.ts. HSTS is only meaningful over HTTPS and is added by the TLS-terminating edge as well.
 */
const securityHeaders = [
  { key: "Strict-Transport-Security", value: "max-age=31536000; includeSubDomains" },
  { key: "X-Content-Type-Options", value: "nosniff" },
  { key: "X-Frame-Options", value: "DENY" },
  { key: "Referrer-Policy", value: "strict-origin-when-cross-origin" },
  { key: "Permissions-Policy", value: "camera=(), microphone=(), geolocation=(), payment=()" },
];

const nextConfig: NextConfig = {
  output: "standalone",
  outputFileTracingRoot: projectRoot,
  turbopack: { root: projectRoot },
  poweredByHeader: false,
  reactStrictMode: true,
  async headers() {
    return [{ source: "/:path*", headers: securityHeaders }];
  },
};

export default nextConfig;
