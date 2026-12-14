-- Ticket orders (TDS §12.2, BP-10, EV-10): a reservation becomes tickets only through a confirmed payment.
-- The order and its payment collection share one id, which is also the reference sent to the provider.

set local lock_timeout = '5s';

-- A collection now pays for either a subscription plan or a ticket order. Subscriptions keep their plan and territory
-- (revenue is booked against them); a ticket order has neither, and its money is not booked as platform revenue until
-- the ticket settlement model (TDS D-09) is decided.
-- Each ALTER here takes ACCESS EXCLUSIVE until commit, so nothing in this file may scan the table: the new
-- constraints are added NOT VALID (checked for new and updated rows at once) and validated in V18, which needs only
-- SHARE UPDATE EXCLUSIVE and lets webhooks and the reconciler keep writing. A constant default is metadata-only.
alter table payments.collections
    add column purpose text not null default 'SUBSCRIPTION',
    alter column plan_code drop not null,
    alter column territory drop not null;
alter table payments.collections alter column purpose drop default;
alter table payments.collections
    add constraint ck_collection_purpose check (purpose in ('SUBSCRIPTION', 'TICKET_ORDER')) not valid,
    add constraint ck_collection_purpose_shape check (
        (purpose = 'SUBSCRIPTION' and plan_code is not null and territory is not null)
        or (purpose = 'TICKET_ORDER' and plan_code is null and territory is null)
    ) not valid;

create table ticketing.orders (
    id               uuid primary key,  -- equals payments.collections.id when payment is due
    reservation_id   uuid        not null references ticketing.reservations (id),
    account_id       uuid        not null,
    amount_minor     bigint      not null check (amount_minor >= 0),
    currency         char(3)     not null check (currency ~ '^[A-Z]{3}$'),
    status           text        not null check (status in ('PAYMENT_PENDING', 'PAID', 'PAYMENT_FAILED', 'LATE_PAYMENT_REVIEW', 'AMOUNT_REVIEW')),
    failure_reason   text,
    idempotency_key  text        not null,
    request_hash     text        not null,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now(),
    -- One order per reservation: a failed payment releases the stock, so a buyer starts again with a new reservation.
    constraint ux_orders_reservation unique (reservation_id),
    constraint ux_orders_idempotency unique (account_id, idempotency_key)
);

-- Finance's queue of paid orders that issued no tickets (late payment, amount mismatch).
create index ix_orders_review on ticketing.orders (updated_at) where status in ('LATE_PAYMENT_REVIEW', 'AMOUNT_REVIEW');
