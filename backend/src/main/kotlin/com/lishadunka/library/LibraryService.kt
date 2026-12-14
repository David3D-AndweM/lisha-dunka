package com.lishadunka.library

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class Visibility { PRIVATE, PUBLIC }

data class LibraryItem(val recordingId: UUID, val addedAt: Instant, val available: Boolean)

/** A page of liked songs, newest first. `nextCursor` is opaque; pass it back to continue, null on the last page. */
data class LikePage(val items: List<LibraryItem>, val nextCursor: String?)

data class PlaylistItem(val position: Int, val recordingId: UUID, val available: Boolean)

data class Playlist(
    val id: UUID,
    val ownerId: UUID,
    val name: String,
    val visibility: Visibility,
    val version: Int,
    val itemCount: Int,
    /** One page of items, in position order; read further pages with `after` = [nextAfter]. */
    val items: List<PlaylistItem>,
    /** Last position on this page when more follow; null on the last page. */
    val nextAfter: Int?,
)

data class PlaylistSummary(val id: UUID, val name: String, val visibility: Visibility, val itemCount: Int)

/**
 * Likes, follows and playlists (TDS §6.2). Library actions are engagement signals only: they never count as streams
 * or affect earnings (BP-03). Items for releases later taken down stay in the library but are marked unavailable.
 * Playlist mutations take a row lock and bump a version, and accept an optional expected version so concurrent
 * editors cannot silently overwrite each other.
 */
@Service
class LibraryService(private val jdbc: JdbcClient, private val catalogue: CatalogueService, private val audit: AuditLog) {

    @Transactional
    fun like(actor: Actor, recordingId: UUID) {
        requirePublished(recordingId)
        jdbc.sql("insert into library.likes (account_id, recording_id) values (:a, :r) on conflict do nothing")
            .param("a", actor.accountId).param("r", recordingId).update()
    }

    @Transactional
    fun unlike(actor: Actor, recordingId: UUID) {
        jdbc.sql("delete from library.likes where account_id = :a and recording_id = :r").param("a", actor.accountId).param("r", recordingId).update()
    }

    /** Keyset paging on (created_at, recording_id): likes written together share a timestamp, so time alone would skip rows. */
    fun likes(actor: Actor, limit: Int, cursor: String?): LikePage {
        require(limit in 1..MAX_PAGE) { "limit must be within 1..$MAX_PAGE" }
        val after = cursor?.takeIf { it.isNotEmpty() }?.let(LikeCursor::decode)
        val rows = jdbc.sql(
            """
            select recording_id, created_at from library.likes
            where account_id = :a and (cast(:t as timestamptz) is null or (created_at, recording_id) < (cast(:t as timestamptz), cast(:r as uuid)))
            order by created_at desc, recording_id desc
            limit :l
            """,
        )
            .param("a", actor.accountId).param("t", after?.likedAt?.let(Timestamp::from)).param("r", after?.recordingId).param("l", limit + 1)
            .query { rs, _ -> LikeCursor(rs.getTimestamp(2).toInstant(), rs.getObject(1, UUID::class.java)) }
            .list()
        val page = rows.take(limit)
        val published = catalogue.publishedRecordings(page.map { it.recordingId })
        return LikePage(
            items = page.map { LibraryItem(it.recordingId, it.likedAt, it.recordingId in published) },
            nextCursor = if (rows.size > limit) page.last().encode() else null,
        )
    }

    /** Which of these recordings the caller has liked (to show like buttons in their true state). */
    fun likedAmong(actor: Actor, recordingIds: Collection<UUID>): Set<UUID> {
        require(recordingIds.size in 1..MAX_LOOKUP) { "ids must contain 1..$MAX_LOOKUP recordings" }
        return jdbc.sql("select recording_id from library.likes where account_id = :a and recording_id = any(:ids)")
            .param("a", actor.accountId).param("ids", recordingIds.distinct().toTypedArray())
            .query(UUID::class.java).set().filterNotNull().toSet()
    }

    @Transactional
    fun follow(actor: Actor, artistId: UUID) {
        catalogue.artistName(artistId) // 404 for unknown artists
        jdbc.sql("insert into library.follows (account_id, artist_id) values (:a, :ar) on conflict do nothing")
            .param("a", actor.accountId).param("ar", artistId).update()
    }

