import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { LikeButton } from "@/components/catalogue/LikeButton";
import { TrackRow } from "@/components/catalogue/TrackRow";
import { PlayButton } from "@/components/player/PlayButton";
import { PlayerBar } from "@/components/player/PlayerBar";
import { PlayerProvider, usePlayer } from "@/components/player/PlayerProvider";

vi.mock("next/navigation", () => ({ usePathname: () => "/releases/abc" }));

const track = { recordingId: "33333333-3333-4333-8333-333333333333", title: "Kalindula Morning", subtitle: "Mwila", artworkUrl: null };
const grant = { playbackSessionId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", mediaUrl: "https://cdn.example/g/t/recordings/x/y/standard/index.m3u8" };

function jsonResponse(status: number, body: unknown): Response {
  return new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function renderPlayer(ui = <PlayButton track={track} />) {
  return render(<PlayerProvider>{ui}<PlayerBar /></PlayerProvider>);
}

let fetchMock: ReturnType<typeof vi.fn>;

beforeEach(() => {
  fetchMock = vi.fn();
  vi.stubGlobal("fetch", fetchMock);
  // jsdom has no media pipeline: report native HLS support and resolve play() by firing 'playing'.
  vi.spyOn(HTMLMediaElement.prototype, "canPlayType").mockReturnValue("maybe");
  // Model the element's paused state the way a browser does, so toggle() sees real transitions.
  const playing = new WeakSet<HTMLMediaElement>();
  vi.spyOn(HTMLMediaElement.prototype, "paused", "get").mockImplementation(function (this: HTMLMediaElement) {
    return !playing.has(this);
  });
  vi.spyOn(HTMLMediaElement.prototype, "play").mockImplementation(function (this: HTMLMediaElement) {
    playing.add(this);
    this.dispatchEvent(new Event("playing"));
    return Promise.resolve();
  });
  vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(function (this: HTMLMediaElement) {
    playing.delete(this);
    this.dispatchEvent(new Event("pause"));
  });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe("player", () => {
  it("requests a grant with an idempotency key, plays the CDN stream and reports a START event", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(201, grant)).mockResolvedValue(jsonResponse(202, {}));
    renderPlayer();

    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));

    await screen.findByRole("region", { name: "Now playing" });
    await waitFor(() => expect(screen.getAllByRole("button", { name: "Pause Kalindula Morning" })).toHaveLength(2));
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("/bff/playback-sessions");
    expect((init.headers as Record<string, string>)["Idempotency-Key"]).toMatch(/^play-/);
    expect(document.querySelector("audio")?.getAttribute("src")).toBe(grant.mediaUrl);
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith(`/bff/playback-sessions/${grant.playbackSessionId}/evidence`, expect.objectContaining({ method: "POST" })));
    const evidence = JSON.parse((fetchMock.mock.calls[1] as [string, RequestInit])[1].body as string) as { events: { kind: string }[] };
    expect(evidence.events[0]?.kind).toBe("START");
  });

  it("reports progress evidence every 15 seconds of playback and END when the track finishes", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(201, grant)).mockResolvedValue(jsonResponse(202, {}));
    renderPlayer();
    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));
    await screen.findByRole("region", { name: "Now playing" });
    const audio = document.querySelector("audio") as HTMLAudioElement;

    for (const seconds of [10, 16, 20, 32]) {
      Object.defineProperty(audio, "currentTime", { configurable: true, value: seconds });
      act(() => { audio.dispatchEvent(new Event("timeupdate")); });
    }
    act(() => { audio.dispatchEvent(new Event("ended")); });

    const kinds = fetchMock.mock.calls.slice(1).map((call) => (JSON.parse((call as [string, RequestInit])[1].body as string) as { events: { kind: string }[] }).events[0]?.kind);
    expect(kinds).toEqual(["START", "PROGRESS", "PROGRESS", "END"]);
  });

  it("asks the listener to sign in when the session is missing", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(401, { code: "UNAUTHENTICATED" }));
    renderPlayer();
    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));
    const link = await screen.findByRole("link", { name: "Sign in to listen" });
    expect(link.getAttribute("href")).toBe("/auth/login?returnTo=%2Freleases%2Fabc");
  });

  it("shows the API's reason when playback is refused", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(403, { code: "NOT_AVAILABLE_IN_TERRITORY", message: "Not available in your region" }));
    renderPlayer();
    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));
    expect(await screen.findByText("Not available in your region")).toBeTruthy();
  });

  it("toggles pause and resume on the current track", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(201, grant)).mockResolvedValue(jsonResponse(202, {}));
    renderPlayer();
    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));
    const [rowButton] = await screen.findAllByRole("button", { name: "Pause Kalindula Morning" });
    fireEvent.click(rowButton as HTMLElement);
    await waitFor(() => expect(screen.getAllByRole("button", { name: "Play Kalindula Morning" })).toHaveLength(2));
    const [rowPlay] = screen.getAllByRole("button", { name: "Play Kalindula Morning" }); // row button precedes the bar
    fireEvent.click(rowPlay as HTMLElement);
    await waitFor(() => expect(screen.getAllByRole("button", { name: "Pause Kalindula Morning" }).length).toBeGreaterThan(0));
  });

  it("reports an error when the audio element fails", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(201, grant)).mockResolvedValue(jsonResponse(202, {}));
    renderPlayer();
    fireEvent.click(screen.getByRole("button", { name: "Play Kalindula Morning" }));
    await screen.findByRole("region", { name: "Now playing" });
    act(() => { document.querySelector("audio")?.dispatchEvent(new Event("error")); });
    expect(await screen.findByText("Playback failed. Try again.")).toBeTruthy();
  });

  it("requires the provider", () => {
    function Orphan() {
      usePlayer();
      return null;
    }
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    expect(() => render(<Orphan />)).toThrow(/PlayerProvider/);
  });
});

