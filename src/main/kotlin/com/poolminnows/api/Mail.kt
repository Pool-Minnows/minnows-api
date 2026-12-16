package com.poolminnows.api

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Sends plain-text email. Used only for password reset codes so far. */
fun interface Mailer {
    fun send(to: String, subject: String, text: String)
}

/** Sends through Resend's HTTP API (https://resend.com/docs/api-reference/emails/send-email). */
class ResendMailer(
    private val apiKey: String,
    private val from: String,
    private val endpoint: String = "https://api.resend.com/emails",
) : Mailer {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    override fun send(to: String, subject: String, text: String) {
        val body = buildJsonObject {
            put("from", from)
            putJsonArray("to") { add(to) }
            put("subject", subject)
            put("text", text)
        }.toString()
        val request = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "Resend returned ${response.statusCode()}: ${response.body().take(300)}" }
    }
}

/** For local development: writes the email to the log instead of sending it. Never use on a reachable server. */
class LogMailer : Mailer {
    private val log = LoggerFactory.getLogger(LogMailer::class.java)

    override fun send(to: String, subject: String, text: String) {
        log.info("Email to {}: {}\n{}", to, subject, text)
    }
}
