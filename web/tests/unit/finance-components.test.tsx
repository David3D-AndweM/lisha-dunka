import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

const actions = vi.hoisted(() => ({ decideRefund: vi.fn(), reproposeRefund: vi.fn() }));
vi.mock("@/app/finance/refunds/actions", () => actions);

import { RefundCard } from "@/components/finance/RefundCard";
import type { Refund } from "@/lib/finance/refunds";

const REFUND = "44444444-4444-4444-8444-444444444444";

const refund = (overrides: Partial<Refund> = {}): Refund => ({
  id: REFUND,
  collectionId: "55555555-5555-4555-8555-555555555555",
  attempt: 1,
  amountMinor: 50_000,
  currency: "ZMW",
  provider: "mtn",
  reason: "UNDERPAYMENT",
  note: "Refund for order 1a2b3c4d: paid K300.00, due K500.00",
  status: "PROPOSED",
  decisionNote: null,
  failureReason: null,
  createdAt: "2026-12-16T08:00:00Z",
  ...overrides,
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe("a refund waiting for a decision", () => {
  it("leads with the amount, what happened, and what approving will do", () => {
    render(<RefundCard refund={refund()} />);
    expect(screen.getByRole("article", { name: /K.500\.00/ })).toBeTruthy();
    expect(screen.getByText(/paid less than the order came to/i)).toBeTruthy();
    expect(screen.getByText(/no tickets were issued/i)).toBeTruthy();
  });

  it("shows the payer their exact words, labelled as what the payer will see", () => {
    render(<RefundCard refund={refund()} />);
    const note = screen.getByText("Refund for order 1a2b3c4d: paid K300.00, due K500.00");
    expect(note).toBeTruthy();
    expect(screen.getByText(/what the payer sees/i)).toBeTruthy();
  });

  it("will not submit a decision without a reason", () => {
    render(<RefundCard refund={refund()} />);
    const note = screen.getByLabelText(/why/i) as HTMLTextAreaElement;
    const approve = screen.getByRole("button", { name: /approve/i }) as HTMLButtonElement;

    expect(note.required).toBe(true);
    expect(note.form?.checkValidity()).toBe(false);
    note.form?.requestSubmit(approve); // the browser blocks an invalid form; nothing is sent
    expect(actions.decideRefund).not.toHaveBeenCalled();

    fireEvent.change(note, { target: { value: "checked with the payer" } });
    expect(note.form?.checkValidity()).toBe(true);
  });

  it("sends an approval with the reason the reviewer typed", async () => {
    actions.decideRefund.mockResolvedValue({ ok: true, data: undefined });
    render(<RefundCard refund={refund()} />);
    fireEvent.change(screen.getByLabelText(/why/i), { target: { value: "wallet underpaid; payer confirmed by phone" } });
    fireEvent.click(screen.getByRole("button", { name: /approve/i }));

    await waitFor(() => expect(actions.decideRefund).toHaveBeenCalledTimes(1));
    const form = actions.decideRefund.mock.calls[0]?.[1] as FormData;
    expect(form.get("refundId")).toBe(REFUND);
    expect(form.get("approve")).toBe("true");
    expect(form.get("note")).toBe("wallet underpaid; payer confirmed by phone");
  });

  it("sends a rejection that never carries approve=true", async () => {
    actions.decideRefund.mockResolvedValue({ ok: true, data: undefined });
    render(<RefundCard refund={refund()} />);
    fireEvent.change(screen.getByLabelText(/why/i), { target: { value: "buyer asked to keep it as credit" } });
    fireEvent.click(screen.getByRole("button", { name: /decline/i }));

    await waitFor(() => expect(actions.decideRefund).toHaveBeenCalledTimes(1));
    expect((actions.decideRefund.mock.calls[0]?.[1] as FormData).get("approve")).toBe("false");
  });

  it("reports what the server said when a decision is refused", async () => {
    actions.decideRefund.mockResolvedValue({ ok: false, message: "Refund is SUBMITTED; only a proposed refund can be decided" });
    render(<RefundCard refund={refund()} />);
    fireEvent.change(screen.getByLabelText(/why/i), { target: { value: "approve it" } });
    fireEvent.click(screen.getByRole("button", { name: /approve/i }));

    await waitFor(() => expect(screen.getByRole("alert").textContent).toMatch(/only a proposed refund/i));
  });
});

describe("a refund that is not waiting for a decision", () => {
  it("offers no decision at all once it has been paid back", () => {
    render(<RefundCard refund={refund({ status: "SUCCEEDED", decisionNote: "refunded in full" })} />);
    expect(screen.queryByRole("button", { name: /approve/i })).toBeNull();
    expect(screen.getByText(/paid back/i)).toBeTruthy();
    expect(screen.getByText(/refunded in full/i)).toBeTruthy();
  });

  it("explains a failure and offers a second attempt", () => {
    render(<RefundCard refund={refund({ status: "FAILED", failureReason: "wallet closed", decisionNote: "first attempt" })} />);
    expect(screen.getByText(/wallet closed/i)).toBeTruthy();
    expect(screen.getByRole("button", { name: /try again/i })).toBeTruthy();
    expect(screen.queryByRole("button", { name: /approve/i })).toBeNull();
  });

  it("sends a second attempt with its own reason", async () => {
    actions.reproposeRefund.mockResolvedValue({ ok: true, data: undefined });
    render(<RefundCard refund={refund({ status: "FAILED", failureReason: "wallet closed" })} />);
    fireEvent.change(screen.getByLabelText(/why/i), { target: { value: "payer gave a new number" } });
    fireEvent.click(screen.getByRole("button", { name: /try again/i }));

    await waitFor(() => expect(actions.reproposeRefund).toHaveBeenCalledTimes(1));
    expect((actions.reproposeRefund.mock.calls[0]?.[1] as FormData).get("note")).toBe("payer gave a new number");
    expect(actions.decideRefund).not.toHaveBeenCalled();
  });

  it("says plainly when the provider never confirmed, because the money is in neither place", () => {
    render(<RefundCard refund={refund({ status: "UNKNOWN", failureReason: "provider reported 29999 ZMW; needs finance review" })} />);
    expect(screen.getByText(/did not confirm/i)).toBeTruthy();
    expect(screen.getByText(/needs finance review/i)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /approve|try again/i })).toBeNull();
  });

  it("marks a repeat attempt", () => {
    render(<RefundCard refund={refund({ attempt: 2, status: "PROPOSED" })} />);
    expect(screen.getByText("Attempt 2")).toBeTruthy();
  });
});
