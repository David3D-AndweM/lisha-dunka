package com.lishadunka.library

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Likes, follows and playlists: ownership, visibility, ordering, concurrency and unavailable content. */
class LibraryTest : IntegrationTest() {

    private companion object {
        const val MAX_LOOKUP = 100
    }

    @Autowired lateinit var library: LibraryService
    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var catalogue: CatalogueService

    private fun deniedAuditsFor(user: TestUser) =
        jdbc.sql("select count(*) from platform.audit_events where actor_id = :id and outcome = 'DENIED' and resource_type = 'PLAYLIST'")
            .param("id", actorOf(user).accountId).query(Int::class.java).single()

    private fun reviewer() = fixtures.reviewer(actorOf(newUser(strongAuth = true)))
    private fun track() = fixtures.publishedTrack(actorOf(newUser()), reviewer())

    @Test
    fun `likes are idempotent, require published content and show when a track becomes unavailable`() {
        val listener = newUser()
        val me = actorOf(listener)
        val track = track()

        mockMvc.put("/api/v1/me/likes/${track.recordingId}") { with(asUser(listener)) }.andExpect { status { isNoContent() } }
        library.like(me, track.recordingId)
        assertEquals(1, library.likes(me, 50, null).items.size)

        val draftRecording = fixtures.draftWithValidatedTrack(actorOf(newUser())).third
        assertEquals(ErrorCode.NOT_PLAYABLE, assertFailsWith<DomainException> { library.like(me, draftRecording) }.code)

        catalogue.takeDown(reviewer(), track.releaseId, "rights complaint")
        assertEquals(false, library.likes(me, 50, null).items.single().available)
    }

    @Test
    fun `liked songs page through ties in like time without skipping or repeating`() {
        val me = actorOf(newUser())
        val liked = (1..5).map { track().recordingId }
        liked.forEach { library.like(me, it) }
        // Likes written in one transaction share now(); force a full tie to exercise the tiebreak.
        jdbc.sql("update library.likes set created_at = timestamptz '2026-01-01 00:00:00+00' where account_id = :a").param("a", me.accountId).update()

        val seen = mutableListOf<UUID>()
        var cursor: String? = null
        do {
            val page = library.likes(me, 2, cursor)
            seen += page.items.map { it.recordingId }
            cursor = page.nextCursor
        } while (cursor != null)

        // PostgreSQL orders uuids bytewise (= lowercase hex order); java.util.UUID.compareTo is signed and differs.
        assertEquals(liked.sortedByDescending { it.toString() }, seen)
    }

    @Test
    fun `a malformed likes cursor is a validation error, not a server error`() {
        val listener = newUser()
        for (cursor in listOf("x", "Zm9v", "")) {
            mockMvc.get("/api/v1/me/likes") { with(asUser(listener)); param("cursor", cursor) }
                .andExpect { status { if (cursor.isEmpty()) isOk() else isBadRequest() } }
        }
    }

