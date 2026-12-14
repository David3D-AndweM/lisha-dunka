import type { components } from "@/lib/api/schema";

type ReleaseStatus = components["schemas"]["Release"]["status"];

const LABELS: Readonly<Record<ReleaseStatus, string>> = {
  DRAFT: "Draft",
  IN_REVIEW: "In review",
  REJECTED: "Changes requested",
  PUBLISHED: "Live",
  TAKEN_DOWN: "Taken down",
};

/** Lifecycle stamp. Colour reinforces, never replaces, the text label. */
export function StatusStamp({ status }: { readonly status: ReleaseStatus }) {
  return <span className={`stamp stamp--${status.toLowerCase().replace("_", "-")}`}>{LABELS[status]}</span>;
}
