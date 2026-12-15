package com.poolminnows.api

import com.poolminnows.rating.MatchResult
import com.poolminnows.rating.PlayerId
import com.poolminnows.rating.PlayerRating
import com.poolminnows.rating.Standings
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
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

    /** Creates a player; false if the id is already taken. */
    fun insert(conn: Connection, id: String, displayName: String): Boolean =
        conn.prepareStatement("INSERT INTO players (id, display_name) VALUES (?, ?) ON CONFLICT (id) DO NOTHING").use {
            it.setString(1, id)
            it.setString(2, displayName)
            it.executeUpdate() == 1
        }

    fun displayName(conn: Connection, id: String): String? =
        conn.prepareStatement("SELECT display_name FROM players WHERE id = ?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    fun setDisplayName(conn: Connection, id: String, displayName: String) {
        conn.prepareStatement("UPDATE players SET display_name = ? WHERE id = ?").use {
            it.setString(1, displayName)
            it.setString(2, id)
            it.executeUpdate()
        }
    }

    fun exists(conn: Connection, id: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM players WHERE id = ?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> rs.next() }
        }

    /**
     * Serializes submissions between two players (in either direction) for the
     * rest of the transaction, so two matching reports can't both miss each other.
     */
    fun lockPair(conn: Connection, a: String, b: String) {
        val key = listOf(a, b).sorted().joinToString("|")
        conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use {
            it.setString(1, key)
            it.execute()
        }
    }
}

object Results {
    private const val SELECT = """
        SELECT r.id, r.submitted_by, sp.display_name AS submitted_by_name, r.opponent, op.display_name AS opponent_name,
               r.submitter_games, r.opponent_games, r.played_at, r.status
        FROM match_results r
        JOIN players sp ON sp.id = r.submitted_by
        JOIN players op ON op.id = r.opponent
    """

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
        return find(conn, id)!!
    }

    fun find(conn: Connection, id: UUID): ResultResponse? =
        conn.prepareStatement("$SELECT WHERE r.id = ?").use {
            it.setObject(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toResult() else null }
        }

    /** Locks the row, so two confirm/dispute calls on one result cannot race. */
    fun findForUpdate(conn: Connection, id: UUID): ResultResponse? =
        conn.prepareStatement("$SELECT WHERE r.id = ? FOR UPDATE OF r").use {
            it.setObject(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toResult() else null }
        }

    /**
     * The opponent's own pending report of the same game, if they made one:
     * submitted by [opponent] against [me], with the mirror-image score, played
     * within [window] of [playedAt]. Oldest first, so a run of games pairs up in order.
     */
    fun findMatchingReport(
        conn: Connection,
        me: String,
        opponent: String,
        myGames: Int,
        opponentGames: Int,
        playedAt: Instant,
        window: Duration,
    ): ResultResponse? =
        conn.prepareStatement(
            """
            $SELECT
            WHERE r.submitted_by = ? AND r.opponent = ? AND r.status = 'PENDING'
              AND r.submitter_games = ? AND r.opponent_games = ?
              AND r.played_at BETWEEN ? AND ?
            ORDER BY r.played_at, r.created_at
            LIMIT 1
            FOR UPDATE OF r
            """,
        ).use {
            it.setString(1, opponent)
            it.setString(2, me)
            it.setInt(3, opponentGames)
            it.setInt(4, myGames)
            it.setTimestamp(5, Timestamp.from(playedAt.minus(window)))
            it.setTimestamp(6, Timestamp.from(playedAt.plus(window)))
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
        list(conn, "r.opponent = ? AND r.status = 'PENDING'", playerId)

    /** Pending results [playerId] submitted that the opponent has not answered yet. */
    fun submittedPendingBy(conn: Connection, playerId: String): List<ResultResponse> =
        list(conn, "r.submitted_by = ? AND r.status = 'PENDING'", playerId)

    fun allConfirmed(conn: Connection): List<MatchResult> =
        conn.prepareStatement(
            """
            SELECT id, submitted_by, opponent, submitter_games, opponent_games, played_at
            FROM match_results WHERE status = 'CONFIRMED' ORDER BY played_at, id
            """,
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
        conn.prepareStatement("$SELECT WHERE $where ORDER BY r.played_at").use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toResult()) } }
        }

    private fun ResultSet.toResult() = ResultResponse(
        id = getString("id"),
        submittedBy = getString("submitted_by"),
        submittedByName = getString("submitted_by_name"),
        opponent = getString("opponent"),
        opponentName = getString("opponent_name"),
        submitterGames = getInt("submitter_games"),
        opponentGames = getInt("opponent_games"),
        playedAt = getTimestamp("played_at").toInstant().toString(),
        status = ResultStatus.valueOf(getString("status")),
    )
}

