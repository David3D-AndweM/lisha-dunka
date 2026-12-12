-- Rights module (TDS §6.2 rights family, BP-02, INV-03) and persisted royalty runs (§10.2, INV-06, INV-07, BP-05..07).

create schema if not exists rights;
create schema if not exists royalty;

-- ---------------------------------------------------------------------------------------------------------------
-- Rights
-- ---------------------------------------------------------------------------------------------------------------

-- A payee. May be a platform account, or an off-platform party (e.g. a producer) linked to an account later.
create table rights.parties (
    id            uuid primary key,
    display_name  text        not null check (length(trim(display_name)) between 1 and 200),
    account_id    uuid,
    created_by    uuid        not null,
    created_at    timestamptz not null default now()
);

create index ix_parties_account on rights.parties (account_id) where account_id is not null;

-- A versioned rights statement for one recording. Content is immutable once written; only review status moves.
create table rights.snapshots (
    id              uuid primary key,
    recording_id    uuid        not null,
    version         integer     not null check (version > 0),
    status          text        not null check (status in ('PENDING', 'APPROVED', 'DISPUTED', 'SUPERSEDED')),
    territories     text[]      not null check (cardinality(territories) > 0),
    effective_from  date        not null,
    effective_to    date,
    evidence_ref    text        not null check (length(trim(evidence_ref)) between 1 and 500),
    proposed_by     uuid        not null,
    proposed_at     timestamptz not null default now(),
    reviewed_by     uuid,
    reviewed_at     timestamptz,
    review_reason   text,
    constraint ux_snapshots_recording_version unique (recording_id, version),
    constraint ck_snapshot_window check (effective_to is null or effective_to >= effective_from)
);

create index ix_snapshots_recording on rights.snapshots (recording_id, status);

create table rights.splits (
    snapshot_id   uuid    not null references rights.snapshots (id),
    party_id      uuid    not null references rights.parties (id),
    basis_points  integer not null check (basis_points between 1 and 10000),
    primary key (snapshot_id, party_id)
);

-- Splits never change after insert; a correction is a new snapshot version.
create trigger splits_append_only
    before update or delete on rights.splits
    for each row execute function platform.forbid_mutation();

-- Snapshot content is immutable; only the review columns may change.
create or replace function rights.guard_snapshot_update() returns trigger
language plpgsql as $$
begin
    if (to_jsonb(old) - array['status', 'reviewed_by', 'reviewed_at', 'review_reason'])
       is distinct from (to_jsonb(new) - array['status', 'reviewed_by', 'reviewed_at', 'review_reason']) then
        raise exception 'rights snapshot % content is immutable; propose a new version', old.id using errcode = '42501';
    end if;
    return new;
end;
$$;

create trigger snapshots_content_immutable
    before update on rights.snapshots
    for each row execute function rights.guard_snapshot_update();

create trigger snapshots_no_delete
    before delete on rights.snapshots
    for each row execute function platform.forbid_mutation();

-- ---------------------------------------------------------------------------------------------------------------
-- Stream integrity: decisions carry the pool dimensions needed for royalty aggregation, so royalty never
-- reads the playback schema.
-- ---------------------------------------------------------------------------------------------------------------

alter table stream_integrity.qualification_decisions
    add column territory char(2),
    add column session_started_at timestamptz;

update stream_integrity.qualification_decisions d
   set territory = s.territory, session_started_at = s.created_at
  from playback.sessions s
 where s.id = d.session_id;

alter table stream_integrity.qualification_decisions
    alter column territory set not null,
    alter column session_started_at set not null;

create index ix_decisions_pool on stream_integrity.qualification_decisions (territory, session_started_at) where qualified;

-- ---------------------------------------------------------------------------------------------------------------
-- Royalty
-- ---------------------------------------------------------------------------------------------------------------

-- Approved allocation policies. The rate is a finance/legal decision (D-03); rows are append-only.
create table royalty.policies (
    version          text primary key,
    allocation_rate  numeric(9, 8) not null check (allocation_rate >= 0 and allocation_rate <= 1),
    approved_by      uuid        not null,
    approved_at      timestamptz not null default now()
);

create trigger royalty_policies_append_only
    before update or delete on royalty.policies
    for each row execute function platform.forbid_mutation();

