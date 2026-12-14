"use client";

import { usePlayer, type Track } from "./PlayerProvider";

export function PlayButton({ track, variant = "row" }: { track: Track; variant?: "row" | "hero" }) {
  const { play, toggle, track: current, status } = usePlayer();
  const isCurrent = current?.recordingId === track.recordingId;
  const isPlaying = isCurrent && status === "playing";
  return (
    <button
      type="button"
      className={`play-button play-button--${variant}`}
      aria-label={isPlaying ? `Pause ${track.title}` : `Play ${track.title}`}
      aria-pressed={isPlaying}
      onClick={() => (isCurrent && status !== "error" && status !== "signin" ? toggle() : void play(track))}
    >
      <span aria-hidden="true">{isPlaying ? "❚❚" : "▶"}</span>
    </button>
  );
}
