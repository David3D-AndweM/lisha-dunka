"use server";

import { revalidatePath } from "next/cache";
import { refundDecisionInput, refundReproposeInput } from "@/lib/finance/refunds";
import { log } from "@/lib/log";
import { type ActionResult, messageFor } from "@/lib/studio/errors";
import { actionClient, type StudioClient } from "@/lib/studio/server";
import { parseForm } from "@/lib/studio/schemas";

/*
 * Refund decisions (ADR 0003). Each Server Action is a public POST endpoint: Next.js rejects cross-origin
 * invocations, every argument is validated here, and the API checks MANAGE_REFUNDS again — this screen only decides
 * what to show, never who may act. The payer's number never reaches this layer; the API holds it.
 */

type Result = ActionResult<undefined>;

const SIGNED_OUT: Result = { ok: false, message: "Your session has ended. Sign in again to continue." };

async function withClient(operation: string, run: (client: StudioClient) => Promise<Result>): Promise<Result> {
  const client = await actionClient();
  if (!client) return SIGNED_OUT;
  try {
    return await run(client);
  } catch (error) {
    log("error", "finance action failed", { operation, error: error instanceof Error ? error.message : "unknown" });
    return { ok: false, message: "The service could not be reached. Try again." };
  }
}

export async function decideRefund(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(refundDecisionInput, form);
  if (!input.ok) return input;
  const { refundId, approve, note } = input.data;
  const result = await withClient("decideRefund", async (client) => {
    const { error, response } = await client.POST("/api/v1/finance/refunds/{id}/decision", {
      params: { path: { id: refundId } },
      body: { approve, note },
    });
    return response.ok ? { ok: true, data: undefined } : messageFor(response.status, error);
  });
  if (result.ok) revalidatePath("/finance/refunds");
  return result;
}

export async function reproposeRefund(_previous: Result, form: FormData): Promise<Result> {
  const input = parseForm(refundReproposeInput, form);
  if (!input.ok) return input;
  const { refundId, note } = input.data;
  const result = await withClient("reproposeRefund", async (client) => {
    const { error, response } = await client.POST("/api/v1/finance/refunds/{id}/repropose", {
      params: { path: { id: refundId } },
      body: { note },
    });
    return response.ok ? { ok: true, data: undefined } : messageFor(response.status, error);
  });
  if (result.ok) revalidatePath("/finance/refunds");
  return result;
}
