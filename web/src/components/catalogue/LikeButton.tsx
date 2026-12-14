"use client";

import { useState } from "react";

/**
 * Optimistic like toggle (ARIA toggle button: a constant name, with aria-pressed carrying the state). Rolls back and
 * explains if the server refuses; ignores clicks while a change is being saved so a double click cannot race its own
 * rollback. A new liked state from the server (a fresh render) is followed, but never while a save is in progress.
 */
export function LikeButton({ recordingId, title, initiallyLiked = false }: { recordingId: string; title: string; initiallyLiked?: boolean }) {
  const [liked, setLiked] = useState(initiallyLiked);
  const [saving, setSaving] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const [serverLiked, setServerLiked] = useState(initiallyLiked);
  if (initiallyLiked !== serverLiked && !saving) {
    setServerLiked(initiallyLiked);
    setLiked(initiallyLiked);
  }

  async function toggle() {
    if (saving) return;
    const next = !liked;
    setLiked(next);
    setSaving(true);
    setProblem(null);
    const response = await fetch(`/bff/me/likes/${recordingId}`, { method: next ? "PUT" : "DELETE" }).catch(() => null);
    if (!response || !response.ok) {
      setLiked(!next);
      setProblem(response?.status === 401 ? "Sign in to save tracks" : "Couldn't save. Try again.");
    }
    setSaving(false);
  }

  return (
    <span className="like">
      <button type="button" className="like__button" aria-pressed={liked} aria-busy={saving} aria-label={`Like ${title}`} onClick={() => void toggle()}>
        <span aria-hidden="true">{liked ? "♥" : "♡"}</span>
      </button>
      {/* Always mounted: a live region created together with its text is often not announced. */}
      <span className="like__problem" role="status">{problem ?? ""}</span>
    </span>
  );
}
