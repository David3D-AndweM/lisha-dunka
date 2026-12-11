-- Platform primitives, identity and append-only audit (TDS §6, §8, INV-01, INV-11).

create schema if not exists platform;
create schema if not exists identity;

-- Generic guard used by append-only tables (audit, ledger).
create or replace function platform.forbid_mutation() returns trigger
language plpgsql as $$
begin
    raise exception '% on %.% is forbidden: table is append-only', tg_op, tg_table_schema, tg_table_name
        using errcode = '42501';
end;
$$;

create table identity.accounts (
    id            uuid primary key,
    oidc_issuer   text        not null,
    oidc_subject  text        not null,
    display_name  text,
    status        text        not null default 'ACTIVE' check (status in ('ACTIVE', 'SUSPENDED', 'CLOSED')),
    created_at    timestamptz not null default now(),
    last_seen_at  timestamptz not null default now(),
    constraint ux_accounts_oidc unique (oidc_issuer, oidc_subject)
);

-- A role granted to an account on one resource. Revocation is a state change, not a delete.
create table identity.resource_grants (
    id            uuid primary key,
    account_id    uuid        not null references identity.accounts (id),
    resource_type text        not null check (resource_type in ('PLATFORM', 'ARTIST', 'ORGANIZER')),
    resource_id   uuid        not null,
    role          text        not null,
    granted_by    uuid        references identity.accounts (id),
    granted_at    timestamptz not null default now(),
    expires_at    timestamptz,
    revoked_at    timestamptz,
    revoked_by    uuid        references identity.accounts (id),
    constraint ck_grant_expiry check (expires_at is null or expires_at > granted_at)
);

create unique index ux_resource_grants_active
    on identity.resource_grants (account_id, resource_type, resource_id, role)
    where revoked_at is null;

create index ix_resource_grants_lookup
    on identity.resource_grants (account_id, resource_type, resource_id)
    where revoked_at is null;

create table platform.audit_events (
    id              bigint generated always as identity primary key,
    occurred_at     timestamptz not null default now(),
    actor_id        uuid,
    actor_kind      text        not null check (actor_kind in ('ACCOUNT', 'SYSTEM')),
    action          text        not null,
    resource_type   text        not null,
    resource_id     text        not null,
    outcome         text        not null check (outcome in ('SUCCEEDED', 'DENIED')),
    reason          text,
    correlation_id  text
);

create index ix_audit_events_resource on platform.audit_events (resource_type, resource_id, occurred_at);

create trigger audit_events_append_only
    before update or delete on platform.audit_events
    for each row execute function platform.forbid_mutation();

create trigger audit_events_no_truncate
    before truncate on platform.audit_events
    for each statement execute function platform.forbid_mutation();
