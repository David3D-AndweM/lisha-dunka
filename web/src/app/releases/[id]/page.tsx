import type { Metadata } from "next";
import { cache } from "react";
import { notFound } from "next/navigation";
import { TrackRow } from "@/components/catalogue/TrackRow";
import { PlayButton } from "@/components/player/PlayButton";
import { api, artworkUrl, likedRecordings } from "@/lib/api/server";

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/** Memoised per request: metadata and the page share one fetch. */
const load = cache(async (id: string) => {
  if (!UUID.test(id)) notFound();
  const client = await api();
  const { data: release } = await client.GET("/api/v1/releases/{releaseId}", { params: { path: { releaseId: id } } });
  if (!release) notFound();
  // The artist name and the listener's likes are independent: fetch them together.
  const [{ data: artist }, liked] = await Promise.all([
    client.GET("/api/v1/artists/{artistId}", { params: { path: { artistId: release.artistId } } }),
    likedRecordings(client, release.recordings.map((recording) => recording.id)),
  ]);
  return { release, artistName: artist?.name ?? "", liked };
});

export async function generateMetadata({ params }: { params: Promise<{ id: string }> }): Promise<Metadata> {
  const { release, artistName } = await load((await params).id);
  return { title: `${release.title} by ${artistName}` };
}

export default async function ReleasePage({ params }: { params: Promise<{ id: string }> }) {
  const { release, artistName, liked } = await load((await params).id);
  const cover = artworkUrl(release.artworkPath, 640);
  const thumb = artworkUrl(release.artworkPath, 64);
  const first = release.recordings[0];

  return (
    <article aria-labelledby="release-heading">
      <header className="release-head">
        {cover ? <img src={cover} alt={`Cover of ${release.title}`} width={640} height={640} fetchPriority="high" /> : <span />}
        <div>
          <p className="eyebrow">{release.type === "SINGLE" ? "Single" : release.type === "EP" ? "EP" : "Album"}</p>
          <h1 id="release-heading" className="display">{release.title}</h1>
          <p className="lede">{artistName}</p>
          {first ? <PlayButton variant="hero" track={{ recordingId: first.id, title: first.title, subtitle: `${artistName} · ${release.title}`, artworkUrl: thumb }} /> : null}
        </div>
      </header>
      <ol className="tracks" aria-label="Tracks">
        {release.recordings.map((recording) => (
          <TrackRow key={recording.id} recordingId={recording.id} number={recording.trackNumber} title={recording.title}
            subtitle={artistName} durationMs={recording.durationMs} artworkUrl={thumb} liked={liked.has(recording.id)} />
        ))}
      </ol>
    </article>
  );
}
