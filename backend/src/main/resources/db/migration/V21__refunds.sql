-- Refunds and review (ADR 0003, BP-10). The system proposes a refund with its amount and note; a finance user
-- decides; an approved refund is paid back through the provider that took the payment.

set local lock_timeout = '5s';

-- The payer's number is kept, encrypted like payout destinations, only so that a refund can be paid back to it.
alter table payments.collections add column payer_ciphertext text;
-- What the provider actually collected (may differ from amount_minor on a mismatch).
alter table payments.collections add column collected_minor bigint check (collected_minor is null or collected_minor >= 0);
alter table payments.collections add column collected_currency char(3);

create table payments.refunds (
    id                   uuid primary key,
    collection_id        uuid        not null references payments.collections (id),
    attempt              integer     not null default 1 check (attempt >= 1),
    provider             text        not null,
    currency             char(3)     not null,
    amount_minor         bigint      not null check (amount_minor > 0),
    reason               text        not null check (reason in ('UNDERPAYMENT', 'OVERPAYMENT_EXCESS', 'LATE_NO_STOCK')),
    -- Shown to the payer by the provider where it supports a message.
    note                 text        not null check (length(trim(note)) between 1 and 160),
    status               text        not null check (status in ('PROPOSED', 'REJECTED', 'SUBMITTING', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    decided_by           uuid,
    decision_note        text,
    decided_at           timestamptz,
    transit_journal_id   uuid,
    settle_journal_id    uuid,
    reversal_journal_id  uuid,
    provider_reference   text,
    failure_reason       text,
    created_at           timestamptz not null default now(),
    updated_at           timestamptz not null default now(),
    last_checked_at      timestamptz,
    constraint ux_refunds_attempt unique (collection_id, reason, attempt),
    constraint ck_refund_decision check (status in ('PROPOSED') or (decided_by is not null and decision_note is not null))
);

-- The finance queue: proposed refunds oldest first.
create index ix_refunds_queue on payments.refunds (status, created_at);
-- The reconciler sweeps unresolved refunds every minute, as it does collections and payouts.
create index ix_refunds_unresolved on payments.refunds (updated_at) where status in ('SUBMITTING', 'SUBMITTED', 'UNKNOWN');

-- Widening the status set. Added NOT VALID so the ALTER does not scan ticketing.orders under ACCESS EXCLUSIVE;
-- V22 validates it (SHARE UPDATE EXCLUSIVE, which does not block reads or writes). Nothing in this file scans a table.
alter table ticketing.orders drop constraint orders_status_check;
alter table ticketing.orders add constraint ck_orders_status check (status in (
    'PAYMENT_PENDING', 'PAID', 'PAYMENT_FAILED', 'REFUND_PENDING', 'REFUNDED',
    -- Earlier review states, kept so historical rows stay valid; new code no longer produces them.
    'LATE_PAYMENT_REVIEW', 'AMOUNT_REVIEW')) not valid;
