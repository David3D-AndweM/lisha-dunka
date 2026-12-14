import { headers } from "next/headers";
import { PlayButton } from "@/components/player/PlayButton";
import { api, artworkUrl } from "@/lib/api/server";
import { territoryFrom } from "@/lib/config";
import { formatCount } from "@/lib/format";

const TERRITORY_NAMES: Record<string, string> = { ZM: "Zambia", NA: "Namibia", ZA: "South Africa", MW: "Malawi", ZW: "Zimbabwe" };

export default async function HomePage() {
  const territory = territoryFrom(await headers());
  const place = territory ? (TERRITORY_NAMES[territory] ?? territory) : null;
  const chart = territory ? (await (await api()).GET("/api/v1/charts/{territory}/top", { params: { path: { territory } } })).data : undefined;

  return (
    <>
      <section className="hero" aria-labelledby="home-heading">
        <p className="eyebrow">This week{place ? ` in ${place}` : ""}</p>
        <h1 id="home-heading" className="display">What <em>{place ?? "Africa"}</em> is playing</h1>
        <p className="lede">The Top 20, counted fairly: one vote per listener per day, from real listening only.</p>
      </section>

      <section aria-labelledby="chart-heading">
        <h2 id="chart-heading" className="visually-hidden">Top 20</h2>
        {!chart || chart.entries.length === 0 ? (
          <p className="empty">The chart for {place ?? "your region"} isn&apos;t out yet. Check back soon.</p>
        ) : (
          <>
            <ol className="chart">
              {chart.entries.map((entry, index) => {
                const art = artworkUrl(entry.artworkPath, 300);
                const title = entry.title ?? "Unavailable track";
                return (
                  <li key={entry.recordingId} className="chart__row">
                    <span className="chart__rank" aria-label={`Number ${entry.rank}`}>{entry.rank}</span>
                    {art ? <img className="chart__art" src={art} alt="" width={56} height={56} loading={index < 4 ? "eager" : "lazy"} /> : <span className="chart__art" aria-hidden="true" />}
                    <div>
                      <p className="chart__title">{title}</p>
                      {entry.subtitle ? <p className="chart__subtitle">{entry.subtitle}</p> : null}
                    </div>
                    <span className="chart__score" aria-label={`${entry.score} listener-days`}>{formatCount(entry.score)}</span>
                    {entry.title ? <PlayButton track={{ recordingId: entry.recordingId, title, subtitle: entry.subtitle ?? null, artworkUrl: art }} /> : <span />}
                  </li>
                );
              })}
            </ol>
            <p className="methodology">
              {chart.periodStart} – {chart.periodEnd} · Methodology {chart.methodology.version}: {chart.methodology.description}
            </p>
          </>
        )}
      </section>
    </>
  );
}
