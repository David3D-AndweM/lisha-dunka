-- Payer and payout-destination fingerprints are now keyed (HMAC, `v1:` prefix). Earlier rows hold an unkeyed SHA-256
-- of the phone or wallet number (and request hashes built from it), which can be reversed by enumerating numbers.
-- Payer values only recognise a retried request, so they are replaced with a marker: retrying one of those old
-- requests with the same Idempotency-Key is refused (409) instead of replayed. Destination hashes are not read at all
-- (the destination is stored encrypted). The old values survive in dead tuples, WAL and backups until VACUUM and
-- backup expiry: see docs/IMPLEMENTATION_STATUS.md.

set local lock_timeout = '5s';

update payments.collections
   set payer_hash = 'scrubbed:unkeyed', request_hash = 'scrubbed:unkeyed'
 where payer_hash not like 'v1:%';

-- Only paid orders' request hashes included a payer fingerprint.
update ticketing.orders
   set request_hash = 'scrubbed:unkeyed'
 where amount_minor > 0 and request_hash <> 'scrubbed:unkeyed';

update payments.beneficiaries
   set destination_hash = 'scrubbed:unkeyed'
 where destination_hash not like 'v1:%';
