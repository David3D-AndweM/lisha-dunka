import { LikeButton } from "@/components/catalogue/LikeButton";
import { PlayButton } from "@/components/player/PlayButton";
import { formatDuration } from "@/lib/format";

export interface TrackRowProps {
  recordingId: string;
  /** Position in an ordered list (track number, playlist position); omitted where order carries no meaning. */
  number?: number;
  title: string;
  subtitle?: string | null;
  durationMs?: number | null;
  artworkUrl?: string | null;
  available?: boolean;
  /** The track's details failed to load: say so rather than calling it withdrawn. */
  detailsMissing?: boolean;
  /** Whether the signed-in listener has liked it, so the heart starts in the right state. */
  liked?: boolean;
}

/** One track in a list. Unavailable tracks stay visible (it's the listener's library) but cannot be played. */
export function TrackRow({ recordingId, number, title, subtitle, durationMs, artworkUrl, available = true, detailsMissing = false, liked = false }: TrackRowProps) {
  const playable = available && !detailsMissing;
  return (
    <li className={`track${playable ? "" : " track--unavailable"}`}>
      <span className="track__number" aria-hidden="true">{number ?? ""}</span>
      <div>
        <p className="chart__title">{title}</p>
        {subtitle ? <p className="chart__subtitle">{subtitle}</p> : null}
        {detailsMissing ? <p className="chart__subtitle">Details couldn&apos;t load. Refresh to try again.</p>
          : available ? null : <p className="chart__subtitle">No longer available</p>}
      </div>
      <span className="track__duration">{formatDuration(durationMs)}</span>
      <span>
        {playable ? <PlayButton track={{ recordingId, title, subtitle: subtitle ?? null, artworkUrl: artworkUrl ?? null }} /> : null}
        {playable ? <LikeButton recordingId={recordingId} title={title} initiallyLiked={liked} /> : null}
      </span>
    </li>
  );
}
