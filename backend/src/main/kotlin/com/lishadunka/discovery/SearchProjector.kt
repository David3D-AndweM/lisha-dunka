package com.lishadunka.discovery

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.ReleasePublished
import com.lishadunka.catalogue.ReleaseStatus
import com.lishadunka.catalogue.ReleaseWithdrawn
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Maintains the search projection from catalogue events. Every handler re-reads current catalogue state and is
 * idempotent, so at-least-once and out-of-order delivery converge on the same result. [rebuild] recreates the whole
 * projection from the catalogue (TDS §6.4: projections are rebuildable).
 */
@Component
class SearchProjector(private val jdbc: JdbcClient, private val catalogue: CatalogueService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @ApplicationModuleListener
    fun on(event: ReleasePublished) = refresh(event.releaseId)

    @ApplicationModuleListener
    fun on(event: ReleaseWithdrawn) = refresh(event.releaseId)

    /** Brings the projection for one release in line with the catalogue, whatever its current state. */
    @Transactional
    fun refresh(releaseId: UUID) {
        // Events arrive asynchronously and may be redelivered or overlap. Serializing per release and reading the
        // catalogue only after taking the lock means the last refresh always writes the latest committed state, so
        // a slow "published" refresh can never put back a release a "withdrawn" refresh just removed.
        lock(releaseLockKey(releaseId))
        val release = catalogue.releaseState(releaseId)
        release?.let { lock(artistLockKey(it.artistId)) } // releases of one artist share the ARTIST document
        jdbc.sql("delete from discovery.search_documents where release_id = :r").param("r", releaseId).update()
        if (release == null || release.status != ReleaseStatus.PUBLISHED) {
            release?.let { pruneArtist(it.artistId) }
            return
        }
        val artistName = catalogue.artistName(release.artistId)
        val territories = release.territories.sorted().toTypedArray()
        upsert("ARTIST", release.artistId, null, release.artistId, artistName, null, emptyArray(), null)
        upsert("RELEASE", release.id, release.id, release.artistId, release.title, artistName, territories, release.artworkPath)
        release.recordings.forEach { recording ->
            upsert("RECORDING", recording.id, release.id, release.artistId, recording.title, "$artistName · ${release.title}", territories, release.artworkPath)
        }
    }

    /** Recreates the projection from scratch. Safe to run at any time. */
    @Transactional
    fun rebuild(): Int {
        jdbc.sql("delete from discovery.search_documents").update()
        val ids = catalogue.publishedReleaseIds()
        ids.forEach(::refresh)
        log.info("Search projection rebuilt from {} published releases", ids.size)
        return ids.size
    }

    private fun lock(key: String) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", key).query().singleRow()
    }

    /** An artist stays searchable only while they have at least one published release. */
    private fun pruneArtist(artistId: UUID) {
        jdbc.sql(
            "delete from discovery.search_documents a where a.entity_type = 'ARTIST' and a.entity_id = :a and not exists (select 1 from discovery.search_documents r where r.entity_type = 'RELEASE' and r.artist_id = :a)",
        ).param("a", artistId).update()
    }

    @Suppress("LongParameterList")
    private fun upsert(type: String, id: UUID, releaseId: UUID?, artistId: UUID, title: String, subtitle: String?, territories: Array<String>, artwork: String?) {
        jdbc.sql(
            """
            insert into discovery.search_documents (entity_type, entity_id, release_id, artist_id, title, subtitle, territories, artwork_path, updated_at)
            values (:t, :id, :r, :a, :title, :sub, :terr, :art, now())
            on conflict (entity_type, entity_id) do update set release_id = excluded.release_id, title = excluded.title, subtitle = excluded.subtitle,
                territories = excluded.territories, artwork_path = excluded.artwork_path, updated_at = now()
            """,
        )
            .param("t", type).param("id", id).param("r", releaseId).param("a", artistId).param("title", title).param("sub", subtitle)
            .param("terr", territories).param("art", artwork)
            .update()
    }

    companion object {
        fun releaseLockKey(releaseId: UUID) = "search:release:$releaseId"
        private fun artistLockKey(artistId: UUID) = "search:artist:$artistId"
    }
}
