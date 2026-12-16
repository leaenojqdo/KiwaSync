package com.example.core.security

/**
 * Redacts sensitive tokens, credentials, passwords, and embedded URI secrets
 * before logs are persisted, rendered in diagnostics, or sent to Logcat.
 */
object LogSanitizer {

    private val jsonSecretRegex = Regex(
        pattern = """("(?:token|access_token|refresh_token|id_token|password|password2|pass|secret|client_secret|secret_access_key|sas_url|private_key|key_pem|auth|authorization)"\s*:\s*)(\{[^}]*\}|"[^"]*")""",
        option = RegexOption.IGNORE_CASE,
    )

    private val iniSecretRegex = Regex(
        pattern = """(?im)^(\s*(?:token|pass|password|password2|secret|client_secret|secret_access_key|sas_url|access_token|refresh_token|private_key)\s*=\s*)(.+)$""",
    )

    private val authHeaderRegex = Regex(
        pattern = """(?i)(Authorization\s*:\s*(?:Bearer|Basic|Token)\s+)([^\s,;]+)""",
    )

    private val uriCredentialsRegex = Regex(
        pattern = """([a-zA-Z][a-zA-Z0-9+.-]*://[^/\s:@]+:)([^/\s@]+)(@)""",
    )

    fun sanitize(input: String): String {
        if (input.isEmpty()) return input
        var out = input
        out = jsonSecretRegex.replace(out) { match -> "${match.groupValues[1]}\"[REDACTED]\"" }
        out = iniSecretRegex.replace(out) { match -> "${match.groupValues[1]}[REDACTED]" }
        out = authHeaderRegex.replace(out) { match -> "${match.groupValues[1]}[REDACTED]" }
        out = uriCredentialsRegex.replace(out) { match ->
            "${match.groupValues[1]}[REDACTED]${match.groupValues[3]}"
        }
        return out
    }
}
