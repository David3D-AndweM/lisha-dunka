import Link from "next/link";
import type { ReactNode } from "react";
import "@/styles/forms.css";
import "@/styles/finance.css";

/** Finance console shell. Its stylesheet is scoped to these routes, so listeners never download it. */
export default function FinanceLayout({ children }: { readonly children: ReactNode }) {
  return (
    <div className="finance">
      <nav aria-label="Finance" className="finance-nav">
        <span className="finance-nav__mark">Finance</span>
        <Link href="/finance/refunds">Refunds</Link>
      </nav>
      {children}
    </div>
  );
}
