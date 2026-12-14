"use client";

import { usePathname } from "next/navigation";
import { usePlayer } from "./PlayerProvider";

function clock(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return "0:00";
  const s = Math.floor(seconds);
  return `${Math.floor(s / 60)}:${(s % 60).toString().padStart(2, "0")}`;
}

/** Persistent now-playing bar. Status changes are announced politely to assistive technology. */
export function PlayerBar() {
  const { track, status, message, progress, duration, toggle } = usePlayer();
  const pathname = usePathname();
  if (!track) return null;
  const isPlaying = status === "playing";

  return (
    <section className="player" aria-label="Now playing">
      {track.artworkUrl ? <img className="player__art" src={track.artworkUrl} alt="" width={48} height={48} /> : <span className="player__art" aria-hidden="true" />}
      <div className="player__meta">
        <p className="player__title">{track.title}</p>
        {track.subtitle ? <p className="player__subtitle">{track.subtitle}</p> : null}
      </div>
      <button
        type="button"
        className="player__toggle"
        onClick={toggle}
        disabled={status === "loading" || status === "error" || status === "signin"}
        aria-label={isPlaying ? `Pause ${track.title}` : `Play ${track.title}`}
      >
        <span aria-hidden="true">{isPlaying ? "❚❚" : "▶"}</span>
      </button>
      <div className="player__progress">
        <progress max={duration || 1} value={progress} aria-label="Playback position" />
        <span className="player__time">{clock(progress)} / {clock(duration)}</span>
      </div>
      <p className="player__status" role="status" aria-live="polite">
        {status === "loading" ? "Loading…" : null}
        {status === "signin" ? <a href={`/auth/login?returnTo=${encodeURIComponent(pathname)}`}>Sign in to listen</a> : null}
        {status === "error" ? message : null}
      </p>
    </section>
  );
}
