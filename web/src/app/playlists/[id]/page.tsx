import type { Metadata } from "next";
import { notFound } from "next/navigation";
import { TrackRow } from "@/components/catalogue/TrackRow";
import Link from "next/link";
import { playlistAfter } from "@/lib/api/paging";
import { api, artworkUrl, likedRecordings, recordingSummaries } from "@/lib/api/server";

export const metadata: Metadata = { title: "Playlist" };

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export default async function PlaylistPage({ params, searchParams }: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ after?: string | string[] }>;
}) {
  const { id } = await params;
  if (!UUID.test(id)) notFound();
  // A page of up to 100 items; an unreadable ?after= shows the start rather than an error.
  const parsedAfter = playlistAfter.safeParse((await searchParams).after);
  const after = parsedAfter.success ? parsedAfter.data : undefined;
  const client = await api();
  const { data: playlist, response } = await client.GET("/api/v1/playlists/{id}", { params: { path: { id }, query: after === undefined ? {} : { after } } });
  if (!playlist && response.status === 404) notFound();
  if (!playlist) {
    // An outage is not "this playlist doesn't exist".
    return (
      <article aria-labelledby="playlist-heading">
        <h1 id="playlist-heading" className="display">Playlist</h1>
        <p className="notice">We couldn&apos;t load this playlist. Refresh to try again.</p>
      </article>
    );
  }

  // Titles and liked state, batched; withdrawn recordings are absent and render as unavailable.
  const ids = playlist.items.map((item) => item.recordingId);
  const [summaries, liked] = await Promise.all([recordingSummaries(client, ids), likedRecordings(client, ids)]);
  const byId = summaries.byId;

  return (
    <article aria-labelledby="playlist-heading">
      <header className="hero">
        <p className="eyebrow">{playlist.visibility === "PUBLIC" ? "Public playlist" : "Private playlist"} · {playlist.itemCount} songs</p>
        <h1 id="playlist-heading" className="display">{playlist.name}</h1>
      </header>
      {playlist.items.length === 0 ? (
        after === undefined ? <p className="empty">This playlist is empty.</p>
          : <p className="empty">No more songs. <Link href={`/playlists/${id}`}>Back to the start</Link></p>
      ) : (
        <>
        {summaries.failed.size > 0 ? <p className="notice">Some song details couldn&apos;t load. Refresh to try again.</p> : null}
        <ol className="tracks" aria-label="Tracks">
          {playlist.items.map((item) => {
            const summary = byId.get(item.recordingId);
            return (
              <TrackRow key={`${item.position}-${item.recordingId}`} recordingId={item.recordingId} number={item.position + 1}
                title={summary?.title ?? "Unavailable track"} subtitle={summary ? `${summary.artistName} · ${summary.releaseTitle}` : null}
                durationMs={summary?.durationMs ?? null} artworkUrl={artworkUrl(summary?.artworkPath, 64)} available={item.available && Boolean(summary)}
                detailsMissing={summaries.failed.has(item.recordingId)} liked={liked.has(item.recordingId)} />
            );
          })}
        </ol>
        <p className="pager">
          {after !== undefined ? <Link href={`/playlists/${id}`}>Back to the start</Link> : null}
          {playlist.nextAfter != null ? <Link className="button" href={`/playlists/${id}?after=${playlist.nextAfter}`}>More songs</Link> : null}
        </p>
        </>
      )}
    </article>
  );
}
