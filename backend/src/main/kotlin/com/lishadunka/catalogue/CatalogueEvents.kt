package com.lishadunka.catalogue

import java.util.UUID

/**
 * Domain events published by the catalogue (TDS §5.2: facts, not commands). They carry identifiers only;
 * consumers read current state through the catalogue API, so a late or replayed delivery never applies stale data.
 * Delivery is at-least-once via the transactional outbox: consumers must be idempotent.
 */
data class ReleasePublished(val releaseId: UUID)

data class ReleaseWithdrawn(val releaseId: UUID)
