-- Tax rates with effective dates (ADR 0003). Rates are basis points (1600 = 16%). Changes are prospective: a new row
-- with a later effective_from; rows are never edited, so any past calculation can be reproduced.

create table finance.tax_rates (
    code            text        not null check (code in ('VAT', 'WHT_RESIDENT', 'WHT_NON_RESIDENT')),
    rate_bps        integer     not null check (rate_bps between 0 and 10000),
    effective_from  timestamptz not null,
    set_by          uuid,
    reason          text        not null check (length(trim(reason)) > 0),
    created_at      timestamptz not null default now(),
    primary key (code, effective_from)
);

create trigger tax_rates_append_only
    before update or delete on finance.tax_rates
    for each row execute function platform.forbid_mutation();

-- Owner decision 2026-12-15 (ADR 0003); figures from PwC Zambia tax summaries, pending tax-adviser confirmation.
insert into finance.tax_rates (code, rate_bps, effective_from, reason) values
    ('VAT',              1600, '2026-01-01T00:00:00Z', 'ADR 0003: standard VAT, prices VAT-inclusive'),
    ('WHT_RESIDENT',     1500, '2026-01-01T00:00:00Z', 'ADR 0003: withholding on payouts to residents'),
    ('WHT_NON_RESIDENT', 2000, '2026-01-01T00:00:00Z', 'ADR 0003: withholding on payouts to non-residents');
