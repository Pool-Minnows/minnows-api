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
    /** Where password reset codes are sent from; null turns password reset off. */
    val mailer: Mailer?,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val authMode = when (val mode = env["AUTH_MODE"]) {
                null, "password" -> AuthMode.PASSWORD
                "dev" -> AuthMode.DEV
                else -> error("AUTH_MODE=$mode is not supported: use password (the default) or dev")
            }
            val mailer = when (val provider = env["MAIL_PROVIDER"]) {
                null, "", "none" -> null
                "resend" -> ResendMailer(
                    apiKey = env["RESEND_API_KEY"] ?: error("MAIL_PROVIDER=resend needs RESEND_API_KEY"),
                    from = env["MAIL_FROM"] ?: error("MAIL_PROVIDER=resend needs MAIL_FROM, e.g. Minnows <noreply@example.com>"),
                )
                "log" -> LogMailer()
                else -> error("MAIL_PROVIDER=$provider is not supported: use resend, log or none")
            }
            return AppConfig(
                port = env["PORT"]?.toInt() ?: 8080,
                database = DatabaseConfig(
                    jdbcUrl = env["DATABASE_URL"] ?: "jdbc:postgresql://localhost:5432/minnows",
                    user = env["DATABASE_USER"] ?: "minnows",
                    password = env["DATABASE_PASSWORD"] ?: "minnows",
                ),
                authMode = authMode,
                mailer = mailer,
            )
        }
    }
}
