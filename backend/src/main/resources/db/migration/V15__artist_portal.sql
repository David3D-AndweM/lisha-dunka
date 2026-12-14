-- Artist portal reads: an artist's catalogue is paged newest-first by (created_at, id).
create index ix_releases_artist_created on catalogue.releases (artist_id, created_at desc, id desc);
drop index catalogue.ix_releases_artist;

-- Parties an account created (the portal's split picker).
create index ix_parties_created_by on rights.parties (created_by);