describe("like button", () => {
  const button = () => screen.getByRole("button", { name: "Like Kalindula Morning" });

  it("likes optimistically through the BFF; the name stays constant and aria-pressed carries the state", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(204, null));
    render(<LikeButton recordingId={track.recordingId} title={track.title} />);
    expect(button().getAttribute("aria-pressed")).toBe("false");
    fireEvent.click(button());
    expect(button().getAttribute("aria-pressed")).toBe("true");
    expect(fetchMock).toHaveBeenCalledWith(`/bff/me/likes/${track.recordingId}`, { method: "PUT" });
  });

  it("rolls back and explains when not signed in or the request fails", async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse(401, {})).mockRejectedValueOnce(new Error("offline"));
    render(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked />);
    fireEvent.click(button());
    expect(await screen.findByText("Sign in to save tracks")).toBeTruthy();
    expect(button().getAttribute("aria-pressed")).toBe("true");
    fireEvent.click(button());
    expect(await screen.findByText("Couldn't save. Try again.")).toBeTruthy();
    expect(button().getAttribute("aria-pressed")).toBe("true");
  });

  it("ignores clicks while a change is being saved, so a double click cannot race its own rollback", async () => {
    let finish: (r: Response) => void = () => undefined;
    fetchMock.mockReturnValueOnce(new Promise<Response>((resolve) => { finish = resolve; }));
    render(<LikeButton recordingId={track.recordingId} title={track.title} />);
    fireEvent.click(button());
    fireEvent.click(button());
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(button().getAttribute("aria-busy")).toBe("true");
    finish(jsonResponse(204, null));
    await waitFor(() => expect(button().getAttribute("aria-busy")).toBe("false"));
    expect(button().getAttribute("aria-pressed")).toBe("true");
  });
});

describe("like button live state", () => {
  const button = () => screen.getByRole("button", { name: "Like Kalindula Morning" });

  it("keeps its status region mounted, so a failure is announced when its text appears", async () => {
    fetchMock.mockRejectedValueOnce(new Error("offline"));
    render(<LikeButton recordingId={track.recordingId} title={track.title} />);
    const region = screen.getByRole("status");
    fireEvent.click(button());
    await waitFor(() => expect(region.textContent).toBe("Couldn't save. Try again."));
    expect(screen.getByRole("status")).toBe(region);
  });

  it("does not let a server re-render interrupt a save in progress, and follows the server once idle", async () => {
    let finish: (r: Response) => void = () => undefined;
    fetchMock.mockReturnValueOnce(new Promise<Response>((resolve) => { finish = resolve; }));
    const { rerender } = render(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked={false} />);
    fireEvent.click(button());
    rerender(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked={false} />);
    expect(button().getAttribute("aria-pressed")).toBe("true"); // the optimistic like survives
    fireEvent.click(button());
    expect(fetchMock).toHaveBeenCalledTimes(1); // still guarded
    finish(jsonResponse(204, null));
    await waitFor(() => expect(button().getAttribute("aria-busy")).toBe("false"));
    rerender(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked={false} />);
    expect(button().getAttribute("aria-pressed")).toBe("true"); // unchanged server value: local state stands
    rerender(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked />);
    rerender(<LikeButton recordingId={track.recordingId} title={track.title} initiallyLiked={false} />);
    expect(button().getAttribute("aria-pressed")).toBe("false"); // a new server value is followed
  });
});

describe("track row", () => {
  it("renders playable tracks with play and like controls", () => {
    render(<PlayerProvider><ol><TrackRow recordingId={track.recordingId} number={1} title={track.title} subtitle="Mwila" durationMs={214000} /></ol></PlayerProvider>);
    expect(screen.getByText("3:34")).toBeTruthy();
    expect(screen.getByRole("button", { name: "Play Kalindula Morning" })).toBeTruthy();
    expect(screen.getByText("1")).toBeTruthy();
  });

  it("keeps withdrawn tracks visible without controls", () => {
    render(<PlayerProvider><ol><TrackRow recordingId={track.recordingId} number={2} title="Withdrawn" available={false} /></ol></PlayerProvider>);
    expect(screen.getByText("No longer available")).toBeTruthy();
    expect(screen.queryByRole("button")).toBeNull();
  });

  it("says when details failed to load instead of calling the track withdrawn", () => {
    render(<PlayerProvider><ol><TrackRow recordingId={track.recordingId} title="Unknown" detailsMissing /></ol></PlayerProvider>);
    expect(screen.getByText("Details couldn't load. Refresh to try again.")).toBeTruthy();
    expect(screen.queryByText("No longer available")).toBeNull();
    expect(screen.queryByRole("button")).toBeNull();
  });

  it("shows no position when the list has no meaningful order", () => {
    const { container } = render(<PlayerProvider><ol><TrackRow recordingId={track.recordingId} title={track.title} /></ol></PlayerProvider>);
    expect(container.querySelector(".track__number")?.textContent ?? "").toBe("");
  });

  it("follows a new liked state from the server", () => {
    const row = (liked: boolean) => <PlayerProvider><ol><TrackRow recordingId={track.recordingId} title={track.title} liked={liked} /></ol></PlayerProvider>;
    const { rerender } = render(row(false));
    rerender(row(true));
    expect(screen.getByRole("button", { name: "Like Kalindula Morning" }).getAttribute("aria-pressed")).toBe("true");
  });
});

