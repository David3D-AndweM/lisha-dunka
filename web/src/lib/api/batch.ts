/** Batch lookups (`GET /recordings?ids=`, `GET /me/likes/lookup?ids=`) accept at most this many ids. */
export const LOOKUP_BATCH = 100;

/** Lookups in flight at once for one page, so a long list cannot flood the API (or trip its rate limits). */
export const LOOKUP_CONCURRENCY = 4;

export interface BatchedResult<T> {
  /** Results of the batches that succeeded, in request order. */
  readonly results: T[];
  /** Ids whose batch failed or returned no body: callers must not mistake them for "absent". */
  readonly failed: string[];
}

/** Runs `fetch` over the distinct `ids` in batches of [LOOKUP_BATCH], at most [LOOKUP_CONCURRENCY] at a time. */
export async function fetchInBatches<T>(fetch: (batch: string[]) => Promise<readonly T[] | undefined>, ids: readonly string[]): Promise<BatchedResult<T>> {
  const distinct = [...new Set(ids)];
  const batches: string[][] = [];
  for (let start = 0; start < distinct.length; start += LOOKUP_BATCH) batches.push(distinct.slice(start, start + LOOKUP_BATCH));
  const answers: (readonly T[] | undefined)[] = new Array(batches.length);
  let next = 0;
  async function worker(): Promise<void> {
    while (next < batches.length) {
      const index = next++;
      answers[index] = await fetch(batches[index] as string[]).catch(() => undefined);
    }
  }
  await Promise.all(Array.from({ length: Math.min(LOOKUP_CONCURRENCY, batches.length) }, worker));
  return {
    results: answers.flatMap((answer) => [...(answer ?? [])]),
    failed: batches.flatMap((batch, index) => (answers[index] === undefined ? batch : [])),
  };
}
