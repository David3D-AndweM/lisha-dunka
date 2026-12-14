import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";
import { NewReleaseForm } from "@/components/studio/NewReleaseForm";
import { StatusStamp } from "@/components/studio/StatusStamp";
import { api, artworkUrl } from "@/lib/api/server";
import { requireStudioSession } from "@/lib/studio/server";
import { idOf } from "@/lib/studio/schemas";

export const metadata: Metadata = { title: "Artist catalogue · Studio" };

const FORMAT = { SINGLE: "Single", EP: "EP", ALBUM: "Album" } as const;

interface PageProps {
  readonly params: Promise<{ artistId: string }>;
  readonly searchParams: Promise<{ after?: string }>;
}

export default async function ArtistCataloguePage({ params, searchParams }: PageProps) {
  const artistId = idOf((await params).artistId);
  if (!artistId) notFound();
  await requireStudioSession(`/studio/artists/${artistId}`);
  const after = idOf((await searchParams).after);

  const client = await api();
  const [{ data: memberships }, { data: page, response }] = await Promise.all([
    client.GET("/api/v1/me/artists"),
    client.GET("/api/v1/artists/{artistId}/releases", { params: { path: { artistId }, query: { limit: 25, ...(after ? { after } : {}) } } }),
  ]);
  // Not a member (or no such artist): indistinguishable, as in the API.
  const membership = memberships?.find((m) => m.artistId === artistId);
  if (!membership || !page) {
    if (response.status === 403 || !membership) notFound();
    throw new Error("Could not load the catalogue");
  }

  return (
    <>
      <header className="hero hero--studio">
        <p className="eyebrow"><Link href="/studio">Studio</Link> / Catalogue</p>
        <h1 className="display">{membership.name}</h1>
      </header>
      <section aria-labelledby="releases-heading" className="studio-section">
        <h2 id="releases-heading" className="section-title">Releases</h2>
        {page.items.length === 0 ? <p className="empty">No releases yet. Start a draft below.</p> : (
          <ol className="release-ledger">
            {page.items.map((release) => {
              const art = artworkUrl(release.artworkPath, 64);
              return (
                <li key={release.id} className="release-ledger__row">
                  {art ? <img src={art} alt="" width={48} height={48} className="release-ledger__art" loading="lazy" /> : <span className="release-ledger__art" aria-hidden="true" />}
                  <span>
                    <Link href={`/studio/releases/${release.id}`} className="release-ledger__title">{release.title}</Link>
                    <span className="release-ledger__meta">{FORMAT[release.type]} · {release.recordingCount} {release.recordingCount === 1 ? "track" : "tracks"}</span>
                  </span>
                  <StatusStamp status={release.status} />
                </li>
              );
            })}
          </ol>
        )}
        {page.nextCursor ? <Link className="link-button" href={`/studio/artists/${artistId}?after=${page.nextCursor}`}>Older releases</Link> : null}
      </section>
      {membership.canEditCatalogue ? (
        <section aria-labelledby="new-release-heading" className="studio-section">
          <h2 id="new-release-heading" className="section-title">New release</h2>
          <NewReleaseForm artistId={artistId} />
        </section>
      ) : null}
    </>
  );
}
