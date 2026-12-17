// Finance half of the mock API: the refund queue. Mirrors the real API where the tests depend on it — MANAGE_REFUNDS
// gating (403 without the role), only a PROPOSED refund can be decided, only a FAILED one can be proposed again, and
// a decision always carries a note. Tests choose whether the signed-in person has the role via /__finance-access.
import { randomUUID } from "node:crypto";

const ORDER = "1a2b3c4d";

const seed = () => [
  {
    id: "66666666-6666-4666-8666-666666666666",
    collectionId: "55555555-5555-4555-8555-555555555555",
    attempt: 1,
    provider: "mtn",
    currency: "ZMW",
    amountMinor: 30_000,
    reason: "UNDERPAYMENT",
    note: `Refund for order ${ORDER}: paid K300.00, due K500.00`,
    status: "PROPOSED",
    decisionNote: null,
    failureReason: null,
    createdAt: "2026-12-16T08:00:00.000Z",
  },
  {
    id: "77777777-7777-4777-8777-777777777777",
    collectionId: "88888888-8888-4888-8888-888888888888",
    attempt: 1,
    provider: "mtn",
    currency: "ZMW",
    amountMinor: 750,
    reason: "OVERPAYMENT_EXCESS",
    note: `Overpayment refund for order 9f8e7d6c: paid K507.50, due K500.00`,
    status: "PROPOSED",
    decisionNote: null,
    failureReason: null,
    createdAt: "2026-12-16T09:30:00.000Z",
  },
  {
    id: "99999999-9999-4999-8999-999999999999",
    collectionId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    attempt: 1,
    provider: "mtn",
    currency: "ZMW",
    amountMinor: 50_000,
    reason: "LATE_NO_STOCK",
    note: "Refund for order 4d3c2b1a: sold out before your payment of K500.00 arrived",
    status: "FAILED",
    decisionNote: "refund in full, event sold out",
    failureReason: "wallet closed",
    createdAt: "2026-12-15T16:05:00.000Z",
  },
  {
    id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
    collectionId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
    attempt: 1,
    provider: "mtn",
    currency: "ZMW",
    amountMinor: 25_000,
    reason: "UNDERPAYMENT",
    note: "Refund for order 7c6b5a49: paid K250.00, due K500.00",
    status: "SUCCEEDED",
    decisionNote: "paid back after speaking to the buyer",
    failureReason: null,
    createdAt: "2026-12-14T11:20:00.000Z",
  },
];

// Per signed-in subject, as the studio mock does: tests across browser projects run in parallel and must not share
// a queue. A subject's queue is seeded on first use.
const finance = { bySubject: new Map(), denied: new Set() };

const queueOf = (sub) => {
  if (!finance.bySubject.has(sub)) finance.bySubject.set(sub, seed());
  return finance.bySubject.get(sub);
};

/** Test control: whether one signed-in person holds MANAGE_REFUNDS. */
export function setFinanceAccess(subject, granted) {
  if (granted) finance.denied.delete(subject);
  else finance.denied.add(subject);
}

export async function handleFinance({ req, res, url, sub, send, apiError, readBody }) {
  const path = url.pathname;
  const method = req.method;
  if (!path.startsWith("/api/v1/finance/refunds")) return false;
  if (!sub) return send(res, 401, apiError("UNAUTHENTICATED", "Sign in")), true;
  if (finance.denied.has(sub)) return send(res, 403, apiError("FORBIDDEN", "Missing permission MANAGE_REFUNDS")), true;
  const refunds = queueOf(sub);

  const noStore = { "cache-control": "no-store" };

  if (path === "/api/v1/finance/refunds" && method === "GET") {
    const status = url.searchParams.get("status");
    const items = status ? refunds.filter((r) => r.status === status) : refunds;
    return send(res, 200, items, noStore), true;
  }

  const decision = path.match(/^\/api\/v1\/finance\/refunds\/([0-9a-f-]{36})\/decision$/);
  if (decision && method === "POST") {
    const refund = refunds.find((r) => r.id === decision[1]);
    if (!refund) return send(res, 404, apiError("NOT_FOUND", "Refund")), true;
    const { approve, note } = JSON.parse(await readBody(req));
    if (typeof note !== "string" || note.trim() === "") return send(res, 400, apiError("VALIDATION_FAILED", "A note explaining the decision is required")), true;
    if (refund.status !== "PROPOSED") {
      return send(res, 409, apiError("CONFLICT", `Refund is ${refund.status}; only a proposed refund can be decided`)), true;
    }
    refund.status = approve === true ? "SUBMITTED" : "REJECTED";
    refund.decisionNote = note.trim();
    return send(res, 200, refund, noStore), true;
  }

  const repropose = path.match(/^\/api\/v1\/finance\/refunds\/([0-9a-f-]{36})\/repropose$/);
  if (repropose && method === "POST") {
    const failed = refunds.find((r) => r.id === repropose[1]);
    if (!failed) return send(res, 404, apiError("NOT_FOUND", "Refund")), true;
    const { note } = JSON.parse(await readBody(req));
    if (typeof note !== "string" || note.trim() === "") return send(res, 400, apiError("VALIDATION_FAILED", "A note is required")), true;
    if (failed.status !== "FAILED") {
      return send(res, 409, apiError("CONFLICT", `Only a failed refund can be proposed again; this one is ${failed.status}`)), true;
    }
    const again = { ...failed, id: randomUUID(), attempt: failed.attempt + 1, status: "PROPOSED", decisionNote: null, failureReason: null };
    refunds.push(again);
    return send(res, 200, again, noStore), true;
  }

  return send(res, 404, apiError("NOT_FOUND", "Route")), true;
}