    @Transactional
    fun unfollow(actor: Actor, artistId: UUID) {
        jdbc.sql("delete from library.follows where account_id = :a and artist_id = :ar").param("a", actor.accountId).param("ar", artistId).update()
    }

    fun follows(actor: Actor): List<UUID> =
        jdbc.sql("select artist_id from library.follows where account_id = :a order by created_at desc limit 1000")
            .param("a", actor.accountId).query(UUID::class.java).list().filterNotNull()

    @Transactional
    fun createPlaylist(actor: Actor, name: String, visibility: Visibility): Playlist {
        val trimmed = name.trim()
        require(trimmed.length in 1..100) { "name must be 1-100 characters" }
        val count = jdbc.sql("select count(*) from library.playlists where owner_id = :a").param("a", actor.accountId).query(Int::class.java).single()
        if (count >= MAX_PLAYLISTS) throw DomainException(ErrorCode.CONFLICT, "Playlist limit reached ($MAX_PLAYLISTS)")
        val id = UUID.randomUUID()
        jdbc.sql("insert into library.playlists (id, owner_id, name, visibility) values (:id, :a, :n, :v)")
            .param("id", id).param("a", actor.accountId).param("n", trimmed).param("v", visibility.name).update()
        return view(id)
    }

    fun myPlaylists(actor: Actor): List<PlaylistSummary> =
        jdbc.sql("select id, name, visibility, item_count from library.playlists where owner_id = :a order by updated_at desc")
            .param("a", actor.accountId)
            .query { rs, _ -> PlaylistSummary(rs.getObject(1, UUID::class.java), rs.getString(2), Visibility.valueOf(rs.getString(3)), rs.getInt(4)) }
            .list()

    /**
     * Public playlists are visible to anyone; private ones only to their owner (same 404 otherwise, INV-01). One
     * snapshot, so the items and the version a client will send back with its next edit always belong together.
     * Returns one page: items after position [after] (from the start when null), at most [limit].
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun playlist(actor: Actor?, id: UUID, after: Int? = null, limit: Int = MAX_PAGE): Playlist {
        require(limit in 1..MAX_PAGE) { "limit must be within 1..$MAX_PAGE" }
        require(after == null || after >= 0) { "after must be a position (0 or more)" }
        val playlist = view(id, after, limit)
        if (playlist.visibility == Visibility.PRIVATE && playlist.ownerId != actor?.accountId) throw NotFoundException("Playlist")
        return playlist
    }

    @Transactional
    fun addItem(actor: Actor, playlistId: UUID, recordingId: UUID, expectedVersion: Int?): Playlist {
        val head = lockOwned(actor, playlistId, expectedVersion)
        requirePublished(recordingId)
        if (head.itemCount >= MAX_ITEMS) throw DomainException(ErrorCode.CONFLICT, "Playlist is full ($MAX_ITEMS items)")
        jdbc.sql("insert into library.playlist_items (playlist_id, position, recording_id) values (:p, :pos, :r)")
            .param("p", playlistId).param("pos", head.itemCount).param("r", recordingId).update()
        touch(playlistId, head.itemCount + 1)
        return view(playlistId)
    }

    @Transactional
    fun removeItem(actor: Actor, playlistId: UUID, position: Int, expectedVersion: Int?): Playlist {
        val head = lockOwned(actor, playlistId, expectedVersion)
        require(position in 0 until head.itemCount) { "no item at position $position" }
        jdbc.sql("delete from library.playlist_items where playlist_id = :p and position = :pos").param("p", playlistId).param("pos", position).update()
        // Keep positions dense; the primary key is deferred so the shift is checked at commit.
        jdbc.sql("update library.playlist_items set position = position - 1 where playlist_id = :p and position > :pos")
            .param("p", playlistId).param("pos", position).update()
        touch(playlistId, head.itemCount - 1)
        return view(playlistId)
    }

    @Transactional
    fun update(actor: Actor, playlistId: UUID, name: String?, visibility: Visibility?, expectedVersion: Int?): Playlist {
        lockOwned(actor, playlistId, expectedVersion)
        name?.let { require(it.trim().length in 1..100) { "name must be 1-100 characters" } }
        jdbc.sql("update library.playlists set name = coalesce(:n, name), visibility = coalesce(:v, visibility), version = version + 1, updated_at = now() where id = :id")
            .param("n", name?.trim()).param("v", visibility?.name).param("id", playlistId).update()
        return view(playlistId)
    }

    @Transactional
    fun delete(actor: Actor, playlistId: UUID) {
        lockOwned(actor, playlistId, null)
        jdbc.sql("delete from library.playlists where id = :id").param("id", playlistId).update()
    }

    private data class Head(val ownerId: UUID, val itemCount: Int, val version: Int)

    /**
     * Ownership is checked before any lock, so nobody can hold a row lock on someone else's playlist. Unknown and
     * foreign playlists are refused alike, and the denial is audited (INV-01).
     */
    private fun lockOwned(actor: Actor, playlistId: UUID, expectedVersion: Int?): Head {
        val owner = jdbc.sql("select owner_id from library.playlists where id = :id").param("id", playlistId).query(UUID::class.java).optional().orElse(null)
        if (owner != actor.accountId) {
            audit.denied(actor.accountId, "EDIT_PLAYLIST", "PLAYLIST", playlistId.toString())
            throw ForbiddenException()
        }
        val head = jdbc.sql("select owner_id, item_count, version from library.playlists where id = :id for update")
            .param("id", playlistId)
            .query { rs, _ -> Head(rs.getObject(1, UUID::class.java), rs.getInt(2), rs.getInt(3)) }
            .optional().orElseThrow { ForbiddenException() } // deleted between the check and the lock
        if (expectedVersion != null && expectedVersion != head.version) {
            throw DomainException(ErrorCode.CONFLICT, "Playlist changed since you loaded it", mapOf("currentVersion" to head.version.toString()))
        }
        return head
    }

