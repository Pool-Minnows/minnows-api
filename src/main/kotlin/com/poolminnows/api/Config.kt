package com.poolminnows.api

data class DatabaseConfig(
    val jdbcUrl: String,
    val user: String,
    val password: String,
)

enum class AuthMode {
    /** Username + password accounts; requests carry a login token. */
    PASSWORD,

    /**
     * Everything in [PASSWORD], plus it trusts an `X-Player-Id` header. For local
     * development and tests only: anyone can claim to be anyone.
     */
    DEV,
}

data class AppConfig(
    val port: Int,
    val database: DatabaseConfig,
    val authMode: AuthMode,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val authMode = when (val mode = env["AUTH_MODE"]) {
                null, "password" -> AuthMode.PASSWORD
                "dev" -> AuthMode.DEV
                else -> error("AUTH_MODE=$mode is not supported: use password (the default) or dev")
            }
            return AppConfig(
                port = env["PORT"]?.toInt() ?: 8080,
                database = DatabaseConfig(
                    jdbcUrl = env["DATABASE_URL"] ?: "jdbc:postgresql://localhost:5432/minnows",
                    user = env["DATABASE_USER"] ?: "minnows",
                    password = env["DATABASE_PASSWORD"] ?: "minnows",
                ),
                authMode = authMode,
            )
        }
    }
}
