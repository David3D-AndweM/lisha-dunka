package com.lishadunka.library.web

import com.lishadunka.identity.Actor
import com.lishadunka.library.LikePage
import com.lishadunka.library.LibraryService
import com.lishadunka.library.Playlist
import com.lishadunka.library.PlaylistSummary
import com.lishadunka.library.Visibility
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class CreatePlaylistRequest(@field:NotBlank @field:Size(max = 100) val name: String, val visibility: Visibility = Visibility.PRIVATE)
data class UpdatePlaylistRequest(@field:Size(min = 1, max = 100) val name: String? = null, val visibility: Visibility? = null, val expectedVersion: Int? = null)
data class AddItemRequest(val recordingId: UUID, val expectedVersion: Int? = null)

@RestController
@RequestMapping("/api/v1")
class LibraryController(private val library: LibraryService) {

    @PutMapping("/me/likes/{recordingId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun like(actor: Actor, @PathVariable recordingId: UUID) = library.like(actor, recordingId)

    @DeleteMapping("/me/likes/{recordingId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unlike(actor: Actor, @PathVariable recordingId: UUID) = library.unlike(actor, recordingId)

    @GetMapping("/me/likes")
    fun likes(actor: Actor, @RequestParam(defaultValue = "50") limit: Int, @RequestParam(required = false) cursor: String?): LikePage =
        library.likes(actor, limit, cursor)

    /** Which of the given recordings (comma-separated, at most 100) the caller has liked. */
    @GetMapping("/me/likes/lookup")
    fun likedAmong(actor: Actor, @RequestParam ids: List<UUID>): Set<UUID> = library.likedAmong(actor, ids)

    @PutMapping("/me/follows/{artistId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun follow(actor: Actor, @PathVariable artistId: UUID) = library.follow(actor, artistId)

    @DeleteMapping("/me/follows/{artistId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unfollow(actor: Actor, @PathVariable artistId: UUID) = library.unfollow(actor, artistId)

    @GetMapping("/me/follows")
    fun follows(actor: Actor): List<UUID> = library.follows(actor)

    @GetMapping("/me/playlists")
    fun myPlaylists(actor: Actor): List<PlaylistSummary> = library.myPlaylists(actor)

    @PostMapping("/playlists")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(actor: Actor, @Valid @RequestBody body: CreatePlaylistRequest): Playlist = library.createPlaylist(actor, body.name, body.visibility)

    /** Anonymous callers may read public playlists. */
    @GetMapping("/playlists/{id}")
    fun get(
        actor: Actor?,
        @PathVariable id: UUID,
        @RequestParam(required = false) after: Int?,
        @RequestParam(defaultValue = "100") limit: Int,
    ): Playlist = library.playlist(actor, id, after, limit)

    @PatchMapping("/playlists/{id}")
    fun update(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: UpdatePlaylistRequest): Playlist =
        library.update(actor, id, body.name, body.visibility, body.expectedVersion)

    @DeleteMapping("/playlists/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(actor: Actor, @PathVariable id: UUID) = library.delete(actor, id)

    @PostMapping("/playlists/{id}/items")
    fun addItem(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: AddItemRequest): Playlist = library.addItem(actor, id, body.recordingId, body.expectedVersion)

    @DeleteMapping("/playlists/{id}/items/{position}")
    fun removeItem(actor: Actor, @PathVariable id: UUID, @PathVariable position: Int, @RequestParam(required = false) expectedVersion: Int?): Playlist =
        library.removeItem(actor, id, position, expectedVersion)
}
