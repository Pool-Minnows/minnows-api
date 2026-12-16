package com.poolminnows.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasswordResetTest {

    private val db = Db(TestDatabase.dataSource)
    private val worker = RatingWorker(db)

    data class Email(val to: String, val subject: String, val text: String) {
        val code: String get() = Regex("\\b\\d{6}\\b").find(text)!!.value
    }

    private val sent = Channel<Email>(Channel.UNLIMITED)
    private val mailer = Mailer { to, subject, text -> sent.trySend(Email(to, subject, text)) }

    @BeforeTest
    fun cleanDatabase() = TestDatabase.clean()

    private fun resetTest(
        mailer: Mailer? = this.mailer,
        resetThrottle: ResetThrottle = ResetThrottle(),
        block: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) = testApplication {
        application { module(db, worker, AuthMode.PASSWORD, mailer = mailer, resetThrottle = resetThrottle) }
        block(createClient { install(ContentNegotiation) { json() } })
    }

    private suspend fun HttpClient.signup(username: String, email: String? = null) =
        post("/auth/signup") {
            contentType(ContentType.Application.Json)
            setBody(SignupRequest(username, "correct horse", email = email))
        }

    private suspend fun HttpClient.requestReset(username: String) =
        post("/auth/reset") {
            contentType(ContentType.Application.Json)
            setBody(ResetRequest(username))
        }

    private suspend fun HttpClient.reset(username: String, code: String, newPassword: String = "brand new pw") =
        post("/auth/reset/confirm") {
            contentType(ContentType.Application.Json)
            setBody(ResetPasswordRequest(username, code, newPassword))
        }

    private suspend fun HttpClient.login(username: String, password: String) =
        post("/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(username, password))
        }

    private suspend fun nextEmail(): Email = withTimeout(5_000) { sent.receive() }

    private suspend fun noEmail() = assertNull(withTimeoutOrNull(300) { sent.receive() })

    @Test
    fun `a reset code sets a new password and logs out everywhere`() = resetTest { client ->
        val old = client.signup("sam", email = " sam@example.com ").body<AuthResponse>().token

        assertEquals(HttpStatusCode.Accepted, client.requestReset("Sam").status)
        val email = nextEmail()
        assertEquals("sam@example.com", email.to)
        assertTrue(email.text.contains("\"sam\""), email.text)

        val response = client.reset("sam", " ${email.code} ")
        assertEquals(HttpStatusCode.OK, response.status)
        val auth = response.body<AuthResponse>()
        assertEquals("sam", auth.playerId)

        assertEquals(HttpStatusCode.Unauthorized, client.get("/me") { bearerAuth(old) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/me") { bearerAuth(auth.token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.login("sam", "correct horse").status)
        assertEquals(HttpStatusCode.OK, client.login("sam", "brand new pw").status)

        assertEquals(HttpStatusCode.BadRequest, client.reset("sam", email.code).status, "a code works once")
    }

    @Test
    fun `unknown users and users without email get the same answer and no email`() = resetTest { client ->
        client.signup("noemail")
        val unknown = client.requestReset("nobody")
        val noEmail = client.requestReset("noemail")
        assertEquals(HttpStatusCode.Accepted, unknown.status)
        assertEquals(HttpStatusCode.Accepted, noEmail.status)
        assertEquals(unknown.body<ResetRequestedResponse>(), noEmail.body<ResetRequestedResponse>())
        noEmail()
    }

    @Test
    fun `wrong codes count, and five use the code up`() = resetTest { client ->
        client.signup("sam", email = "sam@example.com")
        client.requestReset("sam")
        val code = nextEmail().code
        val wrong = if (code == "000000") "111111" else "000000"

        repeat(ResetCodes.MAX_ATTEMPTS) {
            val response = client.reset("sam", wrong)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("That code is wrong or has expired", response.body<ErrorResponse>().error)
        }
        assertEquals(HttpStatusCode.BadRequest, client.reset("sam", code).status, "even the right code is gone now")
    }

    @Test
    fun `asking again replaces the old code`() = resetTest { client ->
        client.signup("sam", email = "sam@example.com")
        client.requestReset("sam")
        val first = nextEmail().code
        client.requestReset("sam")
        val second = nextEmail().code
        if (first != second) assertEquals(HttpStatusCode.BadRequest, client.reset("sam", first).status)
        assertEquals(HttpStatusCode.OK, client.reset("sam", second).status)
    }

    @Test
    fun `expired codes don't work`() = resetTest { client ->
        client.signup("sam", email = "sam@example.com")
        client.requestReset("sam")
        val code = nextEmail().code
        TestDatabase.dataSource.connection.use {
            it.createStatement().execute("UPDATE password_resets SET expires_at = now() - interval '1 minute'")
        }
        assertEquals(HttpStatusCode.BadRequest, client.reset("sam", code).status)
    }

    @Test
    fun `reset requests are limited per username`() {
        var now = Instant.parse("2026-12-16T20:00:00Z")
        resetTest(resetThrottle = ResetThrottle { now }) { client ->
            repeat(ResetThrottle.MAX_REQUESTS) { assertEquals(HttpStatusCode.Accepted, client.requestReset("nobody").status) }
            assertEquals(HttpStatusCode.TooManyRequests, client.requestReset("nobody").status)
            assertEquals(HttpStatusCode.Accepted, client.requestReset("someone-else").status)
            now = now.plus(61, ChronoUnit.MINUTES)
            assertEquals(HttpStatusCode.Accepted, client.requestReset("nobody").status)
        }
    }

    @Test
    fun `the new password must follow the rules`() = resetTest { client ->
        client.signup("sam", email = "sam@example.com")
        client.requestReset("sam")
        val code = nextEmail().code
        assertEquals(HttpStatusCode.BadRequest, client.reset("sam", code, newPassword = "short").status)
        assertEquals(HttpStatusCode.OK, client.reset("sam", code).status, "a rejected password doesn't use the code up")
    }

    @Test
    fun `without a mail provider reset is unavailable`() = resetTest(mailer = null) { client ->
        assertEquals(HttpStatusCode.ServiceUnavailable, client.requestReset("sam").status)
    }

    @Test
    fun `email is optional, checked, and changing it needs the password`() = resetTest { client ->
        assertEquals(HttpStatusCode.BadRequest, client.signup("bad", email = "not-an-email").status)
        val token = client.signup("sam").body<AuthResponse>().token
        assertNull(client.get("/me") { bearerAuth(token) }.body<ProfileResponse>().email)

        suspend fun setEmail(email: String?, password: String) = client.put("/me/email") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(UpdateEmailRequest(email, password))
        }

        assertEquals(HttpStatusCode.Forbidden, setEmail("sam@example.com", "wrong").status)
        val set = setEmail("sam@example.com", "correct horse")
        assertEquals(HttpStatusCode.OK, set.status)
        assertEquals("sam@example.com", set.body<ProfileResponse>().email)
        assertNotNull(client.get("/me") { bearerAuth(token) }.body<ProfileResponse>().email)

        client.requestReset("sam")
        assertEquals("sam@example.com", nextEmail().to)

        assertNull(setEmail("  ", "correct horse").body<ProfileResponse>().email, "blank removes it")
        client.requestReset("sam")
        noEmail()
    }
}
