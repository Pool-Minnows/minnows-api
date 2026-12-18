package com.poolminnows.api

import com.poolminnows.rating.RatingReplayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Rebuilds all ratings from confirmed results.
 *
 * Requests are conflated: ten confirmations in a burst cause one or two
 * replays, not ten. A mutex ensures two replays never run at once.
 */
class RatingWorker(
    private val db: Db,
    private val replayer: RatingReplayer = RatingReplayer(),
    /** Told after every replay, so live clients can re-fetch ratings. */
    private val onRecalculated: () -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(RatingWorker::class.java)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val mutex = Mutex()

    /** Starts the background loop, with one replay up front to catch anything missed while down. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        requestRecalculation()
        for (request in requests) {
            try {
                recalculateNow()
            } catch (e: Exception) {
                log.error("Rating recalculation failed", e)
            }
        }
    }

    private companion object {
        const val REPLAY_LOCK_ID = 7_235_001L
    }

    fun requestRecalculation() {
        requests.trySend(Unit)
    }

    suspend fun recalculateNow() = mutex.withLock {
        db.transaction { conn ->
            // Guards against overlapping replays if more than one API instance is ever running.
            conn.createStatement().use { it.execute("SELECT pg_advisory_xact_lock($REPLAY_LOCK_ID)") }
            val results = Results.allConfirmed(conn)
            Ratings.replaceAll(conn, replayer.replay(results))
            log.info("Recalculated ratings from {} confirmed results", results.size)
        }
        onRecalculated()
    }
}
