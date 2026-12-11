-- Playback sessions, stream evidence and entitlements (TDS §9.2, §10.1, INV-04, INV-05, BP-03, BP-04).

create schema if not exists playback;
create schema if not exists stream_integrity;
create schema if not exists monetization;

create table monetization.entitlements (
    id           uuid primary key,
    account_id   uuid        not null,
    plan_code    text        not null,
    max_quality  text        not null check (max_quality in ('LOW', 'STANDARD', 'HIGH')),
    valid_from   timestamptz not null,
    valid_to     timestamptz not null,
    source_ref   text        not null unique, -- reconciled provider reference; never a raw client callback
    created_at   timestamptz not null default now(),
    constraint ck_entitlement_window check (valid_to > valid_from)
);

create index ix_entitlements_account on monetization.entitlements (account_id, valid_to);

create table playback.sessions (
    id                uuid primary key,
    account_id        uuid        not null,
    recording_id      uuid        not null,
    quality           text        not null check (quality in ('LOW', 'STANDARD', 'HIGH')),
    territory         char(2)     not null,
    duration_ms       integer     not null check (duration_ms > 0),
    device_id         text,
    idempotency_key   text        not null,
    request_hash      text        not null,
    created_at        timestamptz not null default now(),
    grant_expires_at  timestamptz not null,
    constraint ux_playback_sessions_idempotency unique (account_id, idempotency_key)
);

create index ix_playback_sessions_recording on playback.sessions (recording_id, created_at);

-- Versioned, approved qualification policies. No row => nothing can qualify (BP-04).
create table stream_integrity.qualification_policies (
    version          text primary key,
    min_played_ms    integer     not null check (min_played_ms > 0),
    clock_tolerance_ms integer   not null check (clock_tolerance_ms >= 0),
    effective_from   timestamptz not null,
    approved_by      text        not null,
    approved_at      timestamptz not null default now()
);

create trigger qualification_policies_append_only
    before update or delete on stream_integrity.qualification_policies
    for each row execute function platform.forbid_mutation();

create table stream_integrity.evidence (
    id            uuid primary key,
    session_id    uuid        not null,
    event_key     text        not null check (length(event_key) between 1 and 128),
    payload_hash  text        not null,
    kind          text        not null check (kind in ('START', 'PROGRESS', 'END')),
    position_ms   integer     not null check (position_ms >= 0),
    received_at   timestamptz not null default now(),
    constraint ux_evidence_session_key unique (session_id, event_key)
);

create index ix_evidence_session on stream_integrity.evidence (session_id, received_at);

create table stream_integrity.qualification_decisions (
    id              uuid primary key,
    session_id      uuid        not null,
    recording_id    uuid        not null,
    policy_version  text        not null references stream_integrity.qualification_policies (version),
    qualified       boolean     not null,
    reason          text        not null,
    decided_at      timestamptz not null default now(),
    constraint ux_decision_session_policy unique (session_id, policy_version)
);
