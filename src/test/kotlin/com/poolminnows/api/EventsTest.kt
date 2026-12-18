package com.poolminnows.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EventsTest {

    private val db = Db(TestDatabase.dataSource)

    @BeforeTest
    fun cleanDatabase() = TestDatabase.clean()

    private fun eventsTest(block: suspend CoroutineScope.(HttpClient, RatingWorker) -> Unit) = testApplication {
        val events = Events()
        val worker = RatingWorker(db, onRecalculated = events::ratingsChanged)
        application { module(db, worker, AuthMode.DEV, events = events) }
        val client = createClient {
            install(ContentNegotiation) { json() }
            install(SSE)
        }
        for (player in listOf("alex", "sam", "kim")) {
            assertEquals(HttpStatusCode.OK, client.get("/results/awaiting-me") { header("X-Player-Id", player) }.status)
        }
        kotlinx.coroutines.coroutineScope { block(this, client, worker) }
    }

    /** Opens [player]'s stream; event names arrive on the returned channel, heartbeats left out. */
    private fun CoroutineScope.listen(client: HttpClient, player: String): Pair<Job, Channel<String>> {
        val received = Channel<String>(Channel.UNLIMITED)
        val job = launch {
            client.sse("/events", { header("X-Player-Id", player) }) {
                incoming.collect { event -> event.event?.let { received.send(it) } }
            }
        }
        return job to received
    }

    private suspend fun Channel<String>.next() = withTimeout(5_000) { receive() }

    private suspend fun HttpClient.submit(player: String, opponent: String): ResultResponse =
        post("/results") {
            header("X-Player-Id", player)
            contentType(ContentType.Application.Json)
            setBody(SubmitResultRequest(opponent, 1, 0, Instant.now().minus(1, ChronoUnit.HOURS).toString()))
        }.body()

    @Test
    fun `a player hears about their own results and everyone's ratings`() = eventsTest { client, worker ->
        val (job, alex) = listen(client, "alex")
        assertEquals("hello", alex.next())

        val result = client.submit("sam", "alex")
        assertEquals("results", alex.next())

        // Not alex's game: nothing for alex.
        client.submit("sam", "kim")

        client.post("/results/${result.id}/confirm") { header("X-Player-Id", "alex") }
        assertEquals("results", alex.next())
        worker.recalculateNow()
        assertEquals("ratings", alex.next())

        // A new display name shows in the rankings, so everyone re-fetches them.
        client.put("/me") {
            header("X-Player-Id", "kim")
            contentType(ContentType.Application.Json)
            setBody(UpdateProfileRequest("Kimberly"))
        }
        assertEquals("ratings", alex.next())
        assertNull(withTimeoutOrNull(300) { alex.receive() })
        job.cancel()
    }

    @Test
    fun `the submitter hears when their result is disputed`() = eventsTest { client, _ ->
        val (job, sam) = listen(client, "sam")
        assertEquals("hello", sam.next())
        val result = client.submit("sam", "alex")
        assertEquals("results", sam.next())
        client.post("/results/dispute") {
            header("X-Player-Id", "alex")
            contentType(ContentType.Application.Json)
            setBody(ResolveResultsRequest(listOf(result.id)))
        }
        assertEquals("results", sam.next())
        job.cancel()
    }

    @Test
    fun `the stream needs a login`() = eventsTest { client, _ ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/events").status)
    }
}