create table royalty.calculation_runs (
    id                  uuid primary key,
    pool_id             text        not null,
    territory           char(2)     not null,
    currency            char(3)     not null,
    period_start        date        not null,
    period_end          date        not null,
    policy_version      text        not null references royalty.policies (version),
    net_revenue_minor   bigint      not null check (net_revenue_minor >= 0),
    revenue_reference   text        not null check (length(trim(revenue_reference)) between 1 and 200),
    pool_minor          bigint      not null check (pool_minor >= 0),
    residual_minor      bigint      not null check (residual_minor >= 0),
    checksum            text        not null,
    status              text        not null check (status in ('CALCULATED', 'REJECTED', 'FINALIZED', 'SUPERSEDED')),
    supersedes_run_id   uuid        references royalty.calculation_runs (id),
    calculated_by       uuid        not null,
    calculated_at       timestamptz not null default now(),
    decided_by          uuid,
    decided_at          timestamptz,
    decision_reason     text,
    journal_id          uuid,
    reversal_journal_id uuid,
    constraint ck_run_period check (period_end >= period_start),
    -- Dual control (TDS §21.3): the calculator can never be the approver.
    constraint ck_run_dual_control check (decided_by is null or decided_by <> calculated_by)
);

-- At most one pending and one finalized run per pool at any time.
create unique index ux_runs_pool_pending on royalty.calculation_runs (pool_id) where status = 'CALCULATED';
create unique index ux_runs_pool_finalized on royalty.calculation_runs (pool_id) where status = 'FINALIZED';

-- Run inputs and outputs are frozen at calculation time (INV-06).
create table royalty.run_usages (
    run_id        uuid   not null references royalty.calculation_runs (id),
    recording_id  uuid   not null,
    streams       bigint not null check (streams >= 0),
    primary key (run_id, recording_id)
);

create table royalty.run_rights (
    run_id          uuid    not null references royalty.calculation_runs (id),
    recording_id    uuid    not null,
    version         text    not null,
    status          text    not null,
    territories     text[]  not null,
    effective_from  date    not null,
    effective_to    date,
    splits          jsonb   not null,
    primary key (run_id, recording_id, version)
);

create table royalty.run_payables (
    run_id          uuid   not null references royalty.calculation_runs (id),
    party_id        uuid   not null,
    recording_id    uuid   not null,
    rights_version  text   not null,
    amount_minor    bigint not null check (amount_minor >= 0),
    primary key (run_id, party_id, recording_id)
);

create table royalty.run_holds (
    run_id        uuid   not null references royalty.calculation_runs (id),
    recording_id  uuid   not null,
    reason        text   not null,
    amount_minor  bigint not null check (amount_minor >= 0),
    primary key (run_id, recording_id)
);

create trigger run_usages_append_only before update or delete on royalty.run_usages
    for each row execute function platform.forbid_mutation();
create trigger run_rights_append_only before update or delete on royalty.run_rights
    for each row execute function platform.forbid_mutation();
create trigger run_payables_append_only before update or delete on royalty.run_payables
    for each row execute function platform.forbid_mutation();
create trigger run_holds_append_only before update or delete on royalty.run_holds
    for each row execute function platform.forbid_mutation();

-- A run's calculated content is immutable; only its lifecycle columns move, and only forward.
create or replace function royalty.guard_run_update() returns trigger
language plpgsql as $$
declare
    lifecycle text[] := array['status', 'decided_by', 'decided_at', 'decision_reason', 'journal_id', 'reversal_journal_id'];
begin
    if (to_jsonb(old) - lifecycle) is distinct from (to_jsonb(new) - lifecycle) then
        raise exception 'royalty run % calculated content is immutable', old.id using errcode = '42501';
    end if;
    if not ((old.status = 'CALCULATED' and new.status in ('REJECTED', 'FINALIZED'))
         or (old.status = 'FINALIZED' and new.status = 'SUPERSEDED')) then
        raise exception 'royalty run % cannot move from % to %', old.id, old.status, new.status using errcode = '42501';
    end if;
    return new;
end;
$$;

create trigger calculation_runs_guard
    before update on royalty.calculation_runs
    for each row execute function royalty.guard_run_update();

create trigger calculation_runs_no_delete
    before delete on royalty.calculation_runs
    for each row execute function platform.forbid_mutation();
