package com.poolminnows.api

data class DatabaseConfig(
    val jdbcUrl: String,
    val user: String,
    val password: String,
)

enum class AuthMode {
    /**
     * Trusts an `X-Player-Id` header. For local development and tests only:
     * anyone can claim to be anyone.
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
                "dev" -> AuthMode.DEV
                // Real login is not built yet. Refuse to start rather than run unprotected.
                else -> error("AUTH_MODE=$mode is not supported. Only AUTH_MODE=dev exists until real login is built.")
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
