import Link from "next/link";
import { isSignedIn } from "@/lib/api/server";

export async function SiteHeader() {
  const signedIn = await isSignedIn();
  return (
    <header className="site-header">
      <a className="skip-link" href="#main">Skip to content</a>
      <Link href="/" className="wordmark" aria-label="Lisha Dunka home">
        Lisha<span aria-hidden="true">·</span>Dunka
      </Link>
      <nav aria-label="Main navigation" className="site-nav">
        <Link href="/">Discover</Link>
        <Link href="/library">Library</Link>
        {signedIn ? <Link href="/studio">Studio</Link> : null}
      </nav>
      <form action="/search" method="get" role="search" className="site-search">
        <label htmlFor="site-search-q" className="visually-hidden">Search artists, releases and tracks</label>
        <input id="site-search-q" name="q" type="search" placeholder="Search artists, songs…" maxLength={200} autoComplete="off" />
      </form>
      {signedIn ? (
        <form action="/auth/logout" method="post">
          <button type="submit" className="link-button">Sign out</button>
        </form>
      ) : (
        <a href="/auth/login" className="button button--copper">Sign in</a>
      )}
    </header>
  );
}
