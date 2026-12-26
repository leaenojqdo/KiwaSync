package com.example.core.security

/**
 * Redacts sensitive tokens, credentials, passwords, query secrets, and embedded URI secrets
 * before logs are persisted, rendered in diagnostics, or sent to Logcat.
 */
object LogSanitizer {

    private val jsonSecretRegex = Regex(
        pattern = """("(?:token|access_token|refresh_token|id_token|config_token|config_verification_code|authorization_code|auth_code|password|password2|pass|basicpass|basic_pass|htpasswd|passphrase|secret|client_secret|secret_access_key|configPassword|config_pass|sas_url|private_key|key_pem|auth|authorization|rclone_config_pass)"\s*:\s*)(\{[^}]*\}|"[^"]*")""",
        option = RegexOption.IGNORE_CASE,
    )

    private val iniSecretRegex = Regex(
        pattern = """(?im)^(\s*(?:token|config_token|config_verification_code|authorization_code|auth_code|pass|basic_pass|htpasswd|password|password2|passphrase|secret|client_secret|secret_access_key|sas_url|access_token|refresh_token|private_key|RCLONE_CONFIG_PASS)\s*=\s*)(.+)$""",
    )

    private val authHeaderRegex = Regex(
        pattern = """(?i)(Authorization\s*:\s*(?:Bearer|Basic|Token)\s+)([^\s,;]+)""",
    )

    private val uriCredentialsRegex = Regex(
        pattern = """([a-zA-Z][a-zA-Z0-9+.-]*://[^/\s:@]+:)([^/\s@]+)(@)""",
    )

    private val querySecretRegex = Regex(
        pattern = """(?i)([?&](?:access_token|refresh_token|id_token|token|config_token|config_verification_code|authorization_code|auth_code|code|state|client_secret|sig|signature|x-amz-signature|x-amz-credential)=)([^&\s"']+)""",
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
        out = querySecretRegex.replace(out) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        return out
    }
}
