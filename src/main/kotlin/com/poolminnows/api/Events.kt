package com.poolminnows.api

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onSubscription

/**
 * What a live client should re-fetch. Events carry no data, only "this changed",
 * so the stream can never show a player something the REST endpoints wouldn't.
 */
enum class EventType(val wireName: String) {
    /** Your pending results changed: someone reported a game against you, or answered one of yours. */
    RESULTS("results"),

    /** Ratings, sessions or names changed: re-fetch the rankings and your own standing. */
    RATINGS("ratings"),
}

/** [players] are who it concerns; null means everyone. */
data class Event(val type: EventType, val players: Set<String>? = null)

/**
 * Fan-out of change notifications to open `/events` streams. In memory, which is
 * fine while the API runs as a single instance; with more than one it would need
 * Postgres LISTEN/NOTIFY so an event raised on one instance reaches clients on all.
 */
class Events {
    // A slow client must never hold up a request, so emitting never suspends; a client
    // that falls this far behind misses events, and re-syncs when it reconnects.
    private val flow = MutableSharedFlow<Event>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun resultsChanged(vararg players: String) {
        flow.tryEmit(Event(EventType.RESULTS, players.toSet()))
    }

    fun ratingsChanged() {
        flow.tryEmit(Event(EventType.RATINGS))
    }

    /**
     * The events that concern [playerId]. [onSubscribed] runs once the subscription is
     * live, so nothing raised after it can be missed.
     */
    fun forPlayer(playerId: String, onSubscribed: suspend () -> Unit = {}): Flow<Event> =
        flow.asSharedFlow()
            .onSubscription { onSubscribed() }
            .filter { it.players == null || playerId in it.players }
}
