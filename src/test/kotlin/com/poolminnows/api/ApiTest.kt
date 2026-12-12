package com.poolminnows.api

import com.poolminnows.rating.MatchResult
import com.poolminnows.rating.PlayerId
import com.poolminnows.rating.RatingReplayer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One embedded Postgres for the whole test run, migrated once. */
private object TestDatabase {
    val dataSource by lazy {
        EmbeddedPostgres.start().postgresDatabase.also { migrate(it) }
    }
}

class ApiTest {

    private val db = Db(TestDatabase.dataSource)
    private val worker = RatingWorker(db)

    private val hourAgo = Instant.now().minus(1, ChronoUnit.HOURS)

    @BeforeTest
    fun cleanDatabase() {
        TestDatabase.dataSource.connection.use {
            it.createStatement().execute("TRUNCATE rating_changes, player_ratings, match_results, players")
        }
    }

    private fun apiTest(block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application { module(db, worker, AuthMode.DEV) }
        val client = createClient { install(ContentNegotiation) { json() } }
        block(client)
    }

    private suspend fun HttpClient.register(player: String) {
        assertEquals(HttpStatusCode.OK, get("/results/awaiting-me") { header("X-Player-Id", player) }.status)
    }

    private suspend fun HttpClient.submit(
        player: String,
        opponent: String,
        myGames: Int,
        opponentGames: Int,
        playedAt: Instant = hourAgo,
    ): HttpResponse = post("/results") {
        header("X-Player-Id", player)
        contentType(ContentType.Application.Json)
        setBody(SubmitResultRequest(opponent, myGames, opponentGames, playedAt.toString()))
    }

    private suspend fun HttpClient.confirm(player: String, resultId: String) =
        post("/results/$resultId/confirm") { header("X-Player-Id", player) }

    private suspend fun HttpClient.standing(player: String): StandingResponse =
        get("/players/$player") { header("X-Player-Id", player) }.body()

    @Test
    fun `health check needs no login`() = apiTest { client ->
        assertEquals("ok", client.get("/health").bodyAsText())
    }

