-- Hardening from the independent database and security reviews (2026-12-13).

-- At most one approved rights statement per recording, whatever the services do (RightsService.decide also
-- serializes decisions per recording).
create unique index ux_snapshot_one_approved on rights.snapshots (recording_id) where status = 'APPROVED';

-- Hold releases: a decided release must record who decided and, if money moved, the journal. The existing
-- ck_release_dual_control (decided_by <> proposed_by) passes when decided_by is null; this closes that gap.
alter table royalty.hold_releases add constraint ck_release_state check (
       (status = 'PROPOSED' and decided_by is null and decided_at is null and journal_id is null)
    or (status = 'REJECTED' and decided_at is not null and journal_id is null
        -- a person's rejection names them; only a correction (HoldReleaseService.withdrawForSupersededRun) has no decider
        and (decided_by is not null or decision_reason = 'run superseded'))
    or (status = 'APPROVED' and decided_by is not null and decided_at is not null and journal_id is not null and reversal_journal_id is null)
    or (status = 'REVERSED' and decided_by is not null and journal_id is not null and reversal_journal_id is not null)
);

-- What a release pays, under which rights and on whose proposal is fixed once proposed. Only the decision moves,
-- along PROPOSED -> APPROVED | REJECTED and APPROVED -> REVERSED (REJECTED and REVERSED are final), and a recorded
-- decision (who, when, why, which journals) is never rewritten. ck_release_state checks each row's shape; this
-- checks the path that led to it.
create function royalty.guard_hold_release_update() returns trigger language plpgsql as $$
begin
    if (new.id, new.run_id, new.recording_id, new.amount_minor, new.rights_version, new.proposed_by, new.proposed_at)
       is distinct from (old.id, old.run_id, old.recording_id, old.amount_minor, old.rights_version, old.proposed_by, old.proposed_at) then
        raise exception 'hold release % proposal is immutable; reject it and propose again', old.id using errcode = '42501';
    end if;
    if old.status in ('REJECTED', 'REVERSED') and row(new.*) is distinct from row(old.*) then
        raise exception 'hold release % is % and final', old.id, old.status using errcode = '42501';
    end if;
    if new.status is distinct from old.status and not (
           (old.status = 'PROPOSED' and new.status in ('APPROVED', 'REJECTED'))
        or (old.status = 'APPROVED' and new.status = 'REVERSED')) then
        raise exception 'hold release % cannot move from % to %', old.id, old.status, new.status using errcode = '42501';
    end if;
    if (old.decided_by is not null and new.decided_by is distinct from old.decided_by)
       or (old.decided_at is not null and new.decided_at is distinct from old.decided_at)
       or (old.decision_reason is not null and new.decision_reason is distinct from old.decision_reason)
       or (old.journal_id is not null and new.journal_id is distinct from old.journal_id)
       or (old.reversal_journal_id is not null and new.reversal_journal_id is distinct from old.reversal_journal_id) then
        raise exception 'hold release % decision is already recorded', old.id using errcode = '42501';
    end if;
    return new;
end $$;
create trigger hold_releases_guard before update on royalty.hold_releases
    for each row execute function royalty.guard_hold_release_update();
create trigger hold_releases_no_delete before delete on royalty.hold_releases
    for each row execute function platform.forbid_mutation();

-- Indexes for queries added with the artist portal, library and hold releases.
-- Serves the latest-review-note lookup (newest first) and lookups by release.
create index ix_release_history_release on catalogue.release_status_history (release_id, id desc);
create index ix_hold_release_lines_party on royalty.hold_release_lines (party_id) include (release_id);
create index ix_run_payables_party on royalty.run_payables (party_id);
create index ix_search_documents_artist on discovery.search_documents (artist_id, entity_type);
-- Liked songs page on (created_at, recording_id) newest first.
create index ix_likes_account_created on library.likes (account_id, created_at desc, recording_id desc);
