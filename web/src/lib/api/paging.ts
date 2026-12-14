import { z } from "zod";

/** Opaque keyset cursor from `LikePage.nextCursor` (base64url), carried in the URL as `?cursor=`. */
export const libraryCursor = z.string().regex(/^[A-Za-z0-9_-]{1,200}$/);

/** Playlist page start from `Playlist.nextAfter`, carried as `?after=`: a position below the 10,000-item cap. */
export const playlistAfter = z.string().regex(/^\d{1,4}$/).transform(Number);
