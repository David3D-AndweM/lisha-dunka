-- Provider-neutral payments: collections (checkout), webhook inbox, beneficiaries and payouts
-- (TDS §10.4, §12.1, BP-08, INV-09, EV-09).

create schema if not exists payments;

-- One checkout attempt. Our id is the reference sent to the provider, so a retry can never create a second charge.
create table payments.collections (
    id                  uuid primary key,
    account_id          uuid        not null,
    plan_code           text        not null,
    provider            text        not null,
    territory           char(2)     not null,
    currency            char(3)     not null,
    amount_minor        bigint      not null check (amount_minor > 0),
    payer_hash          text        not null,
    payer_hint          text        not null,
    status              text        not null check (status in ('INITIATED', 'PENDING', 'UNKNOWN', 'SUCCEEDED', 'FAILED', 'AMOUNT_MISMATCH')),
    failure_reason      text,
    provider_reference  text,
    idempotency_key     text        not null,
    request_hash        text        not null,
    created_at          timestamptz not null default now(),
    updated_at          timestamptz not null default now(),
    last_checked_at     timestamptz,
    constraint ux_collections_idempotency unique (account_id, idempotency_key)
);

create index ix_collections_unresolved on payments.collections (updated_at) where status in ('PENDING', 'UNKNOWN');

-- Verified, de-duplicated provider callbacks. An event id is processed at most once.
create table payments.webhook_inbox (
    provider      text        not null,
    event_id      text        not null,
    payload_hash  text        not null,
    received_at   timestamptz not null default now(),
    outcome       text        not null,
    primary key (provider, event_id)
);

create trigger webhook_inbox_append_only
    before update or delete on payments.webhook_inbox
    for each row execute function platform.forbid_mutation();

-- Where a payee is paid. The destination (e.g. a mobile-money number) is encrypted at rest; only a hint is shown.
create table payments.beneficiaries (
    id                     uuid primary key,
    party_id               uuid        not null,
    account_id             uuid        not null,
    provider               text        not null,
    currency               char(3)     not null,
    destination_ciphertext text        not null,
    destination_hash       text        not null,
    destination_hint       text        not null,
    status                 text        not null check (status in ('PENDING_VERIFICATION', 'VERIFIED', 'REJECTED', 'REVOKED')),
    verified_by            uuid,
    verification_ref       text,
    created_at             timestamptz not null default now(),
    decided_at             timestamptz,
    constraint ck_beneficiary_verifier_differs check (verified_by is null or verified_by <> account_id)
);

create unique index ux_beneficiary_active on payments.beneficiaries (party_id, currency) where status in ('PENDING_VERIFICATION', 'VERIFIED');

create table payments.payouts (
    id                  uuid primary key,
    party_id            uuid        not null,
    beneficiary_id      uuid        not null references payments.beneficiaries (id),
    requested_by        uuid        not null,
    provider            text        not null,
    currency            char(3)     not null,
    amount_minor        bigint      not null check (amount_minor > 0),
    status              text        not null check (status in ('REQUESTED', 'REVIEWED', 'SUBMITTING', 'SUBMITTED', 'UNKNOWN', 'SETTLED', 'FAILED', 'REJECTED')),
    reviewed_by         uuid,
    approved_by         uuid,
    failure_reason      text,
    provider_reference  text,
    transit_journal_id  uuid,
    settle_journal_id   uuid,
    reversal_journal_id uuid,
    idempotency_key     text        not null,
    created_at          timestamptz not null default now(),
    updated_at          timestamptz not null default now(),
    last_checked_at     timestamptz,
    constraint ux_payouts_idempotency unique (requested_by, idempotency_key),
    -- Separation of duties (TDS §21.3): payee, reviewer and approver are three different people.
    constraint ck_payout_reviewer check (reviewed_by is null or reviewed_by <> requested_by),
    constraint ck_payout_approver check (approved_by is null or (approved_by <> requested_by and approved_by <> reviewed_by))
);

create index ix_payouts_unresolved on payments.payouts (updated_at) where status in ('SUBMITTED', 'UNKNOWN');
create index ix_payouts_party on payments.payouts (party_id, currency, status);
