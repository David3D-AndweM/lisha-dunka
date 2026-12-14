import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";
import { TrackRow } from "@/components/catalogue/TrackRow";
import { libraryCursor } from "@/lib/api/paging";
import { api, artworkUrl, recordingSummaries, sessionState } from "@/lib/api/server";

export const metadata: Metadata = { title: "Your library" };

const PAGE_SIZE = 100;

export default async function LibraryPage({ searchParams }: { searchParams: Promise<{ cursor?: string | string[] }> }) {
  // An unreadable cursor (hand-edited URL) shows the first page rather than an error.
  const parsedCursor = libraryCursor.safeParse((await searchParams).cursor);
  const cursor = parsedCursor.success ? parsedCursor.data : undefined;
  const returnTo = cursor ? `/library?cursor=${encodeURIComponent(cursor)}` : "/library";
  const state = await sessionState();
  if (state === "anonymous") redirect(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
  if (state === "refreshable") redirect(`/auth/refresh?returnTo=${encodeURIComponent(returnTo)}`);
  const client = await api();
  const [likesResult, playlistsResult] = await Promise.all([
    client.GET("/api/v1/me/likes", { params: { query: { limit: PAGE_SIZE, ...(cursor ? { cursor } : {}) } } }),
    client.GET("/api/v1/me/playlists"),
  ]);
  const likes = likesResult.data;
  const items = likes?.items ?? [];
  const summaries = await recordingSummaries(client, items.map((like) => like.recordingId));
  const playlists = playlistsResult.data;

  return (
    <>
      <header className="hero">
        <p className="eyebrow">Your library</p>
        <h1 className="display">Songs you love</h1>
      </header>
      <section aria-labelledby="likes-heading">
        <h2 id="likes-heading" className="visually-hidden">Liked songs</h2>
        {!likes ? (
          <p className="notice">We couldn&apos;t load your liked songs. Refresh to try again.</p>
        ) : items.length === 0 ? (
          cursor ? <p className="empty">No more liked songs. <Link href="/library">Back to the newest</Link></p>
            : <p className="empty">Tap ♡ on any song to keep it here.</p>
        ) : (
          <>
            {summaries.failed.size > 0 ? <p className="notice">Some song details couldn&apos;t load. Refresh to try again.</p> : null}
            {/* Newest first; positions would restart on every page, so none are shown. */}
            <ul className="tracks">
              {items.map((like) => {
                const s = summaries.byId.get(like.recordingId);
                return (
                  <TrackRow key={like.recordingId} recordingId={like.recordingId} title={s?.title ?? "Unavailable track"}
                    subtitle={s ? `${s.artistName} · ${s.releaseTitle}` : null} durationMs={s?.durationMs ?? null}
                    artworkUrl={artworkUrl(s?.artworkPath, 64)} available={like.available && Boolean(s)}
                    detailsMissing={summaries.failed.has(like.recordingId)} liked />
                );
              })}
            </ul>
            <p className="pager">
              {cursor ? <Link href="/library">Back to the newest</Link> : null}
              {likes.nextCursor ? <Link className="button" href={`/library?cursor=${encodeURIComponent(likes.nextCursor)}`}>More liked songs</Link> : null}
            </p>
          </>
        )}
      </section>
      <section aria-labelledby="playlists-heading" className="results">
        <h2 id="playlists-heading">Playlists</h2>
        {!playlists ? <p className="notice">We couldn&apos;t load your playlists. Refresh to try again.</p>
          : playlists.length === 0 ? <p className="empty">No playlists yet.</p> : (
          <ul className="tracks">
            {playlists.map((p) => (
              <li key={p.id} className="track"><span /><Link href={`/playlists/${p.id}`}>{p.name}</Link><span className="track__duration">{p.itemCount} songs</span><span /></li>
            ))}
          </ul>
        )}
      </section>
    </>
  );
}
