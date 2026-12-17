import type { Metadata } from "next";
import Link from "next/link";
import { RefundCard } from "@/components/finance/RefundCard";
import { api } from "@/lib/api/server";
import { describeRefund, type Refund, REFUND_STATUSES, refundStatusOf } from "@/lib/finance/refunds";
import { formatMoney } from "@/lib/format";
import { requireStudioSession } from "@/lib/studio/server";

export const metadata: Metadata = { title: "Refunds · Finance" };

interface PageProps {
  readonly searchParams: Promise<Record<string, string | string[] | undefined>>;
}

/** Money waiting on a person comes first; the rest is history, newest last as the API returns it. */
function order(refunds: readonly Refund[]): readonly Refund[] {
  return [...refunds].sort((a, b) => {
    const left = describeRefund(a);
    const right = describeRefund(b);
    if (left.needsAttention !== right.needsAttention) return left.needsAttention ? -1 : 1;
    return a.createdAt.localeCompare(b.createdAt);
  });
}

/** Totals per currency; amounts in different currencies are never added together. */
function waiting(refunds: readonly Refund[]): readonly (readonly [string, number])[] {
  const totals = new Map<string, number>();
  for (const refund of refunds) {
    if (describeRefund(refund).awaitingDecision) totals.set(refund.currency, (totals.get(refund.currency) ?? 0) + refund.amountMinor);
  }
  return [...totals.entries()].sort((a, b) => a[0].localeCompare(b[0]));
}

export default async function RefundsPage({ searchParams }: PageProps) {
  const params = await searchParams;
  const status = refundStatusOf(params.status);
  await requireStudioSession(`/finance/refunds${status ? `?status=${status}` : ""}`);

  const { data, error, response } = await (await api()).GET("/api/v1/finance/refunds", {
    params: { query: status ? { status } : {} },
  });
  if (response.status === 403) {
    return (
      <main className="finance__denied">
        <h1 className="section-title">Refunds</h1>
        <p>This queue is for finance staff. Ask an administrator for the refunds role if you need access.</p>
      </main>
    );
  }
  if (error || !data) throw new Error("Could not load refunds");

  const refunds = order(data);
  const pending = waiting(refunds);

  return (
    <main>
      <header className="hero hero--finance">
        <p className="eyebrow">Finance / Refunds</p>
        <h1 className="display">Refunds</h1>
        <p className="lede">
          Money a buyer paid that we could not keep. Nothing is refunded automatically: you decide each one, and what you
          write is kept with the payment.
        </p>
        {pending.length > 0 ? (
          <p className="finance__waiting">
            <strong>{pending.map(([currency, total]) => formatMoney(total, currency)).join(" + ")}</strong> waiting for a decision
          </p>
        ) : null}
      </header>

      <nav className="finance-filter" aria-label="Filter by status">
        <Link href="/finance/refunds" aria-current={status ? undefined : "page"}>All</Link>
        {REFUND_STATUSES.map((value) => (
          <Link key={value} href={`/finance/refunds?status=${value}`} aria-current={status === value ? "page" : undefined}>
            {value === "PROPOSED" ? "Waiting" : value.charAt(0) + value.slice(1).toLowerCase()}
          </Link>
        ))}
      </nav>

      {refunds.length === 0 ? (
        <p className="empty">{status ? "No refunds with this status." : "No refunds. Nothing is waiting for you."}</p>
      ) : (
        <ol className="refund-list">
          {refunds.map((refund) => (
            <li key={refund.id}>
              <RefundCard refund={refund} />
            </li>
          ))}
        </ol>
      )}
    </main>
  );
}