    private fun touch(playlistId: UUID, itemCount: Int) {
        jdbc.sql("update library.playlists set item_count = :c, version = version + 1, updated_at = now() where id = :id")
            .param("c", itemCount).param("id", playlistId).update()
    }

    private fun requirePublished(recordingId: UUID) {
        if (!catalogue.isPublishedRecording(recordingId)) throw DomainException(ErrorCode.NOT_PLAYABLE, "Recording is not available")
    }

    /** The playlist with one page of items (positions are dense, so "after position N" is a stable keyset). */
    private fun view(id: UUID, after: Int? = null, limit: Int = MAX_PAGE): Playlist {
        val rows = jdbc.sql(
            "select position, recording_id from library.playlist_items where playlist_id = :id and position > :after order by position limit :limit",
        ).param("id", id).param("after", after ?: -1).param("limit", limit + 1)
            .query { rs, _ -> rs.getInt(1) to rs.getObject(2, UUID::class.java) }.list()
        val items = rows.take(limit)
        val published = catalogue.publishedRecordings(items.map { it.second }.toSet())
        return jdbc.sql("select id, owner_id, name, visibility, version, item_count from library.playlists where id = :id")
            .param("id", id)
            .query { rs, _ ->
                Playlist(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), Visibility.valueOf(rs.getString(4)), rs.getInt(5),
                    rs.getInt(6), items.map { (pos, rec) -> PlaylistItem(pos, rec, rec in published) },
                    if (rows.size > limit) items.last().first else null)
            }
            .optional().orElseThrow { NotFoundException("Playlist") }
    }

    private data class LikeCursor(val likedAt: Instant, val recordingId: UUID) {
        fun encode(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("${likedAt.epochSecond}.${likedAt.nano}:$recordingId".toByteArray())

        companion object {
            private val FORMAT = Regex("""^(-?\d{1,12})\.(\d{1,9}):([0-9a-f-]{36})$""")

            fun decode(value: String): LikeCursor {
                val text = runCatching { String(Base64.getUrlDecoder().decode(value)) }.getOrNull()
                val match = text?.let(FORMAT::matchEntire) ?: throw IllegalArgumentException("cursor is invalid")
                val (seconds, nanos, id) = match.destructured
                val recordingId = runCatching { UUID.fromString(id) }.getOrNull() ?: throw IllegalArgumentException("cursor is invalid")
                return LikeCursor(Instant.ofEpochSecond(seconds.toLong(), nanos.toLong()), recordingId)
            }
        }
    }

    private companion object {
        const val MAX_PAGE = 100
        const val MAX_LOOKUP = 100
        const val MAX_PLAYLISTS = 500
        const val MAX_ITEMS = 10_000
    }
}
