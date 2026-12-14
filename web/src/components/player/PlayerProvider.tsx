"use client";

import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import type Hls from "hls.js";

export interface Track {
  recordingId: string;
  title: string;
  subtitle?: string | null;
  artworkUrl?: string | null;
}

type Status = "idle" | "loading" | "playing" | "paused" | "error" | "signin";

interface PlayerState {
  track: Track | null;
  status: Status;
  message: string | null;
  progress: number;
  duration: number;
}

interface PlayerApi extends PlayerState {
  play: (track: Track) => Promise<void>;
  toggle: () => void;
}

const PlayerContext = createContext<PlayerApi | null>(null);

const PROGRESS_INTERVAL_MS = 15_000;

interface Grant {
  playbackSessionId: string;
  mediaUrl: string;
}

async function startSession(recordingId: string): Promise<Grant | "signin" | string> {
  const response = await fetch("/bff/playback-sessions", {
    method: "POST",
    headers: { "Content-Type": "application/json", "Idempotency-Key": `play-${crypto.randomUUID()}` },
    body: JSON.stringify({ recordingId, requestedQuality: "STANDARD" }),
  });
  if (response.status === 401) return "signin";
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as { message?: string } | null;
    return problem?.message ?? "This track can't be played right now.";
  }
  return (await response.json()) as Grant;
}

/** Evidence is best-effort and idempotent per event key; lost events only mean a stream may not qualify. */
function sendEvidence(sessionId: string, kind: "START" | "PROGRESS" | "END", positionMs: number) {
  void fetch(`/bff/playback-sessions/${sessionId}/evidence`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ events: [{ eventKey: `${kind.toLowerCase()}-${crypto.randomUUID()}`, kind, positionMs: Math.max(0, Math.round(positionMs)) }] }),
    keepalive: true,
  }).catch(() => undefined);
}

export function PlayerProvider({ children }: { children: ReactNode }) {
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const hlsRef = useRef<Hls | null>(null);
  const sessionRef = useRef<string | null>(null);
  const lastProgressRef = useRef(0);
  const [state, setState] = useState<PlayerState>({ track: null, status: "idle", message: null, progress: 0, duration: 0 });

  const detach = useCallback(() => {
    hlsRef.current?.destroy();
    hlsRef.current = null;
  }, []);

  useEffect(() => detach, [detach]);

  const play = useCallback(async (track: Track) => {
    const audio = audioRef.current;
    if (!audio) return;
    setState({ track, status: "loading", message: null, progress: 0, duration: 0 });
    const grant = await startSession(track.recordingId);
    if (grant === "signin") return setState((s) => ({ ...s, status: "signin", message: "Sign in to listen." }));
    if (typeof grant === "string") return setState((s) => ({ ...s, status: "error", message: grant }));

    detach();
    sessionRef.current = grant.playbackSessionId;
    lastProgressRef.current = 0;
    if (audio.canPlayType("application/vnd.apple.mpegurl")) {
      audio.src = grant.mediaUrl;
    } else {
      const { default: HlsJs } = await import("hls.js");
      if (!HlsJs.isSupported()) return setState((s) => ({ ...s, status: "error", message: "Your browser can't play this stream." }));
      const hls = new HlsJs({ maxBufferLength: 30 });
      hls.loadSource(grant.mediaUrl);
      hls.attachMedia(audio);
      hlsRef.current = hls;
    }
    try {
      await audio.play();
      sendEvidence(grant.playbackSessionId, "START", 0);
    } catch {
      setState((s) => ({ ...s, status: "paused" }));
    }
  }, [detach]);

  const toggle = useCallback(() => {
    const audio = audioRef.current;
    if (!audio || !state.track) return;
    if (audio.paused) void audio.play();
    else audio.pause();
  }, [state.track]);

  const onTimeUpdate = useCallback(() => {
    const audio = audioRef.current;
    if (!audio) return;
    const positionMs = audio.currentTime * 1000;
    setState((s) => ({ ...s, progress: audio.currentTime, duration: Number.isFinite(audio.duration) ? audio.duration : 0 }));
    if (sessionRef.current && positionMs - lastProgressRef.current >= PROGRESS_INTERVAL_MS) {
      lastProgressRef.current = positionMs;
      sendEvidence(sessionRef.current, "PROGRESS", positionMs);
    }
  }, []);

  const api = useMemo<PlayerApi>(() => ({ ...state, play, toggle }), [state, play, toggle]);

  return (
    <PlayerContext.Provider value={api}>
      {children}
      <audio
        ref={audioRef}
        preload="none"
        onPlaying={() => setState((s) => ({ ...s, status: "playing" }))}
        onPause={() => setState((s) => (s.status === "playing" ? { ...s, status: "paused" } : s))}
        onTimeUpdate={onTimeUpdate}
        onEnded={() => {
          if (sessionRef.current && audioRef.current) sendEvidence(sessionRef.current, "END", audioRef.current.currentTime * 1000);
          setState((s) => ({ ...s, status: "paused" }));
        }}
        onError={() => setState((s) => (s.track ? { ...s, status: "error", message: "Playback failed. Try again." } : s))}
      />
    </PlayerContext.Provider>
  );
}

export function usePlayer(): PlayerApi {
  const value = useContext(PlayerContext);
  if (!value) throw new Error("usePlayer must be used inside <PlayerProvider>");
  return value;
}
