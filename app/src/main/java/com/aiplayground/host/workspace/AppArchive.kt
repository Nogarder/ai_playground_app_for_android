package com.aiplayground.host.workspace

/** User-facing import/export archive helpers. ZIP is chosen for built-in Android/JVM support. */
class AppArchiveException(message: String) : IllegalArgumentException(message)

object AppArchive {
    const val MIME_TYPE = "application/zip"
    const val MAX_ENTRIES = 2000

    /**
     * Builds a safe `.zip` file name for SAF/share sheets. Keeps Chinese names, replaces
     * path separators and reserved characters, and falls back to the app id.
     */
    fun suggestExportFileName(appName: String, appId: String): String {
        val cleaned = buildString {
            for (ch in appName.trim()) {
                when {
                    Character.isISOControl(ch) -> Unit
                    ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' ||
                        ch == '"' || ch == '<' || ch == '>' || ch == '|' -> append(' ')
                    else -> append(ch)
                }
            }
        }.replace(Regex("\\s+"), " ").trim().trim('.')
        val base = cleaned.ifEmpty { "app-$appId" }.take(48).trim().ifEmpty { "app-$appId" }
        return "$base.zip"
    }
}
