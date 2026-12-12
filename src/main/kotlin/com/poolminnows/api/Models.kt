package com.poolminnows.api

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable

enum class ResultStatus { PENDING, CONFIRMED, DISPUTED }

/** A thrown ApiError becomes a JSON error response with [status]. */
class ApiError(val status: HttpStatusCode, override val message: String) : RuntimeException(message)

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class SubmitResultRequest(
    val opponentId: String,
    val myGames: Int,
    val opponentGames: Int,
    /** ISO-8601 instant, e.g. 2026-12-12T21:30:00Z. */
    val playedAt: String,
)

@Serializable
data class ResultResponse(
    val id: String,
    val submittedBy: String,
    val opponent: String,
    val submitterGames: Int,
    val opponentGames: Int,
    val playedAt: String,
    val status: ResultStatus,
)

@Serializable
data class RecordResponse(
    val singleGamesWon: Int,
    val singleGamesLost: Int,
    val matchesWon: Int,
    val matchesLost: Int,
    val gamesWon: Int,
    val gamesLost: Int,
)

@Serializable
data class StandingResponse(
    val playerId: String,
    val displayName: String,
    val rating: Double,
    val gamesPlayed: Int,
    val record: RecordResponse,
)

@Serializable
data class RatingPointResponse(
    val matchId: String,
    val playedAt: String,
    val before: Double,
    val after: Double,
)
