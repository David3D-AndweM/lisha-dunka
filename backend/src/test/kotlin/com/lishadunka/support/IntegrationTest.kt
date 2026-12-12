package com.lishadunka.support

import com.lishadunka.identity.AccountService
import com.lishadunka.identity.Actor
import org.flywaydb.core.Flyway
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files
import java.nio.file.Path
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.time.Instant
import java.util.UUID

/**
 * Integration tests run against a real PostgreSQL (see build.gradle.kts for the connection properties).
 * The schema is cleaned and migrated once per Spring context; tests isolate themselves with unique data.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(IntegrationTest.TestBeans::class)
abstract class IntegrationTest {

    @Autowired protected lateinit var mockMvc: MockMvc
    @Autowired protected lateinit var jdbc: JdbcClient
    @Autowired protected lateinit var accounts: AccountService

    @TestConfiguration
    class TestBeans {
        @Bean
        fun cleanMigrate() = FlywayMigrationStrategy { flyway: Flyway ->
            flyway.clean()
            flyway.migrate()
        }

        /** Real tokens are never decoded in tests; requests authenticate via [asUser]. */
        @Bean
        fun jwtDecoder() = JwtDecoder { throw JwtException("token decoding disabled in tests") }
    }

    protected data class TestUser(val subject: String, val strongAuth: Boolean = false) {
        fun token(): Jwt = Jwt.withTokenValue("test-token")
            .header("alg", "none")
            .issuer(TEST_ISSUER)
            .subject(subject)
            .claim("name", "User $subject")
            .apply { if (strongAuth) claim("amr", listOf("pwd", "mfa")) }
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(300))
            .build()
    }

    protected fun newUser(strongAuth: Boolean = false) = TestUser("user-${UUID.randomUUID()}", strongAuth)

    protected fun actorOf(user: TestUser): Actor = accounts.resolve(user.token())

    protected fun asUser(user: TestUser): RequestPostProcessor = jwt().jwt(user.token())

    companion object {
        const val TEST_ISSUER = "https://issuer.test.invalid"

        /** Shared for the JVM so the cached Spring context keeps pointing at live resources. */
        val clamd = FakeClamd()
        val storageRoot: Path = Files.createTempDirectory("lisha-test-storage-")

        @JvmStatic
        @DynamicPropertySource
        fun mediaProperties(registry: DynamicPropertyRegistry) {
            registry.add("lisha.media.storage.kind") { "filesystem" }
            registry.add("lisha.media.storage.filesystem-root") { storageRoot.toString() }
            registry.add("lisha.media.scanner.mode") { "clamd" }
            registry.add("lisha.media.scanner.host") { "127.0.0.1" }
            registry.add("lisha.media.scanner.port") { clamd.port }
            registry.add("lisha.media.worker.enabled") { false }
        }
    }
}
