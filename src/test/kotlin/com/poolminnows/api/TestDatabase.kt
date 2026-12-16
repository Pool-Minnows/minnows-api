package com.poolminnows.api

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres

/** One embedded Postgres for the whole test run, migrated once. */
object TestDatabase {
    val dataSource by lazy {
        EmbeddedPostgres.start().postgresDatabase.also { migrate(it) }
    }

    fun clean() {
        dataSource.connection.use {
            it.createStatement().execute(
                "TRUNCATE password_resets, auth_tokens, accounts, sessions, rating_changes, player_ratings, match_results, players",
            )
        }
    }
}
