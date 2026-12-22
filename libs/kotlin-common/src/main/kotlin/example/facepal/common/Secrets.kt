package example.facepal.common

/**
 * Settings forms take references to secrets, never secrets (BRD IN-06, ADR-0077). Whoever fills
 * one in may still paste the secret itself, so every value is looked at before it is stored.
 */
object Secrets {
    private val MARKS =
        listOf(
            Regex("-----BEGIN"),
            Regex("""\beyJ[A-Za-z0-9_-]{8,}"""),
            Regex("""(?i)(password|passwd|pwd|secret|token|api[_-]?key)\s*[=:]\s*\S"""),
            Regex("""(?i)[a-z][a-z0-9+.-]*://[^/\s]*:[^/\s]*@"""),
            Regex("""(?<![0-9A-Za-z])[0-9a-fA-F]{32,}(?![0-9A-Za-z])"""),
        )
    private val RUN = Regex("[A-Za-z0-9+=]{24,}")

    /** True for a private key, a JWT, `password=…`, a login in a URL, or a long random run of characters. */
    fun looksLikeOne(value: String): Boolean = MARKS.any { it.containsMatchIn(value) } ||
        RUN.findAll(value).any { m -> m.value.any(Char::isDigit) && m.value.any(Char::isUpperCase) && m.value.any(Char::isLowerCase) }
}
