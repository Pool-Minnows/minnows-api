package com.poolminnows.api

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres

/**
 * Runs the API against a throwaway embedded Postgres: no Docker or database
 * setup needed. Data is lost when it stops. Start with `./gradlew runDev`.
 */
fun main() {
    val postgres = EmbeddedPostgres.start()
    val dataSource = postgres.postgresDatabase
    migrate(dataSource)
    val db = Db(dataSource)
    val events = Events()
    val worker = RatingWorker(db, onRecalculated = events::ratingsChanged)
    val port = System.getenv("PORT")?.toInt() ?: 8080

    println("minnows-api dev server on http://localhost:$port (embedded Postgres, AUTH_MODE=dev, reset emails go to the log)")
    embeddedServer(Netty, port = port) {
        module(db, worker, AuthMode.DEV, mailer = LogMailer(), events = events) // reset codes show up in the log
        worker.start(this)
    }.start(wait = true)
}
