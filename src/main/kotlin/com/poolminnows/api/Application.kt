package com.poolminnows.api

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

fun main() {
    val config = AppConfig.fromEnv()
    val dataSource = createDataSource(config.database)
    migrate(dataSource)
    val db = Db(dataSource)
    val worker = RatingWorker(db)

    embeddedServer(Netty, port = config.port) {
        module(db, worker, config.authMode)
        worker.start(this)
    }.start(wait = true)
}

data class PlayerPrincipal(val playerId: String)

private const val DEV_AUTH = "dev"
private val PLAYER_ID = Regex("[A-Za-z0-9_-]{1,64}")
private const val MAX_GAMES = 99
private val MAX_CLOCK_SKEW: Duration = Duration.ofMinutes(5)

/** Two reports of one game count as the same game if played this close together. */
private val REPORT_MATCH_WINDOW: Duration = Duration.ofMinutes(30)
private const val MAX_BATCH = 50

fun Application.module(db: Db, worker: RatingWorker, authMode: AuthMode) {
    val log = LoggerFactory.getLogger("com.poolminnows.api")

    install(CallLogging)
    install(ContentNegotiation) { json() }
    install(StatusPages) {
        exception<ApiError> { call, e -> call.respond(e.status, ErrorResponse(e.message)) }
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("Malformed request body"))
        }
        exception<Throwable> { call, e ->
            log.error("Unhandled error", e)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Internal error"))
        }
    }

    install(Authentication) {
        when (authMode) {
            AuthMode.DEV -> provider(DEV_AUTH) {
                authenticate { context ->
                    val id = context.call.request.headers["X-Player-Id"]
                    if (id == null || !PLAYER_ID.matches(id)) {
                        context.challenge(DEV_AUTH, AuthenticationFailedCause.NoCredentials) { challenge, call ->
                            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid X-Player-Id"))
                            challenge.complete()
                        }
                        return@authenticate
                    }
                    val name = context.call.request.headers["X-Player-Name"]?.take(64) ?: id
                    db.transaction { Players.upsert(it, id, name) }
                    context.principal(PlayerPrincipal(id))
                }
            }
        }
    }

    routing {
        get("/health") { call.respondText("ok") }

        authenticate(DEV_AUTH) {
            // Submit a result. It stays PENDING until the opponent confirms it, unless the
            // opponent already reported the same game: then both reports agree and it's
            // CONFIRMED on the spot (200 instead of 201).
            post("/results") {
                val me = call.playerId()
                val request = call.receive<SubmitResultRequest>()

                if (request.opponentId == me) throw ApiError(HttpStatusCode.BadRequest, "You cannot play yourself")
                if (request.myGames !in 0..MAX_GAMES || request.opponentGames !in 0..MAX_GAMES) {
                    throw ApiError(HttpStatusCode.BadRequest, "Games won must be between 0 and $MAX_GAMES")
                }
                if (request.myGames == request.opponentGames) {
                    throw ApiError(HttpStatusCode.BadRequest, "A result must have a winner")
                }
                val playedAt = try {
                    Instant.parse(request.playedAt)
                } catch (e: DateTimeParseException) {
                    throw ApiError(HttpStatusCode.BadRequest, "playedAt must be an ISO-8601 instant")
                }
                if (playedAt.isAfter(Instant.now().plus(MAX_CLOCK_SKEW))) {
                    throw ApiError(HttpStatusCode.BadRequest, "playedAt is in the future")
                }

                val result = db.transaction { conn ->
                    if (!Players.exists(conn, request.opponentId)) {
                        throw ApiError(HttpStatusCode.NotFound, "Unknown opponent")
                    }
                    Players.lockPair(conn, me, request.opponentId)
                    val theirReport = Results.findMatchingReport(
                        conn, me, request.opponentId, request.myGames, request.opponentGames, playedAt, REPORT_MATCH_WINDOW,
                    )
                    if (theirReport != null) {
                        Results.resolve(conn, UUID.fromString(theirReport.id), ResultStatus.CONFIRMED)
                        theirReport.copy(status = ResultStatus.CONFIRMED)
                    } else {
                        Results.insert(conn, me, request.opponentId, request.myGames, request.opponentGames, playedAt)
                    }
                }
                if (result.status == ResultStatus.CONFIRMED) {
                    worker.requestRecalculation()
                    call.respond(HttpStatusCode.OK, result)
                } else {
                    call.respond(HttpStatusCode.Created, result)
                }
            }

            get("/results/awaiting-me") {
                val me = call.playerId()
                call.respond(db.transaction { Results.awaitingConfirmationBy(it, me) })
            }

            get("/results/submitted") {
                val me = call.playerId()
                call.respond(db.transaction { Results.submittedPendingBy(it, me) })
            }

            post("/results/{id}/confirm") {
                val result = call.resolveAsOpponent(db, listOf(call.parameters["id"]), ResultStatus.CONFIRMED).single()
                worker.requestRecalculation()
                call.respond(result)
            }

            post("/results/{id}/dispute") {
                call.respond(call.resolveAsOpponent(db, listOf(call.parameters["id"]), ResultStatus.DISPUTED).single())
            }

            // Several at once, e.g. "Sam reported 3 games: confirm all". All or nothing.
            post("/results/confirm") {
                val ids = call.receive<ResolveResultsRequest>().resultIds
                val results = call.resolveAsOpponent(db, ids, ResultStatus.CONFIRMED)
                worker.requestRecalculation()
                call.respond(results)
            }

            post("/results/dispute") {
                val ids = call.receive<ResolveResultsRequest>().resultIds
                call.respond(call.resolveAsOpponent(db, ids, ResultStatus.DISPUTED))
            }

            get("/players/{id}") {
                val id = call.parameters["id"]!!
                val standing = db.transaction { Ratings.standing(it, id) }
                    ?: throw ApiError(HttpStatusCode.NotFound, "Unknown player")
                call.respond(standing)
            }

            get("/players/{id}/history") {
                val id = call.parameters["id"]!!
                val history = db.transaction { conn ->
                    if (!Players.exists(conn, id)) throw ApiError(HttpStatusCode.NotFound, "Unknown player")
                    Ratings.history(conn, id)
                }
                call.respond(history)
            }

            get("/players/{id}/sessions") {
                val id = call.parameters["id"]!!
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                val sessions = db.transaction { conn ->
                    if (!Players.exists(conn, id)) throw ApiError(HttpStatusCode.NotFound, "Unknown player")
                    Ratings.sessions(conn, id, limit)
                }
                call.respond(sessions)
            }

            get("/leaderboard") {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                call.respond(db.transaction { Ratings.leaderboard(it, limit) })
            }
        }
    }
}

