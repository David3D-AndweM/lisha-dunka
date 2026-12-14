"use client";

import { useRouter } from "next/navigation";
import { useEffect } from "react";

const INTERVAL_MS = 4_000;
const MAX_POLLS = 45; // ~3 minutes; long transcodes are picked up on the next visit

/** While uploads are being processed, re-renders the page periodically so outcomes appear without a manual reload. */
export function ProcessingWatcher({ active }: { readonly active: boolean }) {
  const router = useRouter();
  useEffect(() => {
    if (!active) return;
    let polls = 0;
    const timer = setInterval(() => {
      polls += 1;
      if (polls > MAX_POLLS || document.visibilityState !== "visible") return;
      router.refresh();
    }, INTERVAL_MS);
    return () => clearInterval(timer);
  }, [active, router]);
  return null;
}
