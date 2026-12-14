-- Transactional outbox (Spring Modulith event publication registry, v2 schema) and the search projection.

create table platform.event_publication (
    id                     uuid not null primary key,
    listener_id            text not null,
    event_type             text not null,
    serialized_event       text not null,
    publication_date       timestamptz not null,
    completion_date        timestamptz,
    status                 text,
    completion_attempts    int,
    last_resubmission_date timestamptz
);
create index event_publication_serialized_event_hash_idx on platform.event_publication using hash (serialized_event);
create index event_publication_by_completion_date_idx on platform.event_publication (completion_date);

create schema if not exists discovery;

-- A rebuildable projection of published catalogue content (TDS §6.4 invariant 8: losing it loses nothing).
-- 'simple' text search config: names in Bemba, Nyanja, Tonga, Lozi and English must not be stemmed as English.
create table discovery.search_documents (
    entity_type   text        not null check (entity_type in ('ARTIST', 'RELEASE', 'RECORDING')),
    entity_id     uuid        not null,
    release_id    uuid,
    artist_id     uuid        not null,
    title         text        not null,
    subtitle      text,
    territories   text[]      not null default '{}',
    artwork_path  text,
    document      tsvector    generated always as (
                      setweight(to_tsvector('simple', coalesce(title, '')), 'A') ||
                      setweight(to_tsvector('simple', coalesce(subtitle, '')), 'B')) stored,
    updated_at    timestamptz not null default now(),
    primary key (entity_type, entity_id)
);

create index ix_search_documents_tsv on discovery.search_documents using gin (document);
create index ix_search_documents_release on discovery.search_documents (release_id);
