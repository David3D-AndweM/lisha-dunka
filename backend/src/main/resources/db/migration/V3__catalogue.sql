-- Artists, releases and recordings with an auditable publication state machine (TDS §9.1, INV-02).

create schema if not exists catalogue;

create table catalogue.artists (
    id          uuid primary key,
    name        text        not null check (length(trim(name)) between 1 and 200),
    created_by  uuid        not null,
    created_at  timestamptz not null default now()
);

create table catalogue.releases (
    id              uuid primary key,
    artist_id       uuid        not null references catalogue.artists (id),
    title           text        not null check (length(trim(title)) between 1 and 300),
    release_type    text        not null check (release_type in ('SINGLE', 'EP', 'ALBUM')),
    status          text        not null check (status in ('DRAFT', 'IN_REVIEW', 'REJECTED', 'PUBLISHED', 'TAKEN_DOWN')),
    rights_status   text        not null default 'PENDING' check (rights_status in ('PENDING', 'APPROVED', 'DISPUTED')),
    territories     text[]      not null default '{}',
    available_from  timestamptz,
    available_to    timestamptz,
    created_at      timestamptz not null default now(),
    updated_at      timestamptz not null default now(),
    constraint ck_release_window check (available_to is null or available_from is null or available_to > available_from)
);

create index ix_releases_artist on catalogue.releases (artist_id);

create table catalogue.recordings (
    id            uuid primary key,
    release_id    uuid        not null references catalogue.releases (id),
    track_number  integer     not null check (track_number between 1 and 500),
    title         text        not null check (length(trim(title)) between 1 and 300),
    -- ISRC is optional until validated, unique when present, never fabricated (TDS §6.2).
    isrc          text        unique check (isrc ~ '^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$'),
    duration_ms   integer     check (duration_ms > 0),
    media_status  text        not null default 'PENDING' check (media_status in ('PENDING', 'VALIDATED', 'FAILED')),
    created_at    timestamptz not null default now(),
    constraint ux_recordings_track unique (release_id, track_number)
);

create table catalogue.release_status_history (
    id           bigint generated always as identity primary key,
    release_id   uuid        not null references catalogue.releases (id),
    from_status  text,
    to_status    text        not null,
    actor_id     uuid        not null,
    reason       text,
    occurred_at  timestamptz not null default now()
);

create trigger release_status_history_append_only
    before update or delete on catalogue.release_status_history
    for each row execute function platform.forbid_mutation();
