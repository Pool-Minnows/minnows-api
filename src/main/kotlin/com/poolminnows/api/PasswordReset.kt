package com.poolminnows.api

import io.ktor.http.HttpStatusCode
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

const val MAX_EMAIL = 254
private val EMAIL = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

/** Trims, and treats blank as "no email". Throws if it doesn't look like an address. */
fun normalizeEmail(raw: String?): String? {
    val email = raw?.trim().orEmpty().ifEmpty { return null }
    if (email.length > MAX_EMAIL || !EMAIL.matches(email)) {
        throw ApiError(HttpStatusCode.BadRequest, "That doesn't look like an email address")
    }
    return email
}

/**
 * Password reset codes: 6 digits, emailed to the account's address, valid for [LIFETIME]
 * and for [MAX_ATTEMPTS] tries. Only a hash is stored. Asking again replaces the old code.
 */
object ResetCodes {
    val LIFETIME: Duration = Duration.ofMinutes(15)
    const val MAX_ATTEMPTS = 5
    private val random = SecureRandom()

    fun create(conn: Connection, playerId: String): String {
        val code = "%06d".format(random.nextInt(1_000_000))
        conn.prepareStatement(
            """
            INSERT INTO password_resets (player_id, code_hash, expires_at) VALUES (?, ?, ?)
            ON CONFLICT (player_id) DO UPDATE
                SET code_hash = EXCLUDED.code_hash, attempts = 0, created_at = now(), expires_at = EXCLUDED.expires_at
            """,
        ).use {
            it.setString(1, playerId)
            it.setBytes(2, hash(playerId, code))
            it.setTimestamp(3, Timestamp.from(Instant.now().plus(LIFETIME)))
            it.executeUpdate()
        }
        return code
    }

    /**
     * True, and the code is used up, if [code] is the player's live code. A wrong guess counts
     * against the code and returns false, so call this in a transaction that commits either way.
     */
    fun consume(conn: Connection, playerId: String, code: String): Boolean {
        val row = conn.prepareStatement(
            "SELECT code_hash, attempts, expires_at > now() FROM password_resets WHERE player_id = ? FOR UPDATE",
        ).use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> if (rs.next()) Triple(rs.getBytes(1), rs.getInt(2), rs.getBoolean(3)) else null }
        } ?: return false
        val (stored, attempts, live) = row
        val matches = MessageDigest.isEqual(stored, hash(playerId, code))
        if (matches && live && attempts < MAX_ATTEMPTS) {
            delete(conn, playerId)
            return true
        }
        if (!live || attempts + 1 >= MAX_ATTEMPTS) {
            delete(conn, playerId)
        } else {
            conn.prepareStatement("UPDATE password_resets SET attempts = attempts + 1 WHERE player_id = ?").use {
                it.setString(1, playerId)
                it.executeUpdate()
            }
        }
        return false
    }

    private fun delete(conn: Connection, playerId: String) {
        conn.prepareStatement("DELETE FROM password_resets WHERE player_id = ?").use {
            it.setString(1, playerId)
            it.executeUpdate()
        }
    }

    private fun hash(playerId: String, code: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("$playerId:$code".toByteArray())
}

/**
 * Limits reset emails to [MAX_REQUESTS] per username per [WINDOW], whether or not the
 * account exists, so it can't be used to flood an inbox or to guess codes faster.
 * In memory, like [LoginThrottle].
 */
class ResetThrottle(private val clock: () -> Instant = Instant::now) {
    private val requests = ConcurrentHashMap<String, List<Instant>>()

    /** Records a request; false if this username has had too many recently. */
    fun tryAcquire(username: String): Boolean {
        var allowed = false
        requests.compute(username) { _, list ->
            val cutoff = clock().minus(WINDOW)
            val recent = list.orEmpty().filter { it.isAfter(cutoff) }
            allowed = recent.size < MAX_REQUESTS
            if (allowed) recent + clock() else recent
        }
        return allowed
    }

    companion object {
        const val MAX_REQUESTS = 3
        val WINDOW: Duration = Duration.ofHours(1)
    }
}

fun resetEmailText(username: String, code: String) = """
    |Your Minnows password reset code for "$username" is:
    |
    |    $code
    |
    |Enter it in the app within ${ResetCodes.LIFETIME.toMinutes()} minutes. If you didn't ask for this, you can ignore this email: your password hasn't changed.
""".trimMargin()
