// Lighthouse against the production build with the e2e mock API, enforcing the web performance budgets
// (Core Web Vitals lab proxies and JS bundle size). Usage: `npm run build && npm run perf`. Exits 1 on any breach.
// Lab runs cannot measure INP (it needs real interactions); TBT is the lab proxy the budget uses.
import { spawn } from "node:child_process";
import { createServer } from "node:net";
import { launch } from "chrome-launcher";
import lighthouse from "lighthouse";
import desktopConfig from "lighthouse/core/config/desktop-config.js";
import { MOCK_ORIGIN, webServerEnv } from "../e2e/web-env.mjs";

const APP = "http://localhost:3000";
const PAGES = [
  { path: "/", kind: "landing" },
  { path: "/releases/22222222-2222-4222-8222-222222222222", kind: "app" },
  { path: "/search?q=copper", kind: "app" },
  { path: "/playlists/55555555-5555-4555-8555-555555555555", kind: "app" },
];
const BUDGET = { lcpMs: 2500, cls: 0.1, tbtMs: 200, fcpMs: 1500, jsKb: { landing: 150, app: 300 } };

function portFree(port) {
  return new Promise((resolve) => {
    const probe = createServer().once("error", () => resolve(false)).once("listening", () => probe.close(() => resolve(true)));
    probe.listen(port, "127.0.0.1");
  });
}

async function waitFor(url, timeoutMs = 60_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await fetch(url).then((r) => r.ok, () => false)) return;
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error(`${url} did not come up within ${timeoutMs}ms`);
}

const started = [];
function start(command, args, env) {
  const child = spawn(command, args, { env: { ...process.env, ...env }, stdio: ["ignore", "ignore", "inherit"] });
  started.push(child);
  return child;
}

let chrome;
let failed = false;
try {
  for (const port of [3000, 4010]) {
    if (!(await portFree(port))) throw new Error(`port ${port} is in use; stop whatever is running there first`);
  }
  start("node", ["e2e/mock-api.mjs"], {});
  start("node", [".next/standalone/server.js"], webServerEnv); // what `npm start` and production run
  await waitFor(`${MOCK_ORIGIN}/realms/test/.well-known/openid-configuration`);
  await waitFor(APP);

  chrome = await launch({ chromeFlags: ["--headless=new", "--no-first-run"] });
  const rows = [];
  for (const formFactor of ["mobile", "desktop"]) {
    for (const page of PAGES) {
      const url = `${APP}${page.path}`;
      await fetch(url); // warm the server so the first audit does not measure compilation of the route cache
      const result = await lighthouse(url, { port: chrome.port, output: "json", logLevel: "error", onlyCategories: ["performance"] },
        formFactor === "desktop" ? desktopConfig : undefined);
      const audits = result.lhr.audits;
      const scripts = audits["resource-summary"].details.items.find((item) => item.resourceType === "script");
      const row = {
        formFactor, page: page.path,
        score: Math.round(result.lhr.categories.performance.score * 100),
        lcpMs: Math.round(audits["largest-contentful-paint"].numericValue),
        cls: Number(audits["cumulative-layout-shift"].numericValue.toFixed(3)),
        tbtMs: Math.round(audits["total-blocking-time"].numericValue),
        fcpMs: Math.round(audits["first-contentful-paint"].numericValue),
        jsKb: Math.round((scripts?.transferSize ?? 0) / 1024),
      };
      const breaches = [
        row.lcpMs >= BUDGET.lcpMs && `LCP ${row.lcpMs}ms`,
        row.cls >= BUDGET.cls && `CLS ${row.cls}`,
        row.tbtMs >= BUDGET.tbtMs && `TBT ${row.tbtMs}ms`,
        row.fcpMs >= BUDGET.fcpMs && `FCP ${row.fcpMs}ms`,
        row.jsKb >= BUDGET.jsKb[page.kind] && `JS ${row.jsKb}KB (budget ${BUDGET.jsKb[page.kind]}KB)`,
      ].filter(Boolean);
      rows.push({ ...row, verdict: breaches.length ? `OVER: ${breaches.join(", ")}` : "ok" });
      if (breaches.length) failed = true;
    }
  }
  console.table(rows);
} catch (error) {
  console.error(error instanceof Error ? error.message : error);
  failed = true;
} finally {
  await chrome?.kill();
  for (const child of started) child.kill("SIGTERM");
}
process.exit(failed ? 1 : 0);
