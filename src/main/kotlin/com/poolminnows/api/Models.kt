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
    val submittedByName: String,
    val opponent: String,
    val opponentName: String,
    val submitterGames: Int,
    val opponentGames: Int,
    val playedAt: String,
    val status: ResultStatus,
)

/** Confirm or dispute several results at once, e.g. a whole night against one opponent. */
@Serializable
data class ResolveResultsRequest(val resultIds: List<String>)

@Serializable
data class RecordResponse(
    val sessionsWon: Int,
    val sessionsLost: Int,
    val sessionsTied: Int,
    val gamesWon: Int,
    val gamesLost: Int,
)

/** A run of games against one opponent, from the requesting player's side. */
@Serializable
data class SessionResponse(
    val id: String,
    val opponentId: String,
    val opponentName: String,
    val myGames: Int,
    val theirGames: Int,
    val outcome: String,
    val startedAt: String,
    val endedAt: String,
    val games: Int,
    /** How much this player's rating moved over the session's games. */
    val ratingChange: Double = 0.0,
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

@Serializable
data class SignupRequest(
    val username: String,
    val password: String,
    val displayName: String? = null,
    /** Optional; only used to send password reset codes. */
    val email: String? = null,
)

@Serializable
data class LoginRequest(val username: String, val password: String)

/** A new login: the app keeps [token] and sends it as `Authorization: Bearer <token>`. */
@Serializable
data class AuthResponse(val token: String, val playerId: String, val displayName: String)

@Serializable
data class ProfileResponse(val playerId: String, val displayName: String, val email: String? = null)

@Serializable
data class UpdateProfileRequest(val displayName: String)

@Serializable
data class ChangePasswordRequest(val currentPassword: String, val newPassword: String)

/** Set or remove (null or blank) the reset email. Needs the password, since the email can take over the account. */
@Serializable
data class UpdateEmailRequest(val email: String?, val currentPassword: String)

/** Ask for a reset code to be emailed to the account's address. */
@Serializable
data class ResetRequest(val username: String)

@Serializable
data class ResetRequestedResponse(val message: String)

/** Set a new password with an emailed code. Logs out every device, then logs this one in. */
@Serializable
data class ResetPasswordRequest(val username: String, val code: String, val newPassword: String)
