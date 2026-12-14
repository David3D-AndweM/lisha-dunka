import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";
import { AddTrackForm } from "@/components/studio/AddTrackForm";
import { CreatePartyForm } from "@/components/studio/CreatePartyForm";
import { ProcessingWatcher } from "@/components/studio/ProcessingWatcher";
import { RightsForm } from "@/components/studio/RightsForm";
import { StatusStamp } from "@/components/studio/StatusStamp";
import { TransitionButton } from "@/components/studio/TransitionButton";
import { UploadControl } from "@/components/studio/UploadControl";
import type { components } from "@/lib/api/schema";
import { api, artworkUrl } from "@/lib/api/server";
import { formatDuration } from "@/lib/format";
import { requireStudioSession } from "@/lib/studio/server";
import { formatBasisPoints, idOf } from "@/lib/studio/schemas";

export const metadata: Metadata = { title: "Release workbench · Studio" };

type Statement = components["schemas"]["RightsStatement"];
type Outcome = components["schemas"]["UploadOutcome"] | null | undefined;

const RIGHTS_LABEL: Readonly<Record<Statement["status"], string>> = {
  PENDING: "Awaiting rights review",
  APPROVED: "Approved",
  DISPUTED: "Disputed",
  SUPERSEDED: "Superseded",
};

function MediaLine({ outcome, validated }: { readonly outcome: Outcome; readonly validated: boolean }) {
  if (validated && (!outcome || outcome.state === "VALIDATED")) return <span className="media-state media-state--ok">Audio ready</span>;
  if (!outcome) return <span className="media-state">No audio yet</span>;
  if (outcome.state === "PROCESSING") return <span className="media-state media-state--busy">Checking and processing…</span>;
  if (outcome.state === "REJECTED") return <span className="media-state media-state--error">Rejected: {outcome.message}</span>;
  return <span className="media-state media-state--ok">Audio ready</span>;
}

async function load(releaseId: string) {
  const client = await api();
  const [{ data: view, response }, { data: media }, { data: parties }] = await Promise.all([
    client.GET("/api/v1/releases/{releaseId}/draft", { params: { path: { releaseId } } }),
    client.GET("/api/v1/releases/{releaseId}/media-status", { params: { path: { releaseId } } }),
    client.GET("/api/v1/rights-parties"),
  ]);
  if (!view) {
    if (response.status === 403 || response.status === 404) notFound();
    throw new Error("Could not load the release");
  }
  const statements = await Promise.all(
    view.release.recordings.map(async (recording) => {
      const { data } = await client.GET("/api/v1/recordings/{recordingId}/rights", { params: { path: { recordingId: recording.id } } });
      return [recording.id, data ?? []] as const;
    }),
  );
  return { view, media, parties: parties ?? [], rights: new Map(statements) };
}

