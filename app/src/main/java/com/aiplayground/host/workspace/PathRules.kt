package com.aiplayground.host.workspace

/** Pure path syntax validation for app-relative POSIX paths (contract 4.1). */
object PathRules {
    sealed interface Parsed {
        data class Valid(val relative: String, val segments: List<String>) : Parsed
        data class Invalid(val reason: String, val message: String) : Parsed
    }

    fun validate(rawPath: String?, allowRoot: Boolean): Parsed {
        if (rawPath == null || rawPath.isEmpty()) {
            return if (allowRoot) {
                Parsed.Valid("", emptyList())
            } else {
                Parsed.Invalid("root_not_allowed", "Root path is not allowed for this operation.")
            }
        }
        if (rawPath.startsWith("/")) {
            return Parsed.Invalid("absolute", "Absolute paths are not allowed.")
        }
        if (rawPath.contains('\\')) {
            return Parsed.Invalid("backslash", "Backslashes are not allowed.")
        }
        if (rawPath.any { it == '\u0000' || Character.isISOControl(it) }) {
            return Parsed.Invalid("control_char", "Control characters are not allowed in paths.")
        }
        if (rawPath.toByteArray(Charsets.UTF_8).size > MAX_PATH_BYTES) {
            return Parsed.Invalid("too_long", "Path exceeds $MAX_PATH_BYTES UTF-8 bytes.")
        }
        val segments = rawPath.split('/')
        if (segments.any { it.isEmpty() }) {
            return Parsed.Invalid("empty_segment", "Path must not contain empty segments.")
        }
        if (segments.any { it == "." || it == ".." }) {
            return Parsed.Invalid("traversal", "Path must not contain '.' or '..' segments.")
        }
        if (segments.any { it.toByteArray(Charsets.UTF_8).size > MAX_SEGMENT_BYTES }) {
            return Parsed.Invalid("segment_too_long", "A path segment exceeds $MAX_SEGMENT_BYTES UTF-8 bytes.")
        }
        return Parsed.Valid(segments.joinToString("/"), segments)
    }

    fun isManifestPath(relativePath: String): Boolean = relativePath == "app.json"

    const val MAX_PATH_BYTES = 1024
    const val MAX_SEGMENT_BYTES = 255
}
