import { createHash } from "node:crypto";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const actions = vi.hoisted(() => ({
  startUpload: vi.fn(),
  completeUpload: vi.fn(),
  createArtist: vi.fn(),
  createRelease: vi.fn(),
  addRecording: vi.fn(),
  createParty: vi.fn(),
  proposeRights: vi.fn(),
  transitionRelease: vi.fn(),
}));
const refresh = vi.hoisted(() => vi.fn());

vi.mock("@/app/studio/actions", () => actions);
vi.mock("next/navigation", () => ({ useRouter: () => ({ refresh }) }));

import { AddTrackForm } from "@/components/studio/AddTrackForm";
import { CreateArtistForm } from "@/components/studio/CreateArtistForm";
import { CreatePartyForm } from "@/components/studio/CreatePartyForm";
import { FormMessage } from "@/components/studio/FormMessage";
import { NewReleaseForm } from "@/components/studio/NewReleaseForm";
import { ProcessingWatcher } from "@/components/studio/ProcessingWatcher";
import { RightsForm } from "@/components/studio/RightsForm";
import { StatusStamp } from "@/components/studio/StatusStamp";
import { TransitionButton } from "@/components/studio/TransitionButton";
import { UploadControl } from "@/components/studio/UploadControl";

const RELEASE = "22222222-2222-4222-8222-222222222222";
const RECORDING = "33333333-3333-4333-8333-333333333333";
const SESSION = "99999999-9999-4999-8999-999999999999";

/** Minimal XMLHttpRequest stand-in: records the request and lets each test decide how storage answers. */
class FakeXhr {
  static last: FakeXhr | null = null;
  static respond: (xhr: FakeXhr) => void = (xhr) => xhr.finish(200);
  method = "";
  url = "";
  headers: Record<string, string> = {};
  body: unknown = null;
  status = 0;
  upload: { onprogress: ((event: { lengthComputable: boolean; loaded: number; total: number }) => void) | null } = { onprogress: null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  open(method: string, url: string) { this.method = method; this.url = url; }
  setRequestHeader(name: string, value: string) { this.headers[name] = value; }
  send(body: unknown) { this.body = body; FakeXhr.last = this; queueMicrotask(() => FakeXhr.respond(this)); }
  abort() { this.onabort?.(); }
  finish(status: number) { this.upload.onprogress?.({ lengthComputable: true, loaded: 1, total: 1 }); this.status = status; this.onload?.(); }
}

/** The upload's error region exists from mount; wait for the message to arrive in it. */
async function uploadError(): Promise<string> {
  const alert = screen.getByRole("alert");
  await waitFor(() => expect(alert.textContent).not.toBe(""));
  return alert.textContent ?? "";
}

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined;
  const promise = new Promise<T>((r) => { resolve = r; });
  return { promise, resolve };
}

function chooseFile(label: string | RegExp, file: File) {
  fireEvent.change(screen.getByLabelText(label), { target: { files: [file] } });
}

