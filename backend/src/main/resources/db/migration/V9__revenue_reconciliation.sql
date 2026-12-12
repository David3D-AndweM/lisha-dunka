-- Revenue capture, settlement reconciliation and period close (TDS §10.2 step 1, §12.1, BP-05, BP-07).

create table monetization.plans (
    code          text primary key check (code ~ '^[A-Z0-9_]{2,40}$'),
    name          text        not null,
    territory     char(2)     not null,
    currency      char(3)     not null,
    price_minor   bigint      not null check (price_minor > 0),
    period_days   integer     not null check (period_days between 1 and 366),
    max_quality   text        not null check (max_quality in ('LOW', 'STANDARD', 'HIGH')),
    active        boolean     not null default true,
    created_by    uuid        not null,
    created_at    timestamptz not null default now()
);

-- Append-only money movements reported by a provider (or entered by finance for advertising).
-- Amounts are positive; the kind gives the direction.
create table monetization.revenue_entries (
    id                     uuid primary key,
    provider               text        not null check (provider ~ '^[a-z0-9_-]{2,40}$'),
    provider_reference     text        not null check (length(provider_reference) between 1 and 200),
    kind                   text        not null check (kind in ('CAPTURE', 'REFUND', 'CHARGEBACK')),
    source                 text        not null check (source in ('SUBSCRIPTION', 'ADVERTISING', 'OTHER')),
    original_entry_id      uuid        references monetization.revenue_entries (id),
    account_id             uuid,
    plan_code              text        references monetization.plans (code),
    territory              char(2)     not null,
    currency               char(3)     not null,
    gross_minor            bigint      not null check (gross_minor > 0),
    tax_minor              bigint      not null default 0 check (tax_minor >= 0 and tax_minor <= gross_minor),
    occurred_at            timestamptz not null,
    recorded_at            timestamptz not null default now(),
    journal_id             uuid        not null,
    constraint ux_revenue_provider_ref unique (provider, provider_reference, kind),
    constraint ck_reversal_has_original check ((kind = 'CAPTURE') = (original_entry_id is null))
);

create index ix_revenue_period on monetization.revenue_entries (territory, currency, occurred_at);

create trigger revenue_entries_append_only
    before update or delete on monetization.revenue_entries
    for each row execute function platform.forbid_mutation();

create table monetization.settlement_reports (
    id                uuid primary key,
    provider          text        not null,
    report_reference  text        not null,
    currency          char(3)     not null,
    settled_at        timestamptz not null,
    imported_by       uuid        not null,
    imported_at       timestamptz not null default now(),
    matched_count     integer     not null,
    exception_count   integer     not null,
    settled_net_minor bigint      not null,
    fees_minor        bigint      not null check (fees_minor >= 0),
    journal_id        uuid,
    constraint ux_settlement_report unique (provider, report_reference)
);

-- Outcome per report line. A revenue entry can be matched at most once.
create table monetization.settlement_lines (
    report_id           uuid        not null references monetization.settlement_reports (id),
    line_no             integer     not null,
    provider_reference  text        not null,
    kind                text        not null,
    amount_minor        bigint      not null,
    fee_minor           bigint      not null check (fee_minor >= 0),
    entry_id            uuid        references monetization.revenue_entries (id),
    outcome             text        not null check (outcome in ('MATCHED', 'AMOUNT_MISMATCH', 'UNKNOWN_REFERENCE', 'DUPLICATE')),
    primary key (report_id, line_no)
);

create unique index ux_settlement_entry_matched on monetization.settlement_lines (entry_id) where outcome = 'MATCHED';

create trigger settlement_lines_append_only
    before update or delete on monetization.settlement_lines
    for each row execute function platform.forbid_mutation();

-- Frozen revenue totals for one pool dimension. Royalty runs reference a close, never a typed number.
create table monetization.revenue_closes (
    id                 uuid primary key,
    territory          char(2)     not null,
    currency           char(3)     not null,
    period_start       date        not null,
    period_end         date        not null,
    version            integer     not null check (version > 0),
    gross_minor        bigint      not null,
    tax_minor          bigint      not null,
    refunds_minor      bigint      not null,
    chargebacks_minor  bigint      not null,
    fees_minor         bigint      not null,
    net_minor          bigint      not null check (net_minor >= 0),
    entry_count        integer     not null,
    checksum           text        not null,
    closed_by          uuid        not null,
    closed_at          timestamptz not null default now(),
    constraint ux_revenue_close_version unique (territory, currency, period_start, period_end, version),
    constraint ck_close_period check (period_end >= period_start),
    constraint ck_close_arithmetic check (net_minor = gross_minor - tax_minor - refunds_minor - chargebacks_minor - fees_minor)
);

create trigger revenue_closes_append_only
    before update or delete on monetization.revenue_closes
    for each row execute function platform.forbid_mutation();

-- Royalty runs now reference the revenue close they were funded from.
alter table royalty.calculation_runs add column revenue_close_id uuid references monetization.revenue_closes (id);
