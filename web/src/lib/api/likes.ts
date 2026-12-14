import { fetchInBatches } from "@/lib/api/batch";

/** Which of `ids` the signed-in listener has liked. A failed batch counts as "not liked": the heart just starts empty. */
export async function likedAmong(lookup: (batch: string[]) => Promise<readonly string[] | undefined>, ids: readonly string[]): Promise<Set<string>> {
  const asked = new Set(ids);
  return new Set((await fetchInBatches(lookup, ids)).results.filter((id) => asked.has(id)));
}
