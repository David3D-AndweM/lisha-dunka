import type { Metadata } from "next";
import type { components } from "@/lib/api/schema";
import { api } from "@/lib/api/server";
import { formatMoney } from "@/lib/format";
import { requireStudioSession } from "@/lib/studio/server";

export const metadata: Metadata = { title: "Earnings · Studio" };

type Line = components["schemas"]["StatementLine"];

interface Period {
  readonly key: string;
  readonly periodStart: string;
  readonly periodEnd: string;
  readonly currency: string;
  readonly totalMinor: number;
  readonly byRecording: ReadonlyMap<string, number>;
}

/** Groups finalized statement lines by period and currency; amounts in different currencies are never added together. */
function periods(lines: readonly Line[]): Period[] {
  const groups = new Map<string, Line[]>();
  for (const line of lines) {
    const key = `${line.periodStart}|${line.periodEnd}|${line.currency}`;
    groups.set(key, [...(groups.get(key) ?? []), line]);
  }
  return [...groups.entries()]
    .map(([key, group]) => {
      const byRecording = new Map<string, number>();
      for (const line of group) byRecording.set(line.recordingId, (byRecording.get(line.recordingId) ?? 0) + line.amountMinor);
      const first = group[0] as Line;
      return { key, periodStart: first.periodStart, periodEnd: first.periodEnd, currency: first.currency, totalMinor: group.reduce((s, l) => s + l.amountMinor, 0), byRecording };
    })
    .sort((a, b) => b.periodEnd.localeCompare(a.periodEnd) || a.currency.localeCompare(b.currency));
}

const MAX_LOOKUP = 100;

async function titles(ids: readonly string[]): Promise<Map<string, string>> {
  const client = await api();
  const chunks: string[][] = [];
  for (let i = 0; i < ids.length; i += MAX_LOOKUP) chunks.push(ids.slice(i, i + MAX_LOOKUP));
  const results = await Promise.all(chunks.map((chunk) => client.GET("/api/v1/recordings", { params: { query: { ids: chunk } } })));
  return new Map(results.flatMap((r) => r.data ?? []).map((s) => [s.id, s.title]));
}

const dateFormat = new Intl.DateTimeFormat("en-ZM", { day: "numeric", month: "short", year: "numeric", timeZone: "UTC" });
const formatDate = (iso: string) => dateFormat.format(new Date(`${iso}T00:00:00Z`));

export default async function EarningsPage() {
  await requireStudioSession("/studio/earnings");
  const { data, error } = await (await api()).GET("/api/v1/me/royalty-statements");
  if (error) throw new Error("Could not load statements");
  const grouped = periods(data.lines);
  const names = await titles([...new Set(data.lines.map((l) => l.recordingId))]);

  return (
    <>
      <header className="hero hero--studio">
        <p className="eyebrow">Studio / Earnings</p>
        <h1 className="display">Royalty statements</h1>
        <p className="lede">Finalized Streamshare results for every payee linked to you. Amounts appear here only after finance approves a royalty run.</p>
      </header>
      {grouped.length === 0 ? (
        <p className="empty">No finalized statements yet. Make sure a payee on your rights splits is linked to you (&ldquo;This is me&rdquo;).</p>
      ) : grouped.map((period) => (
        <section key={period.key} className="statement" aria-labelledby={`period-${period.key}`}>
          <header className="statement__head">
            <h2 id={`period-${period.key}`} className="section-title">{formatDate(period.periodStart)} – {formatDate(period.periodEnd)}</h2>
            <p className="statement__total">{formatMoney(period.totalMinor, period.currency)}</p>
          </header>
          <table className="statement__table">
            <caption className="visually-hidden">Earnings by track, {period.currency}</caption>
            <thead><tr><th scope="col">Track</th><th scope="col" className="numeric">Amount</th></tr></thead>
            <tbody>
              {[...period.byRecording.entries()].sort((a, b) => b[1] - a[1]).map(([recordingId, amount]) => (
                <tr key={recordingId}>
                  <th scope="row">{names.get(recordingId) ?? "Track no longer available"}</th>
                  <td className="numeric">{formatMoney(amount, period.currency)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      ))}
    </>
  );
}
