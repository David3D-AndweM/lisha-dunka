import type { Metadata } from "next";
import Link from "next/link";
import { PlayButton } from "@/components/player/PlayButton";
import { api, artworkUrl } from "@/lib/api/server";

export const metadata: Metadata = { title: "Search" };

const GROUPS = [
  { type: "ARTIST", heading: "Artists" },
  { type: "RELEASE", heading: "Releases" },
  { type: "RECORDING", heading: "Songs" },
] as const;

/** The query lives in the URL (?q=) so results are shareable and the back button works. */
export default async function SearchPage({ searchParams }: { searchParams: Promise<{ q?: string | string[] }> }) {
  const raw = (await searchParams).q;
  const q = (Array.isArray(raw) ? raw[0] : raw)?.trim().slice(0, 200) ?? "";
  const page = q ? (await (await api()).GET("/api/v1/search", { params: { query: { q, limit: 30, offset: 0 } } })).data : undefined;
  const hits = page?.hits ?? [];

  return (
    <section className="results" aria-labelledby="search-heading">
      <h1 id="search-heading" className="display display--compact">
        {q ? <>Results for “{q}”</> : "Search Lisha Dunka"}
      </h1>
      {q && hits.length === 0 ? <p className="empty">Nothing matched “{q}”. Try an artist name or a song title.</p> : null}
      {GROUPS.map(({ type, heading }) => {
        const group = hits.filter((hit) => hit.type === type);
        if (group.length === 0) return null;
        return (
          <section key={type} aria-label={heading}>
            <h2>{heading}</h2>
            <ul className="tracks">
              {group.map((hit) => {
                const art = artworkUrl(hit.artworkPath, 300);
                return (
                  <li key={hit.id} className="track">
                    {art ? <img className="chart__art" src={art} alt="" width={56} height={56} loading="lazy" /> : <span className="chart__art" aria-hidden="true" />}
                    <div>
                      <p className="chart__title">
                        {hit.type === "RELEASE" ? <Link href={`/releases/${hit.id}`}>{hit.title}</Link>
                          : hit.type === "RECORDING" && hit.releaseId ? <Link href={`/releases/${hit.releaseId}`}>{hit.title}</Link>
                          : hit.title}
                      </p>
                      {hit.subtitle ? <p className="chart__subtitle">{hit.subtitle}</p> : null}
                    </div>
                    <span />
                    {hit.type === "RECORDING" ? <PlayButton track={{ recordingId: hit.id, title: hit.title, subtitle: hit.subtitle ?? null, artworkUrl: art }} /> : <span />}
                  </li>
                );
              })}
            </ul>
          </section>
        );
      })}
    </section>
  );
}
