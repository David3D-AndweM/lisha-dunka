package com.lishadunka.discovery

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.util.UUID

enum class SearchType { ARTIST, RELEASE, RECORDING }

data class SearchHit(
    val type: SearchType,
    val id: UUID,
    val releaseId: UUID?,
    val artistId: UUID,
    val title: String,
    val subtitle: String?,
    val artworkPath: String?,
)

data class SearchPage(val hits: List<SearchHit>, val nextOffset: Int?)

/**
 * Prefix-matching full-text search over the projection. User input is reduced to letter/number tokens before it
 * reaches `to_tsquery`, so query syntax cannot be injected. When the viewer's territory is known, only content
 * available there is returned (artists are territory-neutral).
 */
@Service
class SearchService(private val jdbc: JdbcClient) {

    fun search(query: String, type: SearchType?, territory: String?, limit: Int, offset: Int): SearchPage {
        require(limit in 1..MAX_LIMIT) { "limit must be within 1..$MAX_LIMIT" }
        require(offset in 0..MAX_OFFSET) { "offset must be within 0..$MAX_OFFSET" }
        val tokens = TOKEN.findAll(query.lowercase()).map { it.value }.take(MAX_TOKENS).toList()
        if (tokens.isEmpty()) return SearchPage(emptyList(), null)
        val tsQuery = tokens.joinToString(" & ") { "$it:*" }

        val rows = jdbc.sql(
            """
            select entity_type, entity_id, release_id, artist_id, title, subtitle, artwork_path
              from discovery.search_documents
             where document @@ to_tsquery('simple', :q)
               and (cast(:type as text) is null or entity_type = :type)
               and (cast(:territory as text) is null or entity_type = 'ARTIST' or :territory = any(territories))
             order by ts_rank(document, to_tsquery('simple', :q)) desc, title, entity_id
             limit :limit offset :offset
            """,
        )
            .param("q", tsQuery).param("type", type?.name).param("territory", territory).param("limit", limit + 1).param("offset", offset)
            .query { rs, _ ->
                SearchHit(
                    SearchType.valueOf(rs.getString(1)), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getObject(4, UUID::class.java),
                    rs.getString(5), rs.getString(6), rs.getString(7),
                )
            }
            .list()
        val hasMore = rows.size > limit
        return SearchPage(rows.take(limit), if (hasMore && offset + limit <= MAX_OFFSET) offset + limit else null)
    }

    private companion object {
        val TOKEN = Regex("[\\p{L}\\p{N}]+")
        const val MAX_TOKENS = 8
        const val MAX_LIMIT = 50
        const val MAX_OFFSET = 500
    }
}
