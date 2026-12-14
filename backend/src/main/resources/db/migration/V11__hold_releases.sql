-- Release of royalties held for unresolved rights, once rights are resolved (BP-02, BP-06, EV-07).

create table royalty.hold_releases (
    id              uuid primary key,
    run_id          uuid        not null references royalty.calculation_runs (id),
    recording_id    uuid        not null,
    amount_minor    bigint      not null check (amount_minor > 0),
    rights_version  text        not null,
    status          text        not null check (status in ('PROPOSED', 'APPROVED', 'REJECTED', 'REVERSED')),
    proposed_by     uuid        not null,
    proposed_at     timestamptz not null default now(),
    decided_by      uuid,
    decided_at      timestamptz,
    decision_reason text,
    journal_id      uuid,
    reversal_journal_id uuid,
    constraint fk_release_hold foreign key (run_id, recording_id) references royalty.run_holds (run_id, recording_id),
    constraint ck_release_dual_control check (decided_by is null or decided_by <> proposed_by)
);

-- A hold can have at most one live (proposed or approved) release.
create unique index ux_hold_release_live on royalty.hold_releases (run_id, recording_id) where status in ('PROPOSED', 'APPROVED');

create table royalty.hold_release_lines (
    release_id    uuid   not null references royalty.hold_releases (id),
    party_id      uuid   not null,
    amount_minor  bigint not null check (amount_minor >= 0),
    primary key (release_id, party_id)
);

create trigger hold_release_lines_append_only
    before update or delete on royalty.hold_release_lines
    for each row execute function platform.forbid_mutation();