export default async function ReleaseWorkbenchPage({ params }: { readonly params: Promise<{ releaseId: string }> }) {
  const releaseId = idOf((await params).releaseId);
  if (!releaseId) notFound();
  await requireStudioSession(`/studio/releases/${releaseId}`);
  const { view, media, parties, rights } = await load(releaseId);
  const { release, submissionGateFailures, reviewNote } = view;

  const editable = release.status === "DRAFT";
  const mediaById = new Map((media?.recordings ?? []).map((r) => [r.recordingId, r.latest]));
  const processing = (media?.recordings ?? []).some((r) => r.latest?.state === "PROCESSING") || media?.artwork?.state === "PROCESSING";
  const cover = artworkUrl(release.artworkPath, 300);
  const nextTrack = Math.max(0, ...release.recordings.map((r) => r.trackNumber)) + 1;
  const territories = release.territories.join(", ");
  const hasSelf = parties.some((p) => p.linkedToMe);

  return (
    <article aria-labelledby="release-heading" className="workbench">
      <ProcessingWatcher active={processing} />
      <header className="workbench__head">
        <p className="eyebrow"><Link href={`/studio/artists/${release.artistId}`}>Catalogue</Link> / Release</p>
        <h1 id="release-heading" className="display display--workbench">{release.title}</h1>
        <p className="workbench__meta"><StatusStamp status={release.status} /> <span>Territories: {territories || "none yet"}</span></p>
      </header>

      {reviewNote && (release.status === "REJECTED" || release.status === "TAKEN_DOWN" || release.status === "DRAFT") ? (
        <section className="review-note" aria-labelledby="review-note-heading">
          <h2 id="review-note-heading">Reviewer&apos;s note</h2>
          <p>{reviewNote.reason}</p>
          {release.status === "REJECTED" ? <TransitionButton releaseId={release.id} transition="reopen" label="Reopen as draft to make changes" /> : null}
        </section>
      ) : null}

      <div className="workbench__grid">
        <aside className="readiness" aria-labelledby="readiness-heading">
          <h2 id="readiness-heading" className="section-title">Ready for review?</h2>
          {submissionGateFailures.length === 0 ? (
            <p className="readiness__ok">Everything needed for review is in place.</p>
          ) : (
            <ul id="open-gates" className="readiness__gates">
              {submissionGateFailures.map((gate) => <li key={gate}>{gate.charAt(0).toUpperCase() + gate.slice(1)}</li>)}
            </ul>
          )}
          <p className="hint">Rights splits are reviewed separately; the release goes live only once they are approved.</p>
          {editable ? (
            <TransitionButton releaseId={release.id} transition="submit-review" label="Submit for review"
              disabled={submissionGateFailures.length > 0} describedBy={submissionGateFailures.length > 0 ? "open-gates" : undefined} />
          ) : null}
        </aside>

        <div className="workbench__main">
          <section aria-labelledby="artwork-heading" className="studio-section">
            <h2 id="artwork-heading" className="section-title">Cover artwork</h2>
            <div className="artwork-panel">
              {cover ? <img src={cover} alt={`Current cover for ${release.title}`} width={160} height={160} className="artwork-panel__image" /> : <span className="artwork-panel__image artwork-panel__image--empty" aria-hidden="true" />}
              <div>
                {media?.artwork?.state === "PROCESSING" ? <p className="media-state media-state--busy">Checking and processing…</p> : null}
                {media?.artwork?.state === "REJECTED" ? <p className="media-state media-state--error">Rejected: {media.artwork.message}</p> : null}
                {editable ? <UploadControl kind="artwork" targetId={release.id} releaseId={release.id} label={cover ? "Replace artwork" : "Upload artwork"} /> : null}
              </div>
            </div>
          </section>

          <section aria-labelledby="tracks-heading" className="studio-section">
            <h2 id="tracks-heading" className="section-title">Tracks</h2>
            {release.recordings.length === 0 ? <p className="empty">No tracks yet.</p> : (
              <ol className="workbench-tracks">
                {release.recordings.map((recording) => {
                  const statements = rights.get(recording.id) ?? [];
                  const latest = statements[0];
                  return (
                    <li key={recording.id} className="workbench-track">
                      <div className="workbench-track__head">
                        <span className="track__number">{recording.trackNumber}</span>
                        <h3 className="workbench-track__title">{recording.title}</h3>
                        <span className="track__duration">{recording.durationMs ? formatDuration(recording.durationMs) : ""}</span>
                      </div>
                      <MediaLine outcome={mediaById.get(recording.id)} validated={recording.mediaStatus === "VALIDATED"} />
                      {editable ? <UploadControl kind="audio" targetId={recording.id} releaseId={release.id} label={recording.mediaStatus === "VALIDATED" ? `Replace audio for ${recording.title}` : `Upload audio for ${recording.title}`} /> : null}
                      <div className="rights-summary">
                        {latest ? (
                          <>
                            <p><strong>Rights v{latest.version}:</strong> {RIGHTS_LABEL[latest.status]}{latest.reviewReason ? ` — ${latest.reviewReason}` : ""}</p>
                            <ul className="rights-summary__splits">
                              {latest.splits.map((split) => <li key={split.partyId}>{split.displayName} <span>{formatBasisPoints(split.basisPoints)}</span></li>)}
                            </ul>
                          </>
                        ) : <p>No rights split declared yet.</p>}
                        <details className="disclosure">
                          <summary>{latest ? "Propose a corrected split" : "Declare the rights split"}</summary>
                          <RightsForm releaseId={release.id} recordingId={recording.id} trackTitle={recording.title} parties={parties} defaultTerritories={territories || "ZM"} />
                        </details>
                      </div>
                    </li>
                  );
                })}
              </ol>
            )}
            {editable ? <AddTrackForm releaseId={release.id} nextTrackNumber={nextTrack} /> : null}
          </section>

          <section aria-labelledby="payees-heading" className="studio-section">
            <h2 id="payees-heading" className="section-title">Payees</h2>
            {parties.length === 0 ? <p className="hint">Nobody yet. Add yourself and any co-writers, producers or labels owed a share.</p> : (
              <ul className="payee-list">{parties.map((p) => <li key={p.id}>{p.displayName}{p.linkedToMe ? <span className="payee-list__me"> (you)</span> : null}</li>)}</ul>
            )}
            <CreatePartyForm releaseId={release.id} hasSelf={hasSelf} />
          </section>
        </div>
      </div>
    </article>
  );
}
