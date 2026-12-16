package com.poolminnows.api

import io.ktor.http.HttpStatusCode
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Usernames are player ids: lowercase, so "Sam" and "sam" can't be two people. */
val USERNAME = Regex("[a-z0-9_-]{3,32}")
const val MIN_PASSWORD = 8
const val MAX_PASSWORD = 128
const val MAX_DISPLAY_NAME = 40

fun normalizeUsername(raw: String): String = raw.trim().lowercase()

fun validDisplayName(raw: String?, fallback: String): String {
    val name = raw?.trim().orEmpty().ifEmpty { fallback }
    if (name.length > MAX_DISPLAY_NAME) {
        throw ApiError(HttpStatusCode.BadRequest, "Display name can be at most $MAX_DISPLAY_NAME characters")
    }
    return name
}

fun checkPasswordRules(password: String) {
    if (password.length < MIN_PASSWORD) {
        throw ApiError(HttpStatusCode.BadRequest, "Password must be at least $MIN_PASSWORD characters")
    }
    if (password.length > MAX_PASSWORD) {
        throw ApiError(HttpStatusCode.BadRequest, "Password can be at most $MAX_PASSWORD characters")
    }
}

/**
 * Argon2id password hashes in the standard PHC string format
 * (`$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>`), with OWASP's recommended
 * minimum cost. The parameters are stored in each hash, so they can be raised later.
 */
object Passwords {
    private const val MEMORY_KIB = 19 * 1024
    private const val ITERATIONS = 2
    private const val PARALLELISM = 1
    private const val HASH_BYTES = 32
    private val random = SecureRandom()
    private val b64 = Base64.getEncoder().withoutPadding()
    private val b64d = Base64.getDecoder()

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val hash = argon2(password, salt, MEMORY_KIB, ITERATIONS, PARALLELISM, HASH_BYTES)
        return "\$argon2id\$v=19\$m=$MEMORY_KIB,t=$ITERATIONS,p=$PARALLELISM\$${b64.encodeToString(salt)}\$${b64.encodeToString(hash)}"
    }

    fun verify(password: String, encoded: String): Boolean {
        val parts = encoded.split('$')
        // ["", "argon2id", "v=19", "m=..,t=..,p=..", salt, hash]
        if (parts.size != 6 || parts[1] != "argon2id") return false
        val params = parts[3].split(',').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
        val salt = b64d.decode(parts[4])
        val expected = b64d.decode(parts[5])
        val actual = argon2(password, salt, params.getValue("m"), params.getValue("t"), params.getValue("p"), expected.size)
        return MessageDigest.isEqual(expected, actual)
    }

    /** A real hash to check against when the username doesn't exist, so both cases take as long. */
    val decoy: String by lazy { hash("not a real password") }

    private fun argon2(password: String, salt: ByteArray, memoryKib: Int, iterations: Int, parallelism: Int, length: Int): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memoryKib)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .withSalt(salt)
            .build()
        val out = ByteArray(length)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(password.toByteArray(Charsets.UTF_8), out)
        return out
    }
}

/**
 * Login tokens: 256 random bits, given to the app once and stored here only as a SHA-256 hash,
 * so a database leak doesn't hand out working logins. A token stays valid while it keeps being
 * used: each use (at most once a day) pushes its expiry out to [LIFETIME] from then.
 */
object Tokens {
    val LIFETIME: Duration = Duration.ofDays(180)
    private val random = SecureRandom()

    fun create(conn: Connection, playerId: String): String {
        val token = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        conn.prepareStatement("INSERT INTO auth_tokens (token_hash, player_id, expires_at) VALUES (?, ?, ?)").use {
            it.setBytes(1, sha256(token))
            it.setString(2, playerId)
            it.setObject(3, java.sql.Timestamp.from(Instant.now().plus(LIFETIME)))
            it.executeUpdate()
        }
        return token
    }

