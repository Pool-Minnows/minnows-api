package com.poolminnows.api

import com.poolminnows.rating.MatchResult
import com.poolminnows.rating.PlayerId
import com.poolminnows.rating.PlayerRating
import com.poolminnows.rating.Standings
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

object Players {
    fun upsert(conn: Connection, id: String, displayName: String) {
        conn.prepareStatement(
            """
            INSERT INTO players (id, display_name) VALUES (?, ?)
            ON CONFLICT (id) DO UPDATE SET display_name = EXCLUDED.display_name
            """,
        ).use {
            it.setString(1, id)
            it.setString(2, displayName)
            it.executeUpdate()
        }
    }

    fun exists(conn: Connection, id: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM players WHERE id = ?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> rs.next() }
        }
}

object Results {
    private const val COLUMNS = "id, submitted_by, opponent, submitter_games, opponent_games, played_at, status"

    fun insert(
        conn: Connection,
        submittedBy: String,
        opponent: String,
        submitterGames: Int,
        opponentGames: Int,
        playedAt: Instant,
    ): ResultResponse {
        val id = UUID.randomUUID()
        conn.prepareStatement(
            """
            INSERT INTO match_results (id, submitted_by, opponent, submitter_games, opponent_games, played_at, status)
            VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
            """,
        ).use {
            it.setObject(1, id)
            it.setString(2, submittedBy)
            it.setString(3, opponent)
            it.setInt(4, submitterGames)
            it.setInt(5, opponentGames)
            it.setTimestamp(6, Timestamp.from(playedAt))
            it.executeUpdate()
        }
        return ResultResponse(
            id = id.toString(),
            submittedBy = submittedBy,
            opponent = opponent,
            submitterGames = submitterGames,
            opponentGames = opponentGames,
            playedAt = playedAt.toString(),
            status = ResultStatus.PENDING,
        )
    }

    /** Locks the row, so two confirm/dispute calls on one result cannot race. */
    fun findForUpdate(conn: Connection, id: UUID): ResultResponse? =
        conn.prepareStatement("SELECT $COLUMNS FROM match_results WHERE id = ? FOR UPDATE").use {
            it.setObject(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toResult() else null }
        }

    fun resolve(conn: Connection, id: UUID, status: ResultStatus) {
        conn.prepareStatement("UPDATE match_results SET status = ?, resolved_at = now() WHERE id = ?").use {
            it.setString(1, status.name)
            it.setObject(2, id)
            it.executeUpdate()
        }
    }

    /** Pending results someone else submitted that [playerId] must confirm or dispute. */
    fun awaitingConfirmationBy(conn: Connection, playerId: String): List<ResultResponse> =
        list(conn, "opponent = ? AND status = 'PENDING'", playerId)

    /** Pending results [playerId] submitted that the opponent has not answered yet. */
    fun submittedPendingBy(conn: Connection, playerId: String): List<ResultResponse> =
        list(conn, "submitted_by = ? AND status = 'PENDING'", playerId)

    fun allConfirmed(conn: Connection): List<MatchResult> =
        conn.prepareStatement(
            "SELECT $COLUMNS FROM match_results WHERE status = 'CONFIRMED' ORDER BY played_at, id",
        ).use {
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            MatchResult(
                                id = rs.getString("id"),
                                playerA = PlayerId(rs.getString("submitted_by")),
                                playerB = PlayerId(rs.getString("opponent")),
                                gamesWonA = rs.getInt("submitter_games"),
                                gamesWonB = rs.getInt("opponent_games"),
                                playedAtEpochMillis = rs.getTimestamp("played_at").toInstant().toEpochMilli(),
                            ),
                        )
                    }
                }
            }
        }

    private fun list(conn: Connection, where: String, playerId: String): List<ResultResponse> =
        conn.prepareStatement("SELECT $COLUMNS FROM match_results WHERE $where ORDER BY played_at DESC").use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toResult()) } }
        }

    private fun ResultSet.toResult() = ResultResponse(
        id = getString("id"),
        submittedBy = getString("submitted_by"),
        opponent = getString("opponent"),
        submitterGames = getInt("submitter_games"),
        opponentGames = getInt("opponent_games"),
        playedAt = getTimestamp("played_at").toInstant().toString(),
        status = ResultStatus.valueOf(getString("status")),
    )
}