private fun ApplicationCall.playerId(): String = principal<PlayerPrincipal>()!!.playerId

/**
 * Only the opponent may confirm or dispute, and only while a result is pending.
 * With several ids, every one must pass or none are changed.
 */
private suspend fun ApplicationCall.resolveAsOpponent(db: Db, rawIds: List<String?>, status: ResultStatus): List<ResultResponse> {
    val me = playerId()
    if (rawIds.isEmpty()) throw ApiError(HttpStatusCode.BadRequest, "No results given")
    if (rawIds.size > MAX_BATCH) throw ApiError(HttpStatusCode.BadRequest, "At most $MAX_BATCH results at once")
    val ids = rawIds.map { raw ->
        raw?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ApiError(HttpStatusCode.NotFound, "Unknown result")
    }.distinct()

    return db.transaction { conn ->
        ids.map { id ->
            val result = Results.findForUpdate(conn, id) ?: throw ApiError(HttpStatusCode.NotFound, "Unknown result")
            if (result.opponent != me) {
                throw ApiError(HttpStatusCode.Forbidden, "Only the opponent can confirm or dispute a result")
            }
            if (result.status != ResultStatus.PENDING) {
                throw ApiError(HttpStatusCode.Conflict, "Result is already ${result.status.name.lowercase()}")
            }
            Results.resolve(conn, id, status)
            result.copy(status = status)
        }
    }
}
