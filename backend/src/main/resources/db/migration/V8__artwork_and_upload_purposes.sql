-- Release artwork through the same quarantine pipeline as audio, plus abandoned-upload expiry (TDS §9.1).

-- Upload sessions and jobs now serve two purposes.
alter table media.upload_sessions
    add column purpose text not null default 'RECORDING_AUDIO' check (purpose in ('RECORDING_AUDIO', 'RELEASE_ARTWORK')),
    add column release_id uuid,
    alter column recording_id drop not null,
    add constraint ck_upload_target check (
        (purpose = 'RECORDING_AUDIO' and recording_id is not null and release_id is null) or
        (purpose = 'RELEASE_ARTWORK' and release_id is not null and recording_id is null));

create index ix_upload_sessions_abandoned on media.upload_sessions (expires_at) where status = 'AWAITING_UPLOAD';

create table media.artwork (
    id                uuid primary key,
    release_id        uuid        not null,
    upload_session_id uuid        not null unique references media.upload_sessions (id),
    source_key        text        not null,
    sha256            text        not null,
    size_bytes        bigint      not null check (size_bytes > 0),
    status            text        not null check (status in ('QUARANTINED', 'VALIDATED', 'REJECTED')),
    rejection_reason  text,
    width             integer,
    height            integer,
    base_path         text,
    created_at        timestamptz not null default now(),
    decided_at        timestamptz
);

create index ix_artwork_release on media.artwork (release_id, created_at desc);

alter table media.processing_jobs
    alter column asset_id drop not null,
    add column artwork_id uuid unique references media.artwork (id),
    add constraint ck_job_target check ((asset_id is null) <> (artwork_id is null));

-- Catalogue keeps the outcome media reports, so publication gates need no dependency on the media module.
alter table catalogue.releases
    add column artwork_status text not null default 'MISSING' check (artwork_status in ('MISSING', 'PENDING', 'VALIDATED', 'FAILED')),
    add column artwork_path text;
