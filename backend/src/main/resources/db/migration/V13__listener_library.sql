-- Listener library: likes, follows and playlists (TDS §6.2 listener library family).

create schema if not exists library;

create table library.likes (
    account_id    uuid        not null,
    recording_id  uuid        not null,
    created_at    timestamptz not null default now(),
    primary key (account_id, recording_id)
);
create index ix_likes_recording on library.likes (recording_id);

create table library.follows (
    account_id  uuid        not null,
    artist_id   uuid        not null,
    created_at  timestamptz not null default now(),
    primary key (account_id, artist_id)
);
create index ix_follows_artist on library.follows (artist_id);

create table library.playlists (
    id          uuid primary key,
    owner_id    uuid        not null,
    name        text        not null check (length(trim(name)) between 1 and 100),
    visibility  text        not null check (visibility in ('PRIVATE', 'PUBLIC')),
    item_count  integer     not null default 0 check (item_count between 0 and 10000),
    version     integer     not null default 0,
    created_at  timestamptz not null default now(),
    updated_at  timestamptz not null default now()
);
create index ix_playlists_owner on library.playlists (owner_id);

-- Positions are dense (0..n-1) and unique, so ordering is deterministic.
create table library.playlist_items (
    playlist_id   uuid        not null references library.playlists (id) on delete cascade,
    position      integer     not null check (position >= 0),
    recording_id  uuid        not null,
    added_at      timestamptz not null default now(),
    primary key (playlist_id, position) deferrable initially deferred
);