    @Test
    fun `liked lookup answers which of the given tracks I have liked, bounded`() {
        val listener = newUser()
        val me = actorOf(listener)
        val (a, b) = track().recordingId to track().recordingId
        library.like(me, a)
        library.like(actorOf(newUser()), b) // someone else's like is not mine

        assertEquals(setOf(a), library.likedAmong(me, listOf(a, b, UUID.randomUUID())))
        mockMvc.get("/api/v1/me/likes/lookup") { with(asUser(listener)); param("ids", "$a,$b") }
            .andExpect { status { isOk() }; jsonPath("$.length()") { value(1) }; jsonPath("$[0]") { value(a.toString()) } }
        val tooMany = (0..MAX_LOOKUP).joinToString(",") { UUID.randomUUID().toString() }
        mockMvc.get("/api/v1/me/likes/lookup") { with(asUser(listener)); param("ids", tooMany) }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `follows reference real artists only`() {
        val me = actorOf(newUser())
        val track = track()
        library.follow(me, track.artistId)
        library.follow(me, track.artistId)
        assertEquals(listOf(track.artistId), library.follows(me))
        assertEquals(ErrorCode.NOT_FOUND, assertFailsWith<DomainException> { library.follow(me, UUID.randomUUID()) }.code)
    }

    @Test
    fun `playlist positions stay dense and ordered through adds and removals`() {
        val me = actorOf(newUser())
        val tracks = (1..4).map { track().recordingId }
        val playlist = library.createPlaylist(me, "Road trip", Visibility.PRIVATE)
        tracks.forEach { library.addItem(me, playlist.id, it, null) }

        val afterRemove = library.removeItem(me, playlist.id, 1, null)

        assertEquals(listOf(0, 1, 2), afterRemove.items.map { it.position })
        assertEquals(listOf(tracks[0], tracks[2], tracks[3]), afterRemove.items.map { it.recordingId })
    }

    @Test
    fun `long playlists are read a page at a time, and edits answer with the first page only`() {
        val owner = actorOf(newUser())
        val recording = track().recordingId
        val playlist = library.createPlaylist(owner, "Everything", Visibility.PUBLIC)
        jdbc.sql("insert into library.playlist_items (playlist_id, position, recording_id) select :p, g, :r from generate_series(0, 204) g")
            .param("p", playlist.id).param("r", recording).update()
        jdbc.sql("update library.playlists set item_count = 205 where id = :p").param("p", playlist.id).update()

        fun page(query: String) = mockMvc.get("/api/v1/playlists/${playlist.id}$query")
        page("").andExpect {
            status { isOk() }
            jsonPath("$.itemCount") { value(205) }
            jsonPath("$.items.length()") { value(100) }
            jsonPath("$.items[0].position") { value(0) }
            jsonPath("$.nextAfter") { value(99) }
        }
        page("?after=99&limit=100").andExpect {
            jsonPath("$.items[0].position") { value(100) }
            jsonPath("$.items[99].position") { value(199) }
            jsonPath("$.nextAfter") { value(199) }
        }
        page("?after=199").andExpect {
            jsonPath("$.items.length()") { value(5) }
            jsonPath("$.nextAfter") { doesNotExist() }
        }
        page("?limit=101").andExpect { status { isBadRequest() } }
        page("?limit=0").andExpect { status { isBadRequest() } }
        page("?after=-2").andExpect { status { isBadRequest() } }

        val edited = library.addItem(owner, playlist.id, recording, null)
        assertEquals(206, edited.itemCount)
        assertEquals(100, edited.items.size, "a one-item edit does not send back thousands of items")
    }

    @Test
    fun `private playlists are invisible to others, public ones are readable anonymously`() {
        val ownerUser = newUser()
        val owner = actorOf(ownerUser)
        val private = library.createPlaylist(owner, "Secret", Visibility.PRIVATE)
        val public = library.createPlaylist(owner, "Zambian Hip-Hop", Visibility.PUBLIC)

        mockMvc.get("/api/v1/playlists/${private.id}").andExpect { status { isNotFound() } }
        mockMvc.get("/api/v1/playlists/${private.id}") { with(asUser(newUser())) }.andExpect { status { isNotFound() } }
        mockMvc.get("/api/v1/playlists/${private.id}") { with(asUser(ownerUser)) }.andExpect { status { isOk() } }
        mockMvc.get("/api/v1/playlists/${public.id}").andExpect { status { isOk() }; jsonPath("$.name") { value("Zambian Hip-Hop") } }
    }

    @Test
    fun `only the owner can change a playlist, and stale versions are refused`() {
        val owner = actorOf(newUser())
        val playlist = library.createPlaylist(owner, "Mine", Visibility.PRIVATE)
        val recording = track().recordingId

        val stranger = newUser()
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { library.addItem(actorOf(stranger), playlist.id, recording, null) }.code)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { library.delete(actorOf(stranger), UUID.randomUUID()) }.code)
        assertEquals(2, deniedAuditsFor(stranger), "foreign and unknown playlists are refused alike, and both are audited (INV-01)")
        val updated = library.addItem(owner, playlist.id, recording, expectedVersion = playlist.version)
        val stale = assertFailsWith<DomainException> { library.update(owner, playlist.id, "Renamed", null, expectedVersion = playlist.version) }
        assertEquals(ErrorCode.CONFLICT, stale.code)
        assertEquals("Renamed", library.update(owner, playlist.id, "Renamed", Visibility.PUBLIC, expectedVersion = updated.version).name)
    }
}