beforeEach(() => {
  vi.stubGlobal("XMLHttpRequest", FakeXhr);
  FakeXhr.last = null;
  FakeXhr.respond = (xhr) => xhr.finish(200);
  actions.startUpload.mockResolvedValue({ ok: true, data: { uploadSessionId: SESSION, uploadUrl: "https://uploads.example/q/k?sig=1", headers: { "Content-Type": "audio/wav" } } });
  actions.completeUpload.mockResolvedValue({ ok: true, data: undefined });
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe("UploadControl", () => {
  it("hashes the file, PUTs it straight to the presigned URL and confirms the session", async () => {
    const bytes = new TextEncoder().encode("RIFF....WAVEfmt fake master");
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio for Track" />);
    chooseFile("Upload audio for Track", new File([bytes], "track.wav", { type: "audio/wav" }));

    await screen.findByText("Uploaded. We're checking and processing it now.");
    expect(actions.startUpload).toHaveBeenCalledWith({
      kind: "audio", targetId: RECORDING, contentType: "audio/wav", sizeBytes: bytes.length,
      sha256: createHash("sha256").update(bytes).digest("hex"),
    });
    expect(FakeXhr.last?.method).toBe("PUT");
    expect(FakeXhr.last?.url).toBe("https://uploads.example/q/k?sig=1");
    expect(FakeXhr.last?.headers).toEqual({ "Content-Type": "audio/wav" });
    expect(actions.completeUpload).toHaveBeenCalledWith(SESSION, RELEASE);
  });

  it("refuses unsupported files without contacting the server", async () => {
    render(<UploadControl kind="artwork" targetId={RELEASE} releaseId={RELEASE} label="Upload artwork" />);
    chooseFile("Upload artwork", new File(["gif"], "cover.gif", { type: "image/gif" }));
    expect((await screen.findByRole("alert")).textContent).toContain("Unsupported file type");
    expect(actions.startUpload).not.toHaveBeenCalled();
  });

  it("shows the API's refusal to open a session", async () => {
    actions.startUpload.mockResolvedValue({ ok: false, message: "Audio can only be replaced while the release is a draft" });
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.mp3", { type: "audio/mpeg" }));
    expect(await uploadError()).toBe("Audio can only be replaced while the release is a draft");
    expect(FakeXhr.last).toBeNull();
  });

  it("reports a storage failure and never confirms the session", async () => {
    FakeXhr.respond = (xhr) => xhr.finish(403);
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.flac", { type: "" }));
    expect(await uploadError()).toBe("The upload failed. Try again.");
    expect(actions.startUpload.mock.calls[0]?.[0]).toMatchObject({ contentType: "audio/flac" }); // inferred from the extension
    expect(actions.completeUpload).not.toHaveBeenCalled();
  });

  it("explains a dropped connection", async () => {
    FakeXhr.respond = (xhr) => xhr.onerror?.();
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    expect(await uploadError()).toBe("The connection dropped. Try again.");
  });

  it("surfaces a failed confirmation", async () => {
    actions.completeUpload.mockResolvedValue({ ok: false, message: "Upload session expired; start a new upload" });
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    expect(await uploadError()).toBe("Upload session expired; start a new upload");
  });

  it("can be cancelled mid-upload, returning to idle without an error", async () => {
    FakeXhr.respond = () => undefined; // storage never answers
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    fireEvent.click(await screen.findByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("button", { name: "Cancel" })).toBeNull());
    expect(screen.getByRole("alert").textContent).toBe("");
    expect(actions.completeUpload).not.toHaveBeenCalled();
  });

  const TICKET = { ok: true, data: { uploadSessionId: SESSION, uploadUrl: "https://storage.example/put", headers: {} } };

  it("sends nothing when cancelled while the upload session is being opened", async () => {
    const session = deferred<typeof TICKET>();
    actions.startUpload.mockReturnValue(session.promise);
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    await waitFor(() => expect(actions.startUpload).toHaveBeenCalled());
    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));
    await act(async () => session.resolve(TICKET));
    expect(FakeXhr.last).toBeNull(); // no bytes left the browser
    expect(actions.completeUpload).not.toHaveBeenCalled();
    expect(screen.getByRole("alert").textContent).toBe("");
    expect(screen.getByRole("status").textContent).toBe("");
  });

  it("sends nothing when the page is left while the upload session is being opened", async () => {
    const session = deferred<typeof TICKET>();
    actions.startUpload.mockReturnValue(session.promise);
    const { unmount } = render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    await waitFor(() => expect(actions.startUpload).toHaveBeenCalled());
    unmount();
    await act(async () => session.resolve(TICKET));
    expect(FakeXhr.last).toBeNull();
    expect(actions.completeUpload).not.toHaveBeenCalled();
  });

  it("keeps both live regions in the page from the start so screen readers announce changes", async () => {
    FakeXhr.respond = (xhr) => xhr.finish(403);
    render(<UploadControl kind="audio" targetId={RECORDING} releaseId={RELEASE} label="Upload audio" />);
    const status = screen.getByRole("status");
    const alert = screen.getByRole("alert");
    expect([status.textContent, alert.textContent]).toEqual(["", ""]);
    chooseFile("Upload audio", new File(["x"], "a.wav", { type: "audio/wav" }));
    expect(await uploadError()).toBe("The upload failed. Try again.");
    expect(screen.getByRole("status")).toBe(status); // same nodes, only their text changed
    expect(screen.getByRole("alert")).toBe(alert);
    expect(status.textContent).toBe("");
  });
});

