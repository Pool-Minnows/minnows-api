package com.poolminnows.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AuthTest {

    private val db = Db(TestDatabase.dataSource)
    private val worker = RatingWorker(db)

    @BeforeTest
    fun cleanDatabase() = TestDatabase.clean()

    /** Runs with AUTH_MODE=password, as in production. */
    private fun authTest(
        throttle: LoginThrottle = LoginThrottle(),
        block: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) = testApplication {
        application { module(db, worker, AuthMode.PASSWORD, throttle) }
        block(createClient { install(ContentNegotiation) { json() } })
    }

    private suspend fun HttpClient.signup(username: String, password: String = "correct horse", displayName: String? = null) =
        post("/auth/signup") {
            contentType(ContentType.Application.Json)
            setBody(SignupRequest(username, password, displayName))
        }

    private suspend fun HttpClient.login(username: String, password: String) =
        post("/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(username, password))
        }

    private suspend fun HttpClient.token(username: String, displayName: String? = null): String {
        val response = signup(username, displayName = displayName)
        assertEquals(HttpStatusCode.Created, response.status)
        return response.body<AuthResponse>().token
    }

    private suspend fun HttpResponse.error(): String = body<ErrorResponse>().error

    @Test
    fun `sign up returns a token that works`() = authTest { client ->
        val response = client.signup("  Sam  ", displayName = "Sam the Shark")
        assertEquals(HttpStatusCode.Created, response.status)
        val auth = response.body<AuthResponse>()
        assertEquals("sam", auth.playerId, "usernames are trimmed and lowercased")
        assertEquals("Sam the Shark", auth.displayName)

        val me = client.get("/me") { bearerAuth(auth.token) }
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals(ProfileResponse("sam", "Sam the Shark"), me.body())
    }

    @Test
    fun `display name defaults to the username`() = authTest { client ->
        val auth = client.signup("rivka").body<AuthResponse>()
        assertEquals("rivka", auth.displayName)
    }

    @Test
    fun `usernames are unique regardless of case`() = authTest { client ->
        client.token("sam")
        val again = client.signup("SAM")
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("That username is taken", again.error())
    }

    @Test
    fun `sign up checks username and password rules`() = authTest { client ->
        assertEquals(HttpStatusCode.BadRequest, client.signup("ab").status)
        assertEquals(HttpStatusCode.BadRequest, client.signup("has space").status)
        assertEquals(HttpStatusCode.BadRequest, client.signup("sam", password = "short").status)
        assertEquals(HttpStatusCode.BadRequest, client.signup("sam", displayName = "x".repeat(41)).status)
    }

    @Test
    fun `log in with the right password only`() = authTest { client ->
        client.token("sam")
        val wrong = client.login("sam", "wrong password")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertEquals("Wrong username or password", wrong.error())

        val unknown = client.login("nobody", "correct horse")
        assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        assertEquals("Wrong username or password", unknown.error(), "unknown users get the same answer")

        val ok = client.login("Sam", "correct horse")
        assertEquals(HttpStatusCode.OK, ok.status)
        val token = ok.body<AuthResponse>().token
        assertEquals(HttpStatusCode.OK, client.get("/me") { bearerAuth(token) }.status)
    }

    @Test
    fun `the dev header does nothing in password mode`() = authTest { client ->
        client.token("sam")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/me") { header("X-Player-Id", "sam") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/leaderboard").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/me") { bearerAuth("made-up") }.status)
    }

    @Test
    fun `log out ends that token only`() = authTest { client ->
        val phone = client.token("sam")
        val laptop = client.login("sam", "correct horse").body<AuthResponse>().token
        assertEquals(HttpStatusCode.NoContent, client.post("/auth/logout") { bearerAuth(phone) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/me") { bearerAuth(phone) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/me") { bearerAuth(laptop) }.status)
    }

    @Test
    fun `display name can be changed and shows everywhere`() = authTest { client ->
        val token = client.token("sam")
        val updated = client.put("/me") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(UpdateProfileRequest("  Slick Sam "))
        }
        assertEquals(ProfileResponse("sam", "Slick Sam"), updated.body())
        val standing = client.get("/players/sam") { bearerAuth(token) }.body<StandingResponse>()
        assertEquals("Slick Sam", standing.displayName)
    }

    @Test
    fun `changing the password logs out other devices`() = authTest { client ->
        val phone = client.token("sam")
        val laptop = client.login("sam", "correct horse").body<AuthResponse>().token

        val wrong = client.post("/me/password") {
            bearerAuth(phone)
            contentType(ContentType.Application.Json)
            setBody(ChangePasswordRequest("not it", "new password!"))
        }
        assertEquals(HttpStatusCode.Forbidden, wrong.status)

        val changed = client.post("/me/password") {
            bearerAuth(phone)
            contentType(ContentType.Application.Json)
            setBody(ChangePasswordRequest("correct horse", "new password!"))
        }
        assertEquals(HttpStatusCode.NoContent, changed.status)
        assertEquals(HttpStatusCode.OK, client.get("/me") { bearerAuth(phone) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/me") { bearerAuth(laptop) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.login("sam", "correct horse").status)
        assertEquals(HttpStatusCode.OK, client.login("sam", "new password!").status)
    }

    @Test
    fun `too many wrong passwords locks the username for a while`() {
        var now = Instant.parse("2026-12-14T20:00:00Z")
        authTest(LoginThrottle { now }) { client ->
            client.token("sam")
            repeat(LoginThrottle.MAX_FAILURES) { assertEquals(HttpStatusCode.Unauthorized, client.login("sam", "guess $it").status) }
            val locked = client.login("sam", "correct horse")
            assertEquals(HttpStatusCode.TooManyRequests, locked.status, "even the right password waits")

            now = now.plus(16, ChronoUnit.MINUTES)
            assertEquals(HttpStatusCode.OK, client.login("sam", "correct horse").status)
        }
    }

    @Test
    fun `players with tokens can play each other`() = authTest { client ->
        val sam = client.token("sam")
        val alex = client.token("alex", displayName = "Alex")
        val result = client.post("/results") {
            bearerAuth(sam)
            contentType(ContentType.Application.Json)
            setBody(SubmitResultRequest("alex", 1, 0, Instant.now().minus(5, ChronoUnit.MINUTES).toString()))
        }.body<ResultResponse>()
        assertEquals("Alex", result.opponentName)
        val awaiting = client.get("/results/awaiting-me") { bearerAuth(alex) }.body<List<ResultResponse>>()
        assertEquals(listOf(result.id), awaiting.map { it.id })
    }

    @Test
    fun `password hashes verify and are salted`() {
        val a = Passwords.hash("correct horse")
        val b = Passwords.hash("correct horse")
        assertTrue(a.startsWith("\$argon2id\$v=19\$m=19456,t=2,p=1\$"))
        assertNotEquals(a, b)
        assertTrue(Passwords.verify("correct horse", a))
        assertFalse(Passwords.verify("correct horsf", a))
        assertFalse(Passwords.verify("anything", "garbage"))
    }
}
