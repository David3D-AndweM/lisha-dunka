-- Top 20 charts from qualified streams under a published, versioned methodology (TDS §11, BP-11).

-- Charts de-duplicate per listener, so qualification decisions carry the listener.
-- Flyway runs this file in one transaction, so ADD COLUMN's exclusive lock is held to the end. The table is empty
-- before launch; on a populated database do not run this as is: add the column, backfill in batches outside Flyway,
-- then add the NOT NULL in a later migration. lock_timeout stops this queuing behind (and stalling) live traffic.
set local lock_timeout = '5s';
alter table stream_integrity.qualification_decisions add column account_id uuid;
update stream_integrity.qualification_decisions d set account_id = s.account_id from playback.sessions s where s.id = d.session_id;
alter table stream_integrity.qualification_decisions alter column account_id set not null;

create table discovery.chart_methodologies (
    version            text primary key check (version ~ '^[A-Za-z0-9._-]{1,64}$'),
    window_days        integer     not null check (window_days between 1 and 90),
    min_listener_days  integer     not null check (min_listener_days >= 1),
    chart_size         integer     not null check (chart_size between 1 and 200),
    description        text        not null,
    approved_by        uuid        not null,
    approved_at        timestamptz not null default now()
);
create trigger chart_methodologies_append_only before update or delete on discovery.chart_methodologies
    for each row execute function platform.forbid_mutation();

create table discovery.charts (
    id                   uuid primary key,
    territory            char(2)     not null,
    period_start         date        not null,
    period_end           date        not null,
    methodology_version  text        not null references discovery.chart_methodologies (version),
    input_checksum       text        not null,
    generated_at         timestamptz not null default now(),
    constraint ux_chart unique (territory, period_start, period_end, methodology_version)
);
create trigger charts_append_only before update or delete on discovery.charts
    for each row execute function platform.forbid_mutation();

create table discovery.chart_entries (
    chart_id      uuid    not null references discovery.charts (id),
    rank          integer not null check (rank > 0),
    recording_id  uuid    not null,
    score         bigint  not null check (score > 0),
    primary key (chart_id, rank)
);
create trigger chart_entries_append_only before update or delete on discovery.chart_entries
    for each row execute function platform.forbid_mutation();
