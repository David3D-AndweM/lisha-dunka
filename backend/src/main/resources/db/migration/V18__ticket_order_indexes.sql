-- Follow-up to V17 (database review, 2026-12-14).

set local lock_timeout = '5s';

-- Scans existing rows under SHARE UPDATE EXCLUSIVE: reads and writes continue meanwhile.
alter table payments.collections validate constraint ck_collection_purpose;
alter table payments.collections validate constraint ck_collection_purpose_shape;

-- Ticket codes are read by reservation (order view, confirmation) and the FK from tickets is checked by it.
create index ix_tickets_reservation on ticketing.tickets (reservation_id);

-- The reconciler also looks for INITIATED collections (a crash between creating and submitting one).
drop index payments.ix_collections_unresolved;
create index ix_collections_unresolved on payments.collections (updated_at) where status in ('INITIATED', 'PENDING', 'UNKNOWN');

-- These run inside Flyway's transaction, so CREATE INDEX blocks writes to the table while it builds. Both tables are
-- small before ticket sales launch; on a large live table use CREATE INDEX CONCURRENTLY in a non-transactional step.
