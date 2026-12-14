"use server";

import { revalidatePath } from "next/cache";
import { redirect } from "next/navigation";
import { config } from "@/lib/config";
import { log } from "@/lib/log";
import { type ActionResult, messageFor } from "@/lib/studio/errors";
import { actionClient, type StudioClient } from "@/lib/studio/server";
import { isTrustedUploadUrl } from "@/lib/studio/uploads";
import {
  addRecordingInput,
  completeUploadInput,
  createArtistInput,
  createPartyInput,
  createReleaseInput,
  parseForm,
  parseInput,
  proposeRightsInput,
  startUploadInput,
  type StartUploadInput,
  transitionInput,
} from "@/lib/studio/schemas";

/*
 * Studio mutations. Each Server Action is a public POST endpoint: Next.js rejects cross-origin invocations (Origin must
 * match Host), and every argument is validated here before the API validates it again. The access token never
 * reaches the browser; actions run on the server with the session cookie.
 */

type Result<T = undefined> = ActionResult<T>;

const SIGNED_OUT: Result<never> = { ok: false, message: "Your session has ended. Sign in again to continue." };

async function withClient<T>(operation: string, run: (client: StudioClient) => Promise<Result<T>>): Promise<Result<T>> {
  const client = await actionClient();
  if (!client) return SIGNED_OUT;
  try {
    return await run(client);
  } catch (error) {
    log("error", "studio action failed", { operation, error: error instanceof Error ? error.message : "unknown" });
    return { ok: false, message: "The service could not be reached. Try again." };
  }
}

export async function createArtist(_previous: Result<never>, form: FormData): Promise<Result<never>> {
  const input = parseForm(createArtistInput, form);
  if (!input.ok) return input;
  const result = await withClient<string>("createArtist", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/artists", { body: input.data });
    return data ? { ok: true, data: data.id } : messageFor(response.status, error);
  });
  if (!result.ok) return result;
  redirect(`/studio/artists/${result.data}`);
}

export async function createRelease(_previous: Result<never>, form: FormData): Promise<Result<never>> {
  const input = parseForm(createReleaseInput, form);
  if (!input.ok) return input;
  const result = await withClient<string>("createRelease", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/releases", { body: input.data });
    return data ? { ok: true, data: data.id } : messageFor(response.status, error);
  });
  if (!result.ok) return result;
  redirect(`/studio/releases/${result.data}`);
}

export async function addRecording(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(addRecordingInput, form);
  if (!input.ok) return input;
  const { releaseId, trackNumber, title, isrc } = input.data;
  return withClient<undefined>("addRecording", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/releases/{releaseId}/recordings", {
      params: { path: { releaseId } },
      body: { trackNumber, title, isrc },
    });
    if (!data) return messageFor(response.status, error);
    revalidatePath(`/studio/releases/${releaseId}`);
    return { ok: true, data: undefined };
  });
}

export async function createParty(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(createPartyInput, form);
  if (!input.ok) return input;
  const { releaseId, displayName, linkToMe } = input.data;
  return withClient<undefined>("createParty", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/rights-parties", { body: { displayName, linkToMe } });
    if (!data) return messageFor(response.status, error);
    revalidatePath(`/studio/releases/${releaseId}`);
    return { ok: true, data: undefined };
  });
}

export async function proposeRights(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(proposeRightsInput, form);
  if (!input.ok) return input;
  const { releaseId, recordingId, territories, effectiveFrom, evidenceRef, splits } = input.data;
  return withClient<undefined>("proposeRights", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/recordings/{recordingId}/rights", {
      params: { path: { recordingId } },
      body: { territories, effectiveFrom, evidenceRef, splits: [...splits] },
    });
    if (!data) return messageFor(response.status, error);
    revalidatePath(`/studio/releases/${releaseId}`);
    return { ok: true, data: undefined };
  });
}

/** Release lifecycle transitions available to artists. Reviewing and publishing are platform duties, not offered here. */
export async function transitionRelease(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(transitionInput, form);
  if (!input.ok) return input;
  const { releaseId, transition } = input.data;
  return withClient<undefined>(transition, async (client) => {
    const params = { params: { path: { releaseId } } };
    const { data, error, response } = transition === "submit-review"
      ? await client.POST("/api/v1/releases/{releaseId}/submit-review", params)
      : await client.POST("/api/v1/releases/{releaseId}/reopen", params);
    if (!data) return messageFor(response.status, error);
    revalidatePath(`/studio/releases/${releaseId}`);
    return { ok: true, data: undefined };
  });
}

export interface UploadTicket {
  readonly uploadSessionId: string;
  readonly uploadUrl: string;
  readonly headers: Readonly<Record<string, string>>;
}

export type { StartUploadInput };

/** Opens an upload session; the browser then PUTs the file straight to private storage. */
export async function startUpload(request: StartUploadInput): Promise<Result<UploadTicket>> {
  const input = parseInput(startUploadInput, request);
  if (!input.ok) return input;
  const { kind, targetId, contentType, sizeBytes, sha256 } = input.data;
  const body = { contentType, sizeBytes, sha256 };

  return withClient<UploadTicket>("startUpload", async (client) => {
    const { data, error, response } = kind === "audio"
      ? await client.POST("/api/v1/recordings/{recordingId}/upload-sessions", { params: { path: { recordingId: targetId } }, body })
      : await client.POST("/api/v1/releases/{releaseId}/artwork-upload-sessions", { params: { path: { releaseId: targetId } }, body });
    if (!data) return messageFor(response.status, error);
    if (data.method !== "PUT" || !isTrustedUploadUrl(data.uploadUrl, config().uploadOrigin)) {
      log("error", "refusing upload URL outside the configured storage origin", { operation: "startUpload" });
      return { ok: false, message: "Uploads are misconfigured. Contact support." };
    }
    return { ok: true, data: { uploadSessionId: data.uploadSessionId, uploadUrl: data.uploadUrl, headers: data.requiredHeaders } };
  });
}

/** Confirms the object landed; the media pipeline then scans and processes it asynchronously. */
export async function completeUpload(uploadSessionId: string, releaseId: string): Promise<Result> {
  const input = parseInput(completeUploadInput, { uploadSessionId, releaseId });
  if (!input.ok) return input;
  return withClient<undefined>("completeUpload", async (client) => {
    const { data, error, response } = await client.POST("/api/v1/upload-sessions/{sessionId}/complete", {
      params: { path: { sessionId: input.data.uploadSessionId } },
    });
    if (!data) return messageFor(response.status, error);
    revalidatePath(`/studio/releases/${input.data.releaseId}`);
    return { ok: true, data: undefined };
  });
}
