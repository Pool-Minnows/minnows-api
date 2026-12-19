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
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue


class ApiTest {

    private val db = Db(TestDatabase.dataSource)
    private val worker = RatingWorker(db)

    private val hourAgo = Instant.now().minus(1, ChronoUnit.HOURS)

    @BeforeTest
    fun cleanDatabase() {
        TestDatabase.clean()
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
        assertEquals(RecordResponse(sessionsWon = 1, sessionsLost = 0, sessionsTied = 0, gamesWon = 7, gamesLost = 5), sam.record)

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

        // Wednesday's result is reported, confirmed and rated first...
        val wed = client.submit("sam", "alex", 7, 2, playedAt = wednesday).body<ResultResponse>()
        client.confirm("alex", wed.id)
        worker.recalculateNow()
        // ...then Tuesday's arrives late.
        val tue = client.submit("alex", "sam", 1, 0, playedAt = tuesday).body<ResultResponse>()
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

    // --- Bar sessions -------------------------------------------------------------------

    private suspend fun HttpClient.sessions(player: String): List<SessionResponse> =
        get("/players/$player/sessions") { header("X-Player-Id", player) }.body()

    private suspend fun HttpClient.awaiting(player: String): List<ResultResponse> =
        get("/results/awaiting-me") { header("X-Player-Id", player) }.body()

    @Test
    fun `when both players report the same game it is confirmed automatically`() = apiTest { client ->
        client.register("alex")
        val first = client.submit("sam", "alex", 1, 0)
        assertEquals(HttpStatusCode.Created, first.status)

        // Alex swipes "I lost" for the same game.
        val second = client.submit("alex", "sam", 0, 1)
        assertEquals(HttpStatusCode.OK, second.status)
        val confirmed = second.body<ResultResponse>()
        assertEquals(ResultStatus.CONFIRMED, confirmed.status)
        assertEquals(first.body<ResultResponse>().id, confirmed.id)

        assertEquals(emptyList(), client.awaiting("alex"))
        assertEquals(emptyList(), client.awaiting("sam"))
        worker.recalculateNow()
        assertEquals(1, client.standing("sam").gamesPlayed)
    }

    private suspend fun HttpResponse.error(): String = body<ErrorResponse>().error

    @Test
    fun `one game at a time, no new report until the last one is answered`() = apiTest { client ->
        client.register("alex")
        client.register("jo")
        val first = client.submit("sam", "alex", 1, 0).body<ResultResponse>()

        val again = client.submit("sam", "alex", 1, 0, hourAgo.plus(10, ChronoUnit.MINUTES))
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("Waiting for alex to confirm your last game", again.error())
        // Other opponents aren't held up.
        assertEquals(HttpStatusCode.Created, client.submit("sam", "jo", 1, 0).status)

        client.confirm("alex", first.id)
        assertEquals(HttpStatusCode.Created, client.submit("sam", "alex", 1, 0, hourAgo.plus(10, ChronoUnit.MINUTES)).status)
    }

    @Test
    fun `a conflicting claim is refused until the last game is settled`() = apiTest { client ->
        client.register("alex")
        val samsClaim = client.submit("sam", "alex", 1, 0).body<ResultResponse>()

        // Alex also claims the win.
        val conflict = client.submit("alex", "sam", 1, 0)
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("sam says they won the last game. Confirm or dispute it first.", conflict.error())
        assertEquals(1, client.awaiting("alex").size)
        assertEquals(emptyList(), client.awaiting("sam"))

        client.post("/results/${samsClaim.id}/dispute") { header("X-Player-Id", "alex") }
        assertEquals(HttpStatusCode.Created, client.submit("alex", "sam", 1, 0).status)
    }

    @Test
    fun `the same outcome reported much later is not taken as the same game`() = apiTest { client ->
        client.register("alex")
        client.submit("sam", "alex", 1, 0, playedAt = hourAgo.minus(2, ChronoUnit.HOURS))
        val late = client.submit("alex", "sam", 0, 1, playedAt = hourAgo)
        assertEquals(HttpStatusCode.Conflict, late.status)
        assertEquals("sam says they won the last game. Confirm or dispute it first.", late.error())
    }

    @Test
    fun `a night of single games becomes one session for both players`() = apiTest { client ->
        client.register("alex")
        val start = Instant.now().minus(2, ChronoUnit.HOURS)
        // Sam wins, loses, wins. Both swipe every game, Alex a little later each time.
        listOf(true, false, true).forEachIndexed { i, samWon ->
            val playedAt = start.plus(15L * i, ChronoUnit.MINUTES)
            val mine = if (samWon) 1 else 0
            client.submit("sam", "alex", mine, 1 - mine, playedAt)
            val alexReport = client.submit("alex", "sam", 1 - mine, mine, playedAt.plus(1, ChronoUnit.MINUTES))
            assertEquals(ResultStatus.CONFIRMED, alexReport.body<ResultResponse>().status)
        }
        worker.recalculateNow()

        val samSession = client.sessions("sam").single()
        assertEquals("alex", samSession.opponentId)
        assertEquals(2, samSession.myGames)
        assertEquals(1, samSession.theirGames)
        assertEquals("WON", samSession.outcome)
        assertEquals(3, samSession.games)

        val alexSession = client.sessions("alex").single()
        assertEquals("sam", alexSession.opponentId)
        assertEquals("LOST", alexSession.outcome)

        // The session's rating change is the sum of its games' changes, and zero-sum between the two.
        val samHistory = client.get("/players/sam/history") { header("X-Player-Id", "sam") }.body<List<RatingPointResponse>>()
        assertEquals(samHistory.sumOf { it.after - it.before }, samSession.ratingChange, 1e-9)
        assertTrue(samSession.ratingChange > 0)
        assertEquals(-samSession.ratingChange, alexSession.ratingChange, 1e-9)

        assertEquals(RecordResponse(sessionsWon = 1, sessionsLost = 0, sessionsTied = 0, gamesWon = 2, gamesLost = 1), client.standing("sam").record)
        assertEquals(RecordResponse(sessionsWon = 0, sessionsLost = 1, sessionsTied = 0, gamesWon = 1, gamesLost = 2), client.standing("alex").record)
    }

    @Test
    fun `confirm several at once, all or nothing`() = apiTest { client ->
        client.register("alex")
        client.register("jo")
        // Several unanswered games against one opponent: only possible from before one-game-at-a-time.
        val g1 = client.submit("sam", "alex", 1, 0).body<ResultResponse>()
        val g2 = db.transaction { Results.insert(it, "sam", "alex", 0, 1, hourAgo.plus(10, ChronoUnit.MINUTES)) }
        val joGame = client.submit("sam", "jo", 1, 0).body<ResultResponse>()

        // Alex can't confirm Jo's game, so nothing in the batch is confirmed.
        val mixed = client.post("/results/confirm") {
            header("X-Player-Id", "alex")
            contentType(ContentType.Application.Json)
            setBody(ResolveResultsRequest(listOf(g1.id, joGame.id)))
        }
        assertEquals(HttpStatusCode.Forbidden, mixed.status)
        assertEquals(2, client.awaiting("alex").size)

        val ok = client.post("/results/confirm") {
            header("X-Player-Id", "alex")
            contentType(ContentType.Application.Json)
            setBody(ResolveResultsRequest(listOf(g1.id, g2.id)))
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(listOf(ResultStatus.CONFIRMED, ResultStatus.CONFIRMED), ok.body<List<ResultResponse>>().map { it.status })
        assertEquals(emptyList(), client.awaiting("alex"))
    }

    @Test
    fun `results carry display names`() = apiTest { client ->
        client.get("/results/awaiting-me") { header("X-Player-Id", "alex"); header("X-Player-Name", "Alex P") }
        val result = client.post("/results") {
            header("X-Player-Id", "sam")
            header("X-Player-Name", "Sam G")
            contentType(ContentType.Application.Json)
            setBody(SubmitResultRequest("alex", 1, 0, hourAgo.toString()))
        }.body<ResultResponse>()
        assertEquals("Sam G", result.submittedByName)
        assertEquals("Alex P", result.opponentName)
    }
}