object Ratings {
    /** Replaces every derived rating row with [standings]. Call inside one transaction. */
    fun replaceAll(conn: Connection, standings: Standings) {
        conn.createStatement().use {
            it.executeUpdate("DELETE FROM rating_changes")
            it.executeUpdate("DELETE FROM player_ratings")
        }

        conn.prepareStatement(
            """
            INSERT INTO player_ratings (player_id, rating, games_played, single_games_won, single_games_lost,
                                        matches_won, matches_lost, games_won, games_lost)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).use { stmt ->
            for (standing in standings.players.values) {
                val record = standing.record
                stmt.setString(1, standing.playerId.value)
                stmt.setDouble(2, standing.rating.value)
                stmt.setInt(3, standing.rating.gamesPlayed)
                stmt.setInt(4, record.singleGamesWon)
                stmt.setInt(5, record.singleGamesLost)
                stmt.setInt(6, record.matchesWon)
                stmt.setInt(7, record.matchesLost)
                stmt.setInt(8, record.gamesWon)
                stmt.setInt(9, record.gamesLost)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }

        conn.prepareStatement(
            "INSERT INTO rating_changes (match_id, player_id, seq, played_at, before, after) VALUES (?, ?, ?, ?, ?, ?)",
        ).use { stmt ->
            standings.changes.forEachIndexed { seq, change ->
                stmt.setObject(1, UUID.fromString(change.matchId))
                stmt.setString(2, change.playerId.value)
                stmt.setInt(3, seq)
                stmt.setTimestamp(4, Timestamp.from(Instant.ofEpochMilli(change.playedAtEpochMillis)))
                stmt.setDouble(5, change.before)
                stmt.setDouble(6, change.after)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    /** Null if the player does not exist. A player with no confirmed results gets the starting rating. */
    fun standing(conn: Connection, playerId: String): StandingResponse? =
        conn.prepareStatement("$STANDING_SELECT WHERE p.id = ?").use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> if (rs.next()) rs.toStanding() else null }
        }

    /** Only players with at least one confirmed result. */
    fun leaderboard(conn: Connection, limit: Int): List<StandingResponse> =
        conn.prepareStatement(
            "$STANDING_SELECT WHERE r.player_id IS NOT NULL ORDER BY r.rating DESC, r.games_played DESC, p.id LIMIT ?",
        ).use {
            it.setInt(1, limit)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toStanding()) } }
        }

    fun history(conn: Connection, playerId: String): List<RatingPointResponse> =
        conn.prepareStatement(
            "SELECT match_id, played_at, before, after FROM rating_changes WHERE player_id = ? ORDER BY seq",
        ).use {
            it.setString(1, playerId)
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            RatingPointResponse(
                                matchId = rs.getString("match_id"),
                                playedAt = rs.getTimestamp("played_at").toInstant().toString(),
                                before = rs.getDouble("before"),
                                after = rs.getDouble("after"),
                            ),
                        )
                    }
                }
            }
        }

    private const val STANDING_SELECT = """
        SELECT p.id, p.display_name, r.player_id AS rated, r.rating, r.games_played,
               r.single_games_won, r.single_games_lost, r.matches_won, r.matches_lost, r.games_won, r.games_lost
        FROM players p LEFT JOIN player_ratings r ON r.player_id = p.id
    """

    // Unrated columns read as 0 from SQL NULL; the rating falls back to the engine's starting value.
    private fun ResultSet.toStanding() = StandingResponse(
        playerId = getString("id"),
        displayName = getString("display_name"),
        rating = if (getString("rated") == null) PlayerRating().value else getDouble("rating"),
        gamesPlayed = getInt("games_played"),
        record = RecordResponse(
            singleGamesWon = getInt("single_games_won"),
            singleGamesLost = getInt("single_games_lost"),
            matchesWon = getInt("matches_won"),
            matchesLost = getInt("matches_lost"),
            gamesWon = getInt("games_won"),
            gamesLost = getInt("games_lost"),
        ),
    )
}
