-- Media ingestion and processing (TDS §9.1, EV-03): private quarantine upload, validation, malware scan,
-- isolated transcoding, immutable renditions.

create schema if not exists media;

create table media.upload_sessions (
    id                     uuid primary key,
    recording_id           uuid        not null,
    account_id             uuid        not null,
    object_key             text        not null unique,
    declared_content_type  text        not null,
    declared_size_bytes    bigint      not null check (declared_size_bytes > 0),
    declared_sha256        text        not null check (declared_sha256 ~ '^[0-9a-f]{64}$'),
    status                 text        not null check (status in ('AWAITING_UPLOAD', 'UPLOADED', 'EXPIRED')),
    expires_at             timestamptz not null,
    created_at             timestamptz not null default now(),
    completed_at           timestamptz
);

create index ix_upload_sessions_recording on media.upload_sessions (recording_id);

create table media.assets (
    id                uuid primary key,
    recording_id      uuid        not null,
    upload_session_id uuid        not null unique references media.upload_sessions (id),
    source_key        text        not null,
    master_key        text,
    sha256            text        not null,
    size_bytes        bigint      not null check (size_bytes > 0),
    status            text        not null check (status in ('QUARANTINED', 'VALIDATED', 'REJECTED')),
    rejection_reason  text,
    duration_ms       integer     check (duration_ms > 0),
    source_codec      text,
    sample_rate_hz    integer,
    channels          integer,
    integrated_lufs   numeric(6, 2),
    created_at        timestamptz not null default now(),
    decided_at        timestamptz
);

create index ix_assets_recording on media.assets (recording_id, created_at desc);

-- At most one validated asset per recording is "current"; older ones are retained for audit.
create table media.current_assets (
    recording_id  uuid primary key,
    asset_id      uuid        not null references media.assets (id),
    updated_at    timestamptz not null default now()
);

create table media.processing_jobs (
    id            uuid primary key,
    asset_id      uuid        not null unique references media.assets (id),
    status        text        not null check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    attempts      integer     not null default 0,
    max_attempts  integer     not null check (max_attempts between 1 and 20),
    available_at  timestamptz not null default now(),
    locked_by     text,
    locked_until  timestamptz,
    last_error    text,
    created_at    timestamptz not null default now(),
    updated_at    timestamptz not null default now()
);

create index ix_jobs_claimable on media.processing_jobs (available_at) where status in ('QUEUED', 'RUNNING');

-- Renditions are immutable outputs keyed by asset; a new upload produces a new asset and new renditions.
create table media.renditions (
    id              uuid primary key,
    asset_id        uuid        not null references media.assets (id),
    quality         text        not null check (quality in ('LOW', 'STANDARD', 'HIGH')),
    codec           text        not null,
    bitrate_kbps    integer     not null check (bitrate_kbps > 0),
    base_path       text        not null,
    segment_count   integer     not null check (segment_count > 0),
    total_bytes     bigint      not null check (total_bytes > 0),
    manifest_sha256 text        not null,
    tool_version    text        not null,
    parameters      text        not null,
    created_at      timestamptz not null default now(),
    constraint ux_renditions_asset_quality unique (asset_id, quality)
);

create trigger renditions_append_only
    before update or delete on media.renditions
    for each row execute function platform.forbid_mutation();