    @Test
    fun `requests without a player id are rejected`() = apiTest { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/leaderboard").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/leaderboard") { header("X-Player-Id", "bad id!") }.status,
        )
    }

    @Test
    fun `submit, confirm and recalculate updates ratings, records and history`() = apiTest { client ->
        client.register("alex")
        val submitted = client.submit("sam", "alex", myGames = 7, opponentGames = 5)
        assertEquals(HttpStatusCode.Created, submitted.status)
        val result = submitted.body<ResultResponse>()
        assertEquals(ResultStatus.PENDING, result.status)

        val samWaiting: List<ResultResponse> = client.get("/results/submitted") { header("X-Player-Id", "sam") }.body()
        val alexInbox: List<ResultResponse> = client.get("/results/awaiting-me") { header("X-Player-Id", "alex") }.body()
        assertEquals(listOf(result.id), samWaiting.map { it.id })
        assertEquals(listOf(result.id), alexInbox.map { it.id })

        // Pending results do not count.
        worker.recalculateNow()
        assertEquals(1200.0, client.standing("sam").rating)

        val confirmed = client.confirm("alex", result.id)
        assertEquals(HttpStatusCode.OK, confirmed.status)
        assertEquals(ResultStatus.CONFIRMED, confirmed.body<ResultResponse>().status)
        worker.recalculateNow()

        val sam = client.standing("sam")
        val alex = client.standing("alex")
        assertEquals(1216.0, sam.rating, 1e-9) // provisional K=16, one game over expectation
        assertEquals(1184.0, alex.rating, 1e-9)
        assertEquals(12, sam.gamesPlayed)
        assertEquals(RecordResponse(0, 0, 1, 0, 7, 5), sam.record)

        val history: List<RatingPointResponse> = client.get("/players/sam/history") { header("X-Player-Id", "sam") }.body()
        assertEquals(listOf(Triple(result.id, 1200.0, 1216.0)), history.map { Triple(it.matchId, it.before, it.after) })

        val leaderboard: List<StandingResponse> = client.get("/leaderboard") { header("X-Player-Id", "sam") }.body()
        assertEquals(listOf("sam", "alex"), leaderboard.map { it.playerId })
    }

    @Test
    fun `only the opponent can confirm`() = apiTest { client ->
        client.register("alex")
        client.register("jo")
        val result = client.submit("sam", "alex", 1, 0).body<ResultResponse>()

        assertEquals(HttpStatusCode.Forbidden, client.confirm("sam", result.id).status)
        assertEquals(HttpStatusCode.Forbidden, client.confirm("jo", result.id).status)
        assertEquals(HttpStatusCode.NotFound, client.confirm("alex", "not-a-uuid").status)
        assertEquals(HttpStatusCode.OK, client.confirm("alex", result.id).status)
        assertEquals(HttpStatusCode.Conflict, client.confirm("alex", result.id).status)
    }

    @Test
    fun `disputed results never count`() = apiTest { client ->
        client.register("alex")
        val result = client.submit("sam", "alex", 1, 0).body<ResultResponse>()

        val disputed = client.post("/results/${result.id}/dispute") { header("X-Player-Id", "alex") }
        assertEquals(ResultStatus.DISPUTED, disputed.body<ResultResponse>().status)
        assertEquals(HttpStatusCode.Conflict, client.confirm("alex", result.id).status)

        worker.recalculateNow()
        assertEquals(1200.0, client.standing("sam").rating)
        val leaderboard: List<StandingResponse> = client.get("/leaderboard") { header("X-Player-Id", "sam") }.body()
        assertEquals(emptyList(), leaderboard)
    }

    @Test
    fun `late confirmations are rated in played order`() = apiTest { client ->
        client.register("alex")
        val tuesday = Instant.now().minus(3, ChronoUnit.DAYS)
        val wednesday = Instant.now().minus(2, ChronoUnit.DAYS)

        val wed = client.submit("sam", "alex", 7, 2, playedAt = wednesday).body<ResultResponse>()
        val tue = client.submit("alex", "sam", 1, 0, playedAt = tuesday).body<ResultResponse>()

        // Wednesday's result is confirmed and rated first...
        client.confirm("alex", wed.id)
        worker.recalculateNow()
        // ...then Tuesday's arrives late.
        client.confirm("sam", tue.id)
        worker.recalculateNow()

        val expected = RatingReplayer().replay(
            listOf(
                MatchResult(tue.id, PlayerId("alex"), PlayerId("sam"), 1, 0, tuesday.toEpochMilli()),
                MatchResult(wed.id, PlayerId("sam"), PlayerId("alex"), 7, 2, wednesday.toEpochMilli()),
            ),
        )
        assertEquals(expected[PlayerId("sam")].rating.value, client.standing("sam").rating, 1e-9)

        val history: List<RatingPointResponse> = client.get("/players/sam/history") { header("X-Player-Id", "sam") }.body()
        assertEquals(listOf(tue.id, wed.id), history.map { it.matchId })
    }

    @Test
    fun `invalid submissions are rejected`() = apiTest { client ->
        client.register("alex")

        assertEquals(HttpStatusCode.BadRequest, client.submit("sam", "sam", 1, 0).status)
        assertEquals(HttpStatusCode.BadRequest, client.submit("sam", "alex", 3, 3).status)
        assertEquals(HttpStatusCode.BadRequest, client.submit("sam", "alex", -1, 3).status)
        assertEquals(HttpStatusCode.BadRequest, client.submit("sam", "alex", 1, 0, playedAt = Instant.now().plus(1, ChronoUnit.DAYS)).status)
        assertEquals(HttpStatusCode.NotFound, client.submit("sam", "nobody", 1, 0).status)

        val malformed = client.post("/results") {
            header("X-Player-Id", "sam")
            contentType(ContentType.Application.Json)
            setBody("""{"opponentId": "alex"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)

        val badDate = client.post("/results") {
            header("X-Player-Id", "sam")
            contentType(ContentType.Application.Json)
            setBody("""{"opponentId": "alex", "myGames": 1, "opponentGames": 0, "playedAt": "yesterday"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badDate.status)
        assertTrue(badDate.bodyAsText().contains("ISO-8601"))
    }
}
