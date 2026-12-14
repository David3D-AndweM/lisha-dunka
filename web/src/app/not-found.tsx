import Link from "next/link";

export default function NotFound() {
  return (
    <section className="hero">
      <p className="eyebrow">404</p>
      <h1 className="display">Nothing playing here</h1>
      <p className="lede">That page doesn&apos;t exist or is no longer available. <Link href="/">Back to the charts</Link></p>
    </section>
  );
}