describe("RightsForm", () => {
  const parties = [{ id: "11111111-1111-4111-8111-111111111111", displayName: "Me" }, { id: "44444444-4444-4444-8444-444444444444", displayName: "Producer" }];

  it("asks for a payee first when there are none", () => {
    render(<RightsForm releaseId={RELEASE} recordingId={RECORDING} trackTitle="Song" parties={[]} defaultTerritories="ZM" />);
    expect(screen.getByText(/Add a payee first/)).toBeTruthy();
  });

  it("keeps a live total as shares are typed, rows added and removed", () => {
    render(<RightsForm releaseId={RELEASE} recordingId={RECORDING} trackTitle="Song" parties={parties} defaultTerritories="ZM" />);
    fireEvent.change(screen.getByLabelText("Share for payee 1, percent"), { target: { value: "62.5" } });
    expect(screen.getByText("Total 62.5% of 100%")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Add another payee" }));
    expect(screen.queryByRole("button", { name: "Add another payee" })).toBeNull(); // one row per available payee
    fireEvent.change(screen.getByLabelText("Share for payee 2, percent"), { target: { value: "37.5" } });
    expect(screen.getByText("Total 100% of 100%").className).toContain("splits__total--ok");
    fireEvent.change(screen.getByLabelText("Share for payee 2, percent"), { target: { value: "abc" } });
    expect(screen.getByText("Total 62.5% of 100%")).toBeTruthy(); // unparseable input does not count
    fireEvent.click(screen.getByRole("button", { name: "Remove payee 2" }));
    expect(screen.queryByLabelText("Share for payee 2, percent")).toBeNull();
  });

  it("shows the server's verdict", async () => {
    actions.proposeRights.mockResolvedValue({ ok: false, message: "Shares must add up to exactly 100% (they add up to 90%)." });
    render(<RightsForm releaseId={RELEASE} recordingId={RECORDING} trackTitle="Song" parties={parties} defaultTerritories="ZM" />);
    fireEvent.submit(screen.getByRole("form", { name: "Propose rights split for Song" }));
    expect((await screen.findByRole("alert")).textContent).toContain("they add up to 90%");
  });
});

describe("simple studio forms report failures accessibly", () => {
  const failure = { ok: false, message: "Release does not meet the required gates", details: ["release has no recordings"] };

  it.each([
    ["create artist", () => <CreateArtistForm />, actions.createArtist, "form"],
    ["new release", () => <NewReleaseForm artistId={RELEASE} />, actions.createRelease, "form"],
    ["add track", () => <AddTrackForm releaseId={RELEASE} nextTrackNumber={2} />, actions.addRecording, "form"],
    ["add payee", () => <CreatePartyForm releaseId={RELEASE} hasSelf={false} />, actions.createParty, "form"],
    ["transition", () => <TransitionButton releaseId={RELEASE} transition="submit-review" label="Submit for review" />, actions.transitionRelease, "form"],
  ])("%s", async (_name, ui, action) => {
    action.mockResolvedValue(failure);
    const { container } = render(ui());
    fireEvent.submit(container.querySelector("form") as HTMLFormElement);
    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toContain("Release does not meet the required gates");
    expect(alert.textContent).toContain("release has no recordings");
    expect(action).toHaveBeenCalledTimes(1);
  });

  it("confirms success where the form stays on the page", async () => {
    actions.createParty.mockResolvedValue({ ok: true, data: undefined });
    const { container } = render(<CreatePartyForm releaseId={RELEASE} hasSelf />);
    expect(screen.queryByLabelText("This is me")).toBeNull();
    fireEvent.submit(container.querySelector("form") as HTMLFormElement);
    expect((await screen.findByRole("status")).textContent).toBe("Payee added.");
  });

  it("keeps what the artist typed when the server refuses, and clears it after success", async () => {
    actions.addRecording.mockResolvedValueOnce({ ok: false, message: "Track number already used" });
    render(<AddTrackForm releaseId={RELEASE} nextTrackNumber={2} />);
    const title = screen.getByLabelText("Track title") as HTMLInputElement;
    fireEvent.change(title, { target: { value: "Kitwe Rain" } });
    fireEvent.submit(screen.getByRole("form", { name: "Add a track" }));
    await screen.findByRole("alert");
    expect(title.value).toBe("Kitwe Rain"); // React would reset uncontrolled fields after a plain form action

    actions.addRecording.mockResolvedValueOnce({ ok: true, data: undefined });
    fireEvent.submit(screen.getByRole("form", { name: "Add a track" }));
    await screen.findByRole("status");
    await waitFor(() => expect(title.value).toBe(""));
  });

  it("disables a transition whose gates are open and links it to them", () => {
    render(<TransitionButton releaseId={RELEASE} transition="submit-review" label="Submit for review" disabled describedBy="open-gates" />);
    const button = screen.getByRole("button", { name: "Submit for review" });
    expect(button.hasAttribute("disabled")).toBe(true);
    expect(button.getAttribute("aria-describedby")).toBe("open-gates");
  });
});

describe("FormMessage and StatusStamp", () => {
  it("shows no text while idle or after a silent success", () => {
    const { container } = render(<><FormMessage state={{ ok: false, message: "" }} /><FormMessage state={{ ok: true, data: undefined }} /></>);
    expect(container.textContent).toBe("");
  });

  it("keeps its live regions mounted and only changes their text", () => {
    const { rerender } = render(<FormMessage state={{ ok: false, message: "" }} success="Saved." />);
    const status = screen.getByRole("status");
    const alert = screen.getByRole("alert");
    rerender(<FormMessage state={{ ok: false, message: "Shares must add up to 100%.", details: ["Payee 2 is missing"] }} success="Saved." />);
    expect(screen.getByRole("alert")).toBe(alert);
    expect(alert.textContent).toBe("Shares must add up to 100%.Payee 2 is missing");
    expect(status.textContent).toBe("");
    rerender(<FormMessage state={{ ok: true, data: undefined }} success="Saved." />);
    expect(screen.getByRole("status")).toBe(status);
    expect([status.textContent, alert.textContent]).toEqual(["Saved.", ""]);
  });

  it("labels every lifecycle state in words", () => {
    render(<>{(["DRAFT", "IN_REVIEW", "REJECTED", "PUBLISHED", "TAKEN_DOWN"] as const).map((s) => <StatusStamp key={s} status={s} />)}</>);
    for (const label of ["Draft", "In review", "Changes requested", "Live", "Taken down"]) expect(screen.getByText(label)).toBeTruthy();
    expect(screen.getByText("Taken down").className).toBe("stamp stamp--taken-down");
  });
});

describe("ProcessingWatcher", () => {
  it("refreshes while processing and the tab is visible, and gives up after about three minutes", () => {
    vi.useFakeTimers();
    render(<ProcessingWatcher active />);
    act(() => { vi.advanceTimersByTime(4_000 * 3); });
    expect(refresh).toHaveBeenCalledTimes(3);
    act(() => { vi.advanceTimersByTime(4_000 * 100); });
    expect(refresh).toHaveBeenCalledTimes(45);
  });

  it("does nothing when idle or hidden", () => {
    vi.useFakeTimers();
    const { rerender } = render(<ProcessingWatcher active={false} />);
    act(() => { vi.advanceTimersByTime(20_000); });
    expect(refresh).not.toHaveBeenCalled();
    vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
    rerender(<ProcessingWatcher active />);
    act(() => { vi.advanceTimersByTime(20_000); });
    expect(refresh).not.toHaveBeenCalled();
  });
});
