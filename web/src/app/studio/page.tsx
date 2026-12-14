import type { Metadata } from "next";
import Link from "next/link";
import { CreateArtistForm } from "@/components/studio/CreateArtistForm";
import { api } from "@/lib/api/server";
import { requireStudioSession } from "@/lib/studio/server";

export const metadata: Metadata = { title: "Studio" };

const ROLE_LABELS: Readonly<Record<string, string>> = { ARTIST_OWNER: "Owner", ARTIST_MANAGER: "Manager", ARTIST_EDITOR: "Editor" };

export default async function StudioPage() {
  await requireStudioSession("/studio");
  const { data: artists, error } = await (await api()).GET("/api/v1/me/artists");
  if (error) throw new Error("Could not load your artists");

  return (
    <>
      <header className="hero hero--studio">
        <p className="eyebrow">Studio</p>
        <h1 className="display">Your <em>music</em>, your terms</h1>
        <p className="lede">Prepare releases, upload masters and artwork, declare who is owed what, and follow every step to going live.</p>
      </header>
      <section aria-labelledby="artists-heading" className="studio-section">
        <h2 id="artists-heading" className="section-title">Artist profiles</h2>
        {artists.length === 0 ? (
          <p className="empty">You don&apos;t manage any artist profiles yet. Create one to start your first release.</p>
        ) : (
          <ul className="artist-list">
            {artists.map((artist) => (
              <li key={artist.artistId} className="artist-card">
                <Link href={`/studio/artists/${artist.artistId}`} className="artist-card__name">{artist.name}</Link>
                <span className="artist-card__roles">{artist.roles.map((role) => ROLE_LABELS[role] ?? role).join(", ")}</span>
              </li>
            ))}
          </ul>
        )}
      </section>
      <section aria-labelledby="new-artist-heading" className="studio-section">
        <h2 id="new-artist-heading" className="section-title">New artist profile</h2>
        <CreateArtistForm />
      </section>
    </>
  );
}
