"use client";

import { useEffect, useId, useRef, useState } from "react";
import { completeUpload, startUpload } from "@/app/studio/actions";
import { sha256OfFile } from "@/lib/studio/sha256";
import { checkFile, UPLOAD_RULES, type UploadKind } from "@/lib/studio/uploads";

type Phase =
  | { readonly name: "idle" }
  | { readonly name: "hashing"; readonly progress: number }
  | { readonly name: "uploading"; readonly progress: number }
  | { readonly name: "confirming" }
  | { readonly name: "done" }
  | { readonly name: "failed"; readonly message: string };

interface UploadControlProps {
  readonly kind: UploadKind;
  /** Recording id for audio, release id for artwork. */
  readonly targetId: string;
  readonly releaseId: string;
  readonly label: string;
}

/** PUTs the file to the presigned storage URL, reporting upload progress (fetch cannot). Rejects on abort or non-2xx. */
function putFile(url: string, headers: Readonly<Record<string, string>>, file: File, onProgress: (fraction: number) => void, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) return reject(new DOMException("aborted", "AbortError")); // cancelled before we got here
    const xhr = new XMLHttpRequest();
    xhr.open("PUT", url);
    for (const [name, value] of Object.entries(headers)) xhr.setRequestHeader(name, value);
    xhr.upload.onprogress = (event) => { if (event.lengthComputable) onProgress(event.loaded / event.total); };
    xhr.onload = () => (xhr.status >= 200 && xhr.status < 300 ? resolve() : reject(new Error(`storage responded ${xhr.status}`)));
    xhr.onerror = () => reject(new Error("network error"));
    xhr.onabort = () => reject(new DOMException("aborted", "AbortError"));
    signal.addEventListener("abort", () => xhr.abort(), { once: true });
    xhr.send(file);
  });
}

function statusText(phase: Phase): string {
  switch (phase.name) {
    case "hashing": return "Preparing file…";
    case "uploading": return `Uploading… ${Math.round(phase.progress * 100)}%`;
    case "confirming": return "Confirming upload…";
    case "done": return "Uploaded. We're checking and processing it now.";
    case "idle":
    case "failed": return "";
  }
}

/**
 * Artist upload: validate locally, hash in constant memory, open an upload session, send the bytes straight to private
 * storage (never through our servers), then confirm. Processing continues server-side; the page shows its outcome.
 */
export function UploadControl({ kind, targetId, releaseId, label }: UploadControlProps) {
  const inputId = useId();
  const hintId = useId();
  const [phase, setPhase] = useState<Phase>({ name: "idle" });
  const abort = useRef<AbortController | null>(null);
  const rule = UPLOAD_RULES[kind];

  useEffect(() => () => abort.current?.abort(), []);

  async function upload(file: File) {
    const check = checkFile(kind, file);
    if (!check.ok) return setPhase({ name: "failed", message: check.error });
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    try {
      setPhase({ name: "hashing", progress: 0 });
      const sha256 = await sha256OfFile(file, (progress) => setPhase({ name: "hashing", progress }), controller.signal);
      const ticket = await startUpload({ kind, targetId, contentType: check.contentType, sizeBytes: file.size, sha256 });
      // Server Actions cannot be aborted: if the artist cancelled (or left) while the session was opening, stop here.
      // The unused session expires with the quarantine bucket's lifecycle rule.
      controller.signal.throwIfAborted();
      if (!ticket.ok) return setPhase({ name: "failed", message: ticket.message });
      setPhase({ name: "uploading", progress: 0 });
      await putFile(ticket.data.uploadUrl, ticket.data.headers, file, (progress) => setPhase({ name: "uploading", progress }), controller.signal);
      setPhase({ name: "confirming" });
      const confirmed = await completeUpload(ticket.data.uploadSessionId, releaseId);
      setPhase(confirmed.ok ? { name: "done" } : { name: "failed", message: confirmed.message });
    } catch (error) {
      if (controller.signal.aborted) return setPhase({ name: "idle" });
      setPhase({ name: "failed", message: error instanceof Error && error.message === "network error" ? "The connection dropped. Try again." : "The upload failed. Try again." });
    }
  }

  const busy = phase.name === "hashing" || phase.name === "uploading" || phase.name === "confirming";
  const progress = phase.name === "hashing" || phase.name === "uploading" ? phase.progress : null;

  return (
    <div className="upload">
      <label htmlFor={inputId} className={`upload__label${busy ? " upload__label--busy" : ""}`}>{label}</label>
      <input
        id={inputId}
        type="file"
        accept={rule.accept}
        disabled={busy}
        aria-describedby={hintId}
        className="upload__input"
        onChange={(event) => {
          const file = event.currentTarget.files?.[0];
          event.currentTarget.value = ""; // choosing the same file again must re-trigger
          if (file) void upload(file);
        }}
      />
      <p id={hintId} className="hint">{rule.label}.</p>
      {progress !== null ? <progress max={1} value={progress} aria-label={phase.name === "hashing" ? "Preparing file" : "Uploading"} /> : null}
      {/* Both live regions stay mounted; only their text changes, which screen readers announce reliably. */}
      <p className="upload__status" role="status">{statusText(phase)}</p>
      <p className="upload__status upload__status--error" role="alert">{phase.name === "failed" ? phase.message : ""}</p>
      {busy ? <button type="button" className="link-button" onClick={() => abort.current?.abort()}>Cancel</button> : null}
    </div>
  );
}