object Ratings {
    /** Replaces every derived row (ratings, history, sessions) with [standings]. Call inside one transaction. */
    fun replaceAll(conn: Connection, standings: Standings) {
        conn.createStatement().use {
            it.executeUpdate("DELETE FROM sessions")
            it.executeUpdate("DELETE FROM rating_changes")
            it.executeUpdate("DELETE FROM player_ratings")
        }

        conn.prepareStatement(
            """
            INSERT INTO player_ratings (player_id, rating, games_played, sessions_won, sessions_lost, sessions_tied,
                                        games_won, games_lost)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).use { stmt ->
            for (standing in standings.players.values) {
                val record = standing.record
                stmt.setString(1, standing.playerId.value)
                stmt.setDouble(2, standing.rating.value)
                stmt.setInt(3, standing.rating.gamesPlayed)
                stmt.setInt(4, record.sessionsWon)
                stmt.setInt(5, record.sessionsLost)
                stmt.setInt(6, record.sessionsTied)
                stmt.setInt(7, record.gamesWon)
                stmt.setInt(8, record.gamesLost)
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

        conn.prepareStatement(
            """
            INSERT INTO sessions (id, player_a, player_b, games_a, games_b, started_at, ended_at, result_ids)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).use { stmt ->
            for (session in standings.sessions) {
                stmt.setObject(1, UUID.fromString(session.id))
                stmt.setString(2, session.playerA.value)
                stmt.setString(3, session.playerB.value)
                stmt.setInt(4, session.gamesWonA)
                stmt.setInt(5, session.gamesWonB)
                stmt.setTimestamp(6, Timestamp.from(Instant.ofEpochMilli(session.startedAtEpochMillis)))
                stmt.setTimestamp(7, Timestamp.from(Instant.ofEpochMilli(session.endedAtEpochMillis)))
                stmt.setArray(8, conn.createArrayOf("uuid", session.resultIds.map(UUID::fromString).toTypedArray()))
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

    /** [playerId]'s sessions, newest first, each seen from their side. */
    fun sessions(conn: Connection, playerId: String, limit: Int): List<SessionResponse> =
        conn.prepareStatement(
            """
            SELECT s.id, s.started_at, s.ended_at, cardinality(s.result_ids) AS results,
                   CASE WHEN s.player_a = ? THEN s.player_b ELSE s.player_a END AS opponent_id,
                   CASE WHEN s.player_a = ? THEN s.games_a ELSE s.games_b END AS my_games,
                   CASE WHEN s.player_a = ? THEN s.games_b ELSE s.games_a END AS their_games,
                   COALESCE((SELECT SUM(rc.after - rc.before) FROM rating_changes rc
                             WHERE rc.player_id = ? AND rc.match_id = ANY (s.result_ids)), 0) AS rating_change,
                   o.display_name AS opponent_name
            FROM sessions s
            JOIN players o ON o.id = CASE WHEN s.player_a = ? THEN s.player_b ELSE s.player_a END
            WHERE s.player_a = ? OR s.player_b = ?
            ORDER BY s.started_at DESC
            LIMIT ?
            """,
        ).use {
            for (i in 1..7) it.setString(i, playerId)
            it.setInt(8, limit)
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val mine = rs.getInt("my_games")
                        val theirs = rs.getInt("their_games")
                        add(
                            SessionResponse(
                                id = rs.getString("id"),
                                opponentId = rs.getString("opponent_id"),
                                opponentName = rs.getString("opponent_name"),
                                myGames = mine,
                                theirGames = theirs,
                                outcome = when {
                                    mine > theirs -> "WON"
                                    mine < theirs -> "LOST"
                                    else -> "TIED"
                                },
                                startedAt = rs.getTimestamp("started_at").toInstant().toString(),
                                endedAt = rs.getTimestamp("ended_at").toInstant().toString(),
                                games = mine + theirs,
                                ratingChange = rs.getDouble("rating_change"),
                            ),
                        )
                    }
                }
            }
        }

    private const val STANDING_SELECT = """
        SELECT p.id, p.display_name, r.player_id AS rated, r.rating, r.games_played,
               r.sessions_won, r.sessions_lost, r.sessions_tied, r.games_won, r.games_lost
        FROM players p LEFT JOIN player_ratings r ON r.player_id = p.id
    """

    // Unrated columns read as 0 from SQL NULL; the rating falls back to the engine's starting value.
    private fun ResultSet.toStanding() = StandingResponse(
        playerId = getString("id"),
        displayName = getString("display_name"),
        rating = if (getString("rated") == null) PlayerRating().value else getDouble("rating"),
        gamesPlayed = getInt("games_played"),
        record = RecordResponse(
            sessionsWon = getInt("sessions_won"),
            sessionsLost = getInt("sessions_lost"),
            sessionsTied = getInt("sessions_tied"),
            gamesWon = getInt("games_won"),
            gamesLost = getInt("games_lost"),
        ),
    )
}
