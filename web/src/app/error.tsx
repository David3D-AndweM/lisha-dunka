"use client";

export default function ErrorPage({ reset }: { error: Error & { digest?: string }; reset: () => void }) {
  return (
    <section className="hero" role="alert">
      <p className="eyebrow">Something went wrong</p>
      <h1 className="display">We couldn&apos;t load this</h1>
      <p className="lede">It&apos;s probably temporary.</p>
      <button type="button" className="button button--copper" onClick={reset}>Try again</button>
    </section>
  );
}
