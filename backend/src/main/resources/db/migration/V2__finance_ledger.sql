-- Immutable double-entry ledger (TDS §10.3, INV-08, EV-08).
-- Integrity is enforced by the database so that no application path or admin session can bypass it.

create schema if not exists finance;

create table finance.ledger_accounts (
    id             uuid primary key,
    code           text        not null unique,
    name           text        not null,
    account_type   text        not null check (account_type in ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    currency       char(3)     not null check (currency ~ '^[A-Z]{3}$'),
    created_at     timestamptz not null default now(),
    -- Target of the composite FK below: a line's currency must equal its account's currency.
    constraint ux_ledger_accounts_id_currency unique (id, currency)
);

create table finance.journal_transactions (
    id                       uuid primary key,
    business_reference       text        not null,
    idempotency_key          text        not null unique,
    request_hash             text        not null,
    description              text        not null,
    actor                    text        not null,
    reverses_transaction_id  uuid        unique references finance.journal_transactions (id),
    posted_at                timestamptz not null default now()
);

create table finance.journal_lines (
    id              bigint generated always as identity primary key,
    transaction_id  uuid    not null references finance.journal_transactions (id),
    account_id      uuid    not null,
    currency        char(3) not null,
    side            char(1) not null check (side in ('D', 'C')),
    amount_minor    bigint  not null check (amount_minor > 0),
    constraint fk_journal_lines_account_currency
        foreign key (account_id, currency) references finance.ledger_accounts (id, currency)
);

create index ix_journal_lines_transaction on finance.journal_lines (transaction_id);
create index ix_journal_lines_account on finance.journal_lines (account_id);

-- Posted history is immutable: corrections are compensating transactions.
create trigger journal_transactions_append_only
    before update or delete on finance.journal_transactions
    for each row execute function platform.forbid_mutation();
create trigger journal_transactions_no_truncate
    before truncate on finance.journal_transactions
    for each statement execute function platform.forbid_mutation();
create trigger journal_lines_append_only
    before update or delete on finance.journal_lines
    for each row execute function platform.forbid_mutation();
create trigger journal_lines_no_truncate
    before truncate on finance.journal_lines
    for each statement execute function platform.forbid_mutation();

-- Lines may only be written in the same database transaction that created their header.
-- Without this, a balanced pair could later be appended to an already-posted journal.
create or replace function finance.lines_only_with_new_header() returns trigger
language plpgsql as $$
begin
    if not exists (
        select 1 from finance.journal_transactions
         where id = new.transaction_id and xmin = pg_current_xact_id()::xid
    ) then
        raise exception 'journal % is already posted; lines cannot be appended', new.transaction_id
            using errcode = '42501';
    end if;
    return new;
end;
$$;

create trigger journal_lines_same_transaction
    before insert on finance.journal_lines
    for each row execute function finance.lines_only_with_new_header();

-- Balance check runs at COMMIT (deferred) so lines can be inserted one by one inside the transaction.
create or replace function finance.assert_journal_balanced(p_transaction_id uuid) returns void
language plpgsql as $$
declare
    line_count integer;
    unbalanced record;
begin
    select count(*) into line_count from finance.journal_lines where transaction_id = p_transaction_id;
    if line_count < 2 then
        raise exception 'journal % must have at least two lines (has %)', p_transaction_id, line_count
            using errcode = '23514';
    end if;

    select currency, sum(case when side = 'D' then amount_minor else -amount_minor end) as net
      into unbalanced
      from finance.journal_lines
     where transaction_id = p_transaction_id
     group by currency
    having sum(case when side = 'D' then amount_minor else -amount_minor end) <> 0
     limit 1;

    if found then
        raise exception 'journal % is unbalanced in % by %', p_transaction_id, unbalanced.currency, unbalanced.net
            using errcode = '23514';
    end if;
end;
$$;

create or replace function finance.check_line_transaction_balanced() returns trigger
language plpgsql as $$
begin
    perform finance.assert_journal_balanced(new.transaction_id);
    return null;
end;
$$;

create or replace function finance.check_header_transaction_balanced() returns trigger
language plpgsql as $$
begin
    perform finance.assert_journal_balanced(new.id);
    return null;
end;
$$;

create constraint trigger journal_lines_balanced
    after insert on finance.journal_lines
    deferrable initially deferred
    for each row execute function finance.check_line_transaction_balanced();

-- Catches a header committed with no lines at all.
create constraint trigger journal_transactions_have_lines
    after insert on finance.journal_transactions
    deferrable initially deferred
    for each row execute function finance.check_header_transaction_balanced();
