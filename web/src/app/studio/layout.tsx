import Link from "next/link";
import type { ReactNode } from "react";
import "@/styles/forms.css";
import "@/styles/studio.css";

/** Artist portal shell. Its stylesheet is scoped to these routes, so listeners never download it. */
export default function StudioLayout({ children }: { readonly children: ReactNode }) {
  return (
    <div className="studio">
      <nav aria-label="Studio" className="studio-nav">
        <span className="studio-nav__mark">Studio</span>
        <Link href="/studio">Your artists</Link>
        <Link href="/studio/earnings">Earnings</Link>
      </nav>
      {children}
    </div>
  );
}
