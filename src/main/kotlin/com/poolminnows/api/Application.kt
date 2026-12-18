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
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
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
    val events = Events()
    val worker = RatingWorker(db, onRecalculated = events::ratingsChanged)

    embeddedServer(Netty, port = config.port) {
        module(db, worker, config.authMode, mailer = config.mailer, events = events)
        worker.start(this)
    }.start(wait = true)
}

/** The logged-in player, and the token they used (null with dev auth). */
data class PlayerPrincipal(val playerId: String, val token: String? = null)

private const val PLAYER_AUTH = "player"
private val PLAYER_ID = Regex("[A-Za-z0-9_-]{1,64}")
private const val MAX_GAMES = 99
private val MAX_CLOCK_SKEW: Duration = Duration.ofMinutes(5)

/** Two reports of one game count as the same game if played this close together. */
private val REPORT_MATCH_WINDOW: Duration = Duration.ofMinutes(30)
private const val MAX_BATCH = 50

/** Keeps idle live streams open through Cloudflare and proxies, which drop silent connections. */
private val HEARTBEAT = 15.seconds

/** How often a live stream checks its login is still valid (not logged out or reset). */
private val STREAM_TOKEN_RECHECK = 1.minutes

fun Application.module(
    db: Db,
    worker: RatingWorker,
    authMode: AuthMode,
    throttle: LoginThrottle = LoginThrottle(),
    mailer: Mailer? = null,
    resetThrottle: ResetThrottle = ResetThrottle(),
    events: Events = Events(),
) {
    val log = LoggerFactory.getLogger("com.poolminnows.api")

    install(CallLogging)
    install(ContentNegotiation) { json() }
    install(SSE)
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
        provider(PLAYER_AUTH) {
            authenticate { context ->
                val call = context.call
                val bearer = call.request.headers["Authorization"]
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(7)?.trim()
                val principal = when {
                    bearer != null -> db.transaction { Tokens.playerFor(it, bearer) }?.let { PlayerPrincipal(it, bearer) }
                    authMode == AuthMode.DEV -> call.request.headers["X-Player-Id"]?.takeIf { PLAYER_ID.matches(it) }?.let { id ->
                        val name = call.request.headers["X-Player-Name"]?.take(64) ?: id
                        db.transaction { Players.upsert(it, id, name) }
                        PlayerPrincipal(id)
                    }
                    else -> null
                }
                if (principal == null) {
                    context.challenge(PLAYER_AUTH, AuthenticationFailedCause.InvalidCredentials) { challenge, c ->
                        c.respond(HttpStatusCode.Unauthorized, ErrorResponse("Not logged in"))
                        challenge.complete()
                    }
                } else {
                    context.principal(principal)
                }
            }
        }
    }

    routing {
        get("/health") { call.respondText("ok") }

        post("/auth/signup") {
            val request = call.receive<SignupRequest>()
            val username = normalizeUsername(request.username)
            if (!USERNAME.matches(username)) {
                throw ApiError(HttpStatusCode.BadRequest, "Username must be 3-32 letters, numbers, - or _")
            }
            checkPasswordRules(request.password)
            val displayName = validDisplayName(request.displayName, fallback = username)
            val email = normalizeEmail(request.email)
            val hash = withContext(Dispatchers.Default) { Passwords.hash(request.password) }
            val token = db.transaction { conn ->
                if (!Players.insert(conn, username, displayName)) {
                    throw ApiError(HttpStatusCode.Conflict, "That username is taken")
                }
                Accounts.create(conn, username, hash, email)
                Tokens.create(conn, username)
            }
            call.respond(HttpStatusCode.Created, AuthResponse(token, username, displayName))
        }

        post("/auth/login") {
            val request = call.receive<LoginRequest>()
            val username = normalizeUsername(request.username)
            if (throttle.isLocked(username)) {
                throw ApiError(HttpStatusCode.TooManyRequests, "Too many wrong passwords. Try again in 15 minutes.")
            }
            val stored = db.transaction { Accounts.passwordHash(it, username) }
            val ok = withContext(Dispatchers.Default) {
                // Check against a decoy for unknown usernames so the response time doesn't reveal which exist.
                Passwords.verify(request.password.take(MAX_PASSWORD), stored ?: Passwords.decoy) && stored != null
            }
            if (!ok) {
                throttle.recordFailure(username)
                throw ApiError(HttpStatusCode.Unauthorized, "Wrong username or password")
            }
            throttle.clear(username)
            val response = db.transaction { conn ->
                AuthResponse(Tokens.create(conn, username), username, Players.displayName(conn, username)!!)
            }
            call.respond(response)
        }

        // Emails a reset code. The answer is the same whether or not the account exists or has an
        // email, and the email is sent in the background so the timing doesn't tell either.
        post("/auth/reset") {
            val sender = mailer ?: throw ApiError(HttpStatusCode.ServiceUnavailable, "Password reset isn't set up on this server")
            val username = normalizeUsername(call.receive<ResetRequest>().username)
            if (!resetThrottle.tryAcquire(username)) {
                throw ApiError(HttpStatusCode.TooManyRequests, "Too many reset requests. Try again in an hour.")
            }
            val toSend = db.transaction { conn ->
                Accounts.email(conn, username)?.let { email -> email to ResetCodes.create(conn, username) }
            }
            if (toSend != null) {
                val (email, code) = toSend
                call.application.launch(Dispatchers.IO) {
                    runCatching { sender.send(email, "Your Minnows reset code", resetEmailText(username, code)) }
                        .onFailure { log.error("Couldn't send the reset email for {}", username, it) }
                }
            }
            call.respond(
                HttpStatusCode.Accepted,
                ResetRequestedResponse("If that account has an email address, we've sent it a code."),
            )
        }

        post("/auth/reset/confirm") {
            val request = call.receive<ResetPasswordRequest>()
            val username = normalizeUsername(request.username)
            checkPasswordRules(request.newPassword)
            // Its own transaction, so a wrong guess is counted even though the request fails.
            val ok = db.transaction { ResetCodes.consume(it, username, request.code.trim()) }
            if (!ok) throw ApiError(HttpStatusCode.BadRequest, "That code is wrong or has expired")
            val hash = withContext(Dispatchers.Default) { Passwords.hash(request.newPassword) }
            val response = db.transaction { conn ->
                Accounts.setPassword(conn, username, hash)
                Tokens.revokeAll(conn, username)
                AuthResponse(Tokens.create(conn, username), username, Players.displayName(conn, username)!!)
            }
            throttle.clear(username)
            call.respond(response)
        }

        authenticate(PLAYER_AUTH) {
            post("/auth/logout") {
                call.principal<PlayerPrincipal>()!!.token?.let { token -> db.transaction { Tokens.revoke(it, token) } }
                call.respond(HttpStatusCode.NoContent)
            }

            get("/me") {
                val me = call.playerId()
                call.respond(db.transaction { profile(it, me) })
            }

            put("/me") {
                val me = call.playerId()
                val displayName = validDisplayName(call.receive<UpdateProfileRequest>().displayName, fallback = me)
                call.respond(db.transaction { Players.setDisplayName(it, me, displayName); profile(it, me) })
                events.ratingsChanged() // the name shows in rankings and in opponents' sessions
            }

            // Needs the password: whoever controls the email can reset the password.
            put("/me/email") {
                val me = call.playerId()
                val request = call.receive<UpdateEmailRequest>()
                val email = normalizeEmail(request.email)
                val stored = db.transaction { Accounts.passwordHash(it, me) }
                    ?: throw ApiError(HttpStatusCode.BadRequest, "This player has no password")
                val ok = withContext(Dispatchers.Default) { Passwords.verify(request.currentPassword.take(MAX_PASSWORD), stored) }
                if (!ok) throw ApiError(HttpStatusCode.Forbidden, "Current password is wrong")
                call.respond(db.transaction { Accounts.setEmail(it, me, email); profile(it, me) })
            }

            // Logs out every other device, so a changed password locks out whoever knew the old one.
            post("/me/password") {
                val principal = call.principal<PlayerPrincipal>()!!
                val token = principal.token ?: throw ApiError(HttpStatusCode.BadRequest, "Log in with a password first")
                val request = call.receive<ChangePasswordRequest>()
                checkPasswordRules(request.newPassword)
                val stored = db.transaction { Accounts.passwordHash(it, principal.playerId) }
                    ?: throw ApiError(HttpStatusCode.BadRequest, "This player has no password")
                val ok = withContext(Dispatchers.Default) { Passwords.verify(request.currentPassword.take(MAX_PASSWORD), stored) }
                if (!ok) throw ApiError(HttpStatusCode.Forbidden, "Current password is wrong")
                val hash = withContext(Dispatchers.Default) { Passwords.hash(request.newPassword) }
                db.transaction { conn ->
                    Accounts.setPassword(conn, principal.playerId, hash)
                    Tokens.revokeOthers(conn, principal.playerId, token)
                }
                call.respond(HttpStatusCode.NoContent)
            }

            // Submit a result. It stays PENDING until the opponent confirms it, unless the
            // opponent already reported the same game: then both reports agree and it's
            // CONFIRMED on the spot (200 instead of 201).
            //
            // One game at a time: while a result between the two is unanswered, neither can
            // report another (409), except the opponent agreeing with it, which confirms it.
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
                    val pending = Results.pendingBetween(conn, me, request.opponentId)
                    pending.firstOrNull { it.submittedBy == me }?.let { mine ->
                        throw ApiError(HttpStatusCode.Conflict, "Waiting for ${mine.opponentName} to confirm your last game")
                    }
                    val theirs = pending.firstOrNull()
                    when {
                        theirs == null ->
                            Results.insert(conn, me, request.opponentId, request.myGames, request.opponentGames, playedAt)
                        theirs.agreesWith(request, playedAt) -> {
                            Results.resolve(conn, UUID.fromString(theirs.id), ResultStatus.CONFIRMED)
                            theirs.copy(status = ResultStatus.CONFIRMED)
                        }
                        else -> throw ApiError(
                            HttpStatusCode.Conflict,
                            "${theirs.submittedByName} ${theirs.claim()}. Confirm or dispute it first.",
                        )
                    }
                }
                events.resultsChanged(me, request.opponentId)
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
                events.resultsChanged(result.opponent, result.submittedBy)
                worker.requestRecalculation()
                call.respond(result)
            }

            post("/results/{id}/dispute") {
                val result = call.resolveAsOpponent(db, listOf(call.parameters["id"]), ResultStatus.DISPUTED).single()
                events.resultsChanged(result.opponent, result.submittedBy)
                call.respond(result)
            }

            // Several at once, e.g. "Sam reported 3 games: confirm all". All or nothing.
            post("/results/confirm") {
                val ids = call.receive<ResolveResultsRequest>().resultIds
                val results = call.resolveAsOpponent(db, ids, ResultStatus.CONFIRMED)
                events.resultsChanged(call.playerId(), *results.map { it.submittedBy }.toTypedArray())
                worker.requestRecalculation()
                call.respond(results)
            }

            post("/results/dispute") {
                val ids = call.receive<ResolveResultsRequest>().resultIds
                val results = call.resolveAsOpponent(db, ids, ResultStatus.DISPUTED)
                events.resultsChanged(call.playerId(), *results.map { it.submittedBy }.toTypedArray())
                call.respond(results)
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

            // Live updates: Server-Sent Events naming what changed ("results" or "ratings"),
            // for the app to re-fetch. "hello" comes first, once the stream is listening:
            // re-fetch everything then, since events sent while disconnected were missed.
            sse("/events") {
                val principal = call.principal<PlayerPrincipal>()!!
                heartbeat {
                    period = HEARTBEAT
                    event = ServerSentEvent(comments = "heartbeat")
                }
                coroutineScope {
                    val stream = launch {
                        events.forPlayer(principal.playerId, onSubscribed = { send(ServerSentEvent("connected", event = "hello")) })
                            .collect { send(ServerSentEvent(it.type.wireName, event = it.type.wireName)) }
                    }
                    // Ends the stream once its login stops working; the app then gets a 401 when it reconnects.
                    val token = principal.token ?: return@coroutineScope
                    while (stream.isActive) {
                        delay(STREAM_TOKEN_RECHECK)
                        if (db.transaction { Tokens.playerFor(it, token) } == null) stream.cancel()
                    }
                }
            }

            get("/leaderboard") {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                call.respond(db.transaction { Ratings.leaderboard(it, limit) })
            }
        }
    }
}

private fun profile(conn: java.sql.Connection, playerId: String) =
    ProfileResponse(playerId, Players.displayName(conn, playerId)!!, Accounts.email(conn, playerId))

/** [this] is the opponent's report; does [request] describe the same game from the other side? */
private fun ResultResponse.agreesWith(request: SubmitResultRequest, playedAt: Instant): Boolean =
    submitterGames == request.opponentGames && opponentGames == request.myGames &&
        Duration.between(Instant.parse(this.playedAt), playedAt).abs() <= REPORT_MATCH_WINDOW

/** The opponent's report as the other player would hear it, e.g. "says they won the last game". */
private fun ResultResponse.claim(): String = when {
    submitterGames + opponentGames != 1 -> "reported a $submitterGames–$opponentGames result against you"
    submitterGames == 1 -> "says they won the last game"
    else -> "says you won the last game"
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