    /** The player a token belongs to, or null if it's unknown or expired. */
    fun playerFor(conn: Connection, token: String): String? {
        val hash = sha256(token)
        val playerId = conn.prepareStatement(
            "SELECT player_id FROM auth_tokens WHERE token_hash = ? AND expires_at > now()",
        ).use {
            it.setBytes(1, hash)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return null
        conn.prepareStatement(
            """
            UPDATE auth_tokens SET last_used_at = now(), expires_at = now() + make_interval(days => ?)
            WHERE token_hash = ? AND last_used_at < now() - interval '1 day'
            """,
        ).use {
            it.setInt(1, LIFETIME.toDays().toInt())
            it.setBytes(2, hash)
            it.executeUpdate()
        }
        return playerId
    }

    fun revoke(conn: Connection, token: String) {
        conn.prepareStatement("DELETE FROM auth_tokens WHERE token_hash = ?").use {
            it.setBytes(1, sha256(token))
            it.executeUpdate()
        }
    }

    /** Logs the player out everywhere except the device holding [keep]. */
    fun revokeOthers(conn: Connection, playerId: String, keep: String) {
        conn.prepareStatement("DELETE FROM auth_tokens WHERE player_id = ? AND token_hash <> ?").use {
            it.setString(1, playerId)
            it.setBytes(2, sha256(keep))
            it.executeUpdate()
        }
    }

    /** Logs the player out everywhere, e.g. after a password reset. */
    fun revokeAll(conn: Connection, playerId: String) {
        conn.prepareStatement("DELETE FROM auth_tokens WHERE player_id = ?").use {
            it.setString(1, playerId)
            it.executeUpdate()
        }
    }

    private fun sha256(token: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
}

object Accounts {
    fun passwordHash(conn: Connection, playerId: String): String? =
        conn.prepareStatement("SELECT password_hash FROM accounts WHERE player_id = ?").use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    fun create(conn: Connection, playerId: String, passwordHash: String, email: String? = null) {
        conn.prepareStatement("INSERT INTO accounts (player_id, password_hash, email) VALUES (?, ?, ?)").use {
            it.setString(1, playerId)
            it.setString(2, passwordHash)
            it.setString(3, email)
            it.executeUpdate()
        }
    }

    fun email(conn: Connection, playerId: String): String? =
        conn.prepareStatement("SELECT email FROM accounts WHERE player_id = ?").use {
            it.setString(1, playerId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    fun setEmail(conn: Connection, playerId: String, email: String?) {
        conn.prepareStatement("UPDATE accounts SET email = ? WHERE player_id = ?").use {
            it.setString(1, email)
            it.setString(2, playerId)
            it.executeUpdate()
        }
    }

    fun setPassword(conn: Connection, playerId: String, passwordHash: String) {
        conn.prepareStatement("UPDATE accounts SET password_hash = ?, password_changed_at = now() WHERE player_id = ?").use {
            it.setString(1, passwordHash)
            it.setString(2, playerId)
            it.executeUpdate()
        }
    }
}

/**
 * Slows password guessing: after [MAX_FAILURES] wrong passwords for one username within
 * [WINDOW], that username's logins are refused until the window passes. In memory, so it
 * resets on restart; fine for one server.
 */
class LoginThrottle(private val clock: () -> Instant = Instant::now) {
    private val failures = ConcurrentHashMap<String, List<Instant>>()

    fun isLocked(username: String): Boolean = recent(username).size >= MAX_FAILURES

    fun recordFailure(username: String) {
        failures.compute(username) { _, list -> recent(list.orEmpty()) + clock() }
    }

    fun clear(username: String) {
        failures.remove(username)
    }

    private fun recent(username: String) = recent(failures[username].orEmpty())

    private fun recent(list: List<Instant>): List<Instant> {
        val cutoff = clock().minus(WINDOW)
        return list.filter { it.isAfter(cutoff) }
    }

    companion object {
        const val MAX_FAILURES = 10
        val WINDOW: Duration = Duration.ofMinutes(15)
    }
}
