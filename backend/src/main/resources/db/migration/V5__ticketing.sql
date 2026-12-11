-- Events, inventory, reservations, tickets and check-in (TDS §12.2, INV-10, EV-10).

create schema if not exists ticketing;

create table ticketing.organizers (
    id          uuid primary key,
    name        text        not null check (length(trim(name)) between 1 and 200),
    created_by  uuid        not null,
    created_at  timestamptz not null default now()
);

create table ticketing.events (
    id            uuid primary key,
    organizer_id  uuid        not null references ticketing.organizers (id),
    title         text        not null check (length(trim(title)) between 1 and 300),
    venue         text        not null check (length(trim(venue)) between 1 and 300),
    starts_at     timestamptz not null,
    status        text        not null check (status in ('DRAFT', 'ON_SALE', 'CANCELLED')),
    created_at    timestamptz not null default now()
);

create table ticketing.ticket_types (
    id             uuid primary key,
    event_id       uuid    not null references ticketing.events (id),
    name           text    not null check (length(trim(name)) between 1 and 100),
    price_minor    bigint  not null check (price_minor >= 0),
    currency       char(3) not null check (currency ~ '^[A-Z]{3}$'),
    capacity       integer not null check (capacity > 0),
    available      integer not null,
    max_per_order  integer not null check (max_per_order between 1 and 50),
    -- The oversell guard of last resort: inventory can never go negative or exceed capacity.
    constraint ck_inventory_bounds check (available between 0 and capacity)
);

create table ticketing.reservations (
    id               uuid primary key,
    ticket_type_id   uuid        not null references ticketing.ticket_types (id),
    account_id       uuid        not null,
    quantity         integer     not null check (quantity > 0),
    total_minor      bigint      not null check (total_minor >= 0),
    currency         char(3)     not null,
    status           text        not null check (status in ('HELD', 'CONFIRMED', 'RELEASED')),
    expires_at       timestamptz not null,
    idempotency_key  text        not null,
    request_hash     text        not null,
    created_at       timestamptz not null default now(),
    closed_at        timestamptz,
    constraint ux_reservations_idempotency unique (account_id, idempotency_key)
);

create index ix_reservations_expiry on ticketing.reservations (expires_at) where status = 'HELD';

create table ticketing.tickets (
    id              uuid primary key,
    reservation_id  uuid        not null references ticketing.reservations (id),
    ticket_type_id  uuid        not null references ticketing.ticket_types (id),
    code            text        not null unique, -- opaque, non-sequential QR payload
    issued_at       timestamptz not null default now(),
    checked_in_at   timestamptz,
    checked_in_by   uuid
);
