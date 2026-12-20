package com.aiplayground.host.workspace

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.SSLException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** User-facing URL import failure (safe Chinese message, no credentials or full private URLs). */
class AppUrlImportException(message: String) : IllegalArgumentException(message)

data class UrlImportResult(
    val detail: AppDetail,
    val format: String,
    val resourceCount: Int = 0,
    val failedResources: Int = 0,
    val warnings: List<String> = emptyList(),
)

/**
 * Imports an app or deployed site from an http(s) URL.
 *
 * - ZIP: detected by ZIP magic bytes (a `.zip` URL must really be a ZIP) and
 *   handed to [WorkspaceStore.importAppZip], so the same size/path/manifest
 *   validation and new-appId rewrite apply as file imports.
 * - Deployed HTML site: fetches the entry page, same-origin CSS/JS/images/fonts/
 *   media linked from HTML/CSS, rewrites HTML/CSS references to local relative
 *   paths, creates a new app with entry set to the mapped page and declares the
 *   `network` capability so remaining external links/CDN URLs may load online.
 *   JS is stored byte-for-byte; runtime-only fetches/imports inside JS are not
 *   rewritten or pre-fetched. Cross-origin resources are left pointing at their
 *   original URLs (network permission required).
 *
 * Network access is native (user-initiated import), bounded by timeouts,
 * redirect count, file size/count and total app/workspace limits.
 */
class AppUrlImporter(
    private val workspace: WorkspaceStore,
    private val limits: WorkspaceLimits = WorkspaceLimits(),
) {
    fun importFromUrl(rawUrl: String): UrlImportResult {
        val url = parseUserUrl(rawUrl)
        val initial = fetch(url, MAX_ARCHIVE_DOWNLOAD_BYTES)
        val ct = initial.contentType
        val pathLower = initial.url.path.orEmpty().lowercase(Locale.ROOT)
        val zipMagic = looksLikeZip(initial.bytes)
        val declaredZip = ct.contains("zip") || pathLower.endsWith(".zip")
        if (zipMagic || declaredZip) {
            if (!zipMagic) {
                throw AppUrlImportException("该网址返回的不是有效的 ZIP 压缩包（可能链接失效、需要登录或返回了网页）。")
            }
            val detail = try {
                workspace.importAppZip(ByteArrayInputStream(initial.bytes))
            } catch (error: AppArchiveException) {
                throw AppUrlImportException(error.message ?: "ZIP 压缩包无法导入。")
            }
            return UrlImportResult(detail = detail, format = "zip")
        }
        if (!looksLikeHtml(initial.bytes) && !ct.contains("text/html") && !ct.contains("application/xhtml")) {
            val shown = ct.ifBlank { "未知" }.substringBefore(';').take(60)
            throw AppUrlImportException("网址返回的内容既不是 ZIP 压缩包，也不是 HTML 页面（Content-Type: $shown）。")
        }
        if (initial.bytes.size > MAX_HTML_BYTES) {
            throw AppUrlImportException("网页 HTML 超过大小上限（${MAX_HTML_BYTES / (1024 * 1024)} MiB）。")
        }
        return importSite(initial)
    }

    private fun parseUserUrl(raw: String): URL {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw AppUrlImportException("请输入要导入的网址。")
        if (trimmed.length > MAX_URL_LENGTH) throw AppUrlImportException("网址过长（最多 $MAX_URL_LENGTH 个字符）。")
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw AppUrlImportException("请输入有效的网址（以 http:// 或 https:// 开头）。")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw AppUrlImportException("只支持 http:// 或 https:// 网址。")
        }
        if (uri.host.isNullOrBlank()) throw AppUrlImportException("请输入包含主机名的完整网址。")
        if (uri.userInfo != null) throw AppUrlImportException("网址不能包含用户名或密码。")
        if (uri.rawFragment != null) throw AppUrlImportException("网址不能包含 # 片段；请去掉 # 后面的部分。")
        return try {
            uri.toURL()
        } catch (_: Exception) {
            throw AppUrlImportException("请输入有效的网址。")
        }
    }

    private data class Fetched(val url: URL, val contentType: String, val bytes: ByteArray)

    private fun fetch(start: URL, maxBytes: Int): Fetched {
        var current = start
        var redirects = 0
        while (true) {
            val connection = try {
                current.openConnection() as? HttpURLConnection
            } catch (_: Exception) {
                null
            } ?: throw AppUrlImportException("无法打开网址（仅支持 http/https）。")
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", "*/*")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status in 301..308) {
                    val location = connection.getHeaderField("Location")
                        ?: throw AppUrlImportException("网址重定向缺少目标地址（HTTP $status）。")
                    if (redirects >= MAX_REDIRECTS) throw AppUrlImportException("网址重定向次数过多。")
                    val next = try {
                        resolveUrl(current, location)
                    } catch (_: Exception) {
                        null
                    } ?: throw AppUrlImportException("网址重定向目标无效。")
                    if (!isHttp(next)) throw AppUrlImportException("网址重定向到了不支持的协议。")
                    current = next
                    redirects += 1
                    continue
                }
                if (status !in 200..299) {
                    throw AppUrlImportException("下载失败（HTTP $status）。请检查网址是否正确、是否需要登录或已公开访问。")
                }
                val declaredLength = connection.contentLengthLong
                if (declaredLength > maxBytes) {
                    throw AppUrlImportException("下载内容超过大小上限（${maxBytes / (1024 * 1024)} MiB）。")
                }
                val raw = readBounded(connection.inputStream, maxBytes, "下载内容超过大小上限（${maxBytes / (1024 * 1024)} MiB）。")
                val encoding = connection.contentEncoding.orEmpty().lowercase(Locale.ROOT)
                val bytes = if (encoding.contains("gzip")) {
                    GZIPInputStream(ByteArrayInputStream(raw)).use { input ->
                        readBounded(input, maxBytes, "解压后的下载内容超过大小上限（${maxBytes / (1024 * 1024)} MiB）。")
                    }
                } else {
                    raw
                }
                return Fetched(current, connection.contentType.orEmpty().lowercase(Locale.ROOT), bytes)
            } catch (error: AppUrlImportException) {
                throw error
            } catch (error: IOException) {
                throw AppUrlImportException("无法下载网址内容：${networkFailureMessage(error)}。")
            } catch (error: Exception) {
                throw AppUrlImportException("无法下载网址内容：${networkFailureMessage(error)}。")
            } finally {
                connection.disconnect()
            }
        }
    }

    // ---------------------------------------------------------------- site import

    private fun importSite(initial: Fetched): UrlImportResult {
        val pageUrl = initial.url
        val siteOrigin = Origin.of(pageUrl)
        val pageText = decodeText(initial.bytes, initial.contentType)
        val entryPath = mapLocalPath(pageUrl, isDocument = true)
        val files = LinkedHashMap<String, ByteArray>()
        val urlToPath = HashMap<String, String>()
        val pathToUrl = HashMap<String, String>()
        val failedKeys = HashSet<String>()
        var totalBytes = 0L
        var fetchedResources = 0
        var failedResources = 0

        val pageKey = canonicalKey(pageUrl)
        urlToPath[pageKey] = entryPath
        pathToUrl[entryPath] = pageKey

        fun loadResource(url: URL, cssHint: Boolean = false): String? {
            if (!isHttp(url)) return null
            val key = canonicalKey(url)
            urlToPath[key]?.let { return it }
            if (key in failedKeys) return null
            if (!Origin.of(url).sameAs(siteOrigin)) return null
            if (fetchedResources >= MAX_SITE_RESOURCES) {
                failedKeys.add(key)
                failedResources += 1
                return null
            }
            val localPath = allocateLocalPath(url, pathToUrl, key) ?: run {
                failedKeys.add(key)
                failedResources += 1
                return null
            }
            urlToPath[key] = localPath
            pathToUrl[localPath] = key
            val maxAsset = minOf(limits.maxFileBytes, MAX_SITE_ASSET_BYTES.toLong()).toInt()
            val fetched = try {
                fetch(url, maxAsset)
            } catch (_: AppUrlImportException) {
                urlToPath.remove(key)
                pathToUrl.remove(localPath)
                failedKeys.add(key)
                failedResources += 1
                return null
            }
            fetchedResources += 1
            totalBytes += fetched.bytes.size.toLong()
            if (totalBytes > limits.maxAppBytes - MANIFEST_RESERVE_BYTES) {
                throw AppUrlImportException("站点资源总大小超过应用大小上限（${limits.maxAppBytes / (1024 * 1024)} MiB）。")
            }
            val isCss = cssHint || localPath.lowercase(Locale.ROOT).endsWith(".css") || fetched.contentType.contains("text/css")
            files[localPath] = if (isCss) {
                val cssText = decodeText(fetched.bytes, fetched.contentType)
                rewriteCss(cssText, fetched.url, localPath) { target, hint -> loadResource(target, hint) }
                    .toByteArray(Charsets.UTF_8)
            } else {
                fetched.bytes
            }
            return localPath
        }

        // Title and base come from the original HTML before attributes are rewritten.
        val siteTitle = extractTitle(pageText)
        val documentBase = findBaseHref(pageText)?.let { raw ->
            runCatching { resolveUrl(pageUrl, raw) }.getOrNull()?.takeIf { Origin.of(it).sameAs(siteOrigin) } ?: pageUrl
        } ?: pageUrl

        var rewrittenHtml = rewriteHtml(pageText, documentBase, entryPath) { target, cssHint ->
            loadResource(target, cssHint)
        }
        // Drop <base> tags: all fetched resource URLs were rewritten relative to the local entry.
        rewrittenHtml = BASE_TAG_REGEX.replace(rewrittenHtml, "")
        val entryBytes = rewrittenHtml.toByteArray(Charsets.UTF_8)
        files[entryPath] = entryBytes
        totalBytes += entryBytes.size.toLong()
        if (totalBytes > limits.maxAppBytes - MANIFEST_RESERVE_BYTES) {
            throw AppUrlImportException("站点资源总大小超过应用大小上限（${limits.maxAppBytes / (1024 * 1024)} MiB）。")
        }

        val appName = sanitizeSiteName(siteTitle ?: pageUrl.host ?: "导入的站点")
        val host = pageUrl.host.orEmpty().take(80)
        val manifest = buildJsonObject {
            put("schema", 1)
            put("id", "import")
            put("name", appName)
            put("description", "从网址导入的站点（$host）".take(160))
            put("entry", entryPath)
            putJsonArray("permissions") { add(kotlinx.serialization.json.JsonPrimitive("network")) }
            put("category", "导入")
            putJsonArray("tags") { add(kotlinx.serialization.json.JsonPrimitive("网址导入")) }
        }
        files["app.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        val appBytes = files.values.sumOf { it.size.toLong() }
        if (appBytes > limits.maxAppBytes) {
            throw AppUrlImportException("导入站点超过应用大小上限（${limits.maxAppBytes / (1024 * 1024)} MiB）。")
        }
        val zipOut = ByteArrayOutputStream()
        ZipOutputStream(zipOut).use { zip ->
            files.keys.sorted().forEach { path ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(files.getValue(path))
                zip.closeEntry()
            }
        }
        val detail = try {
            workspace.importAppZip(ByteArrayInputStream(zipOut.toByteArray()))
        } catch (error: AppArchiveException) {
            throw AppUrlImportException(error.message ?: "导入的站点无法保存为应用。")
        }
        return UrlImportResult(
            detail = detail,
            format = "site",
            resourceCount = (files.size - 2).coerceAtLeast(0),
            failedResources = failedResources,
        )
    }

    private fun rewriteHtml(
        html: String,
        baseUrl: URL,
        localPath: String,
        loadLocal: (URL, Boolean) -> String?,
    ): String {
        val styled = STYLE_BLOCK_REGEX.replace(html) { match ->
            val attrs = match.groupValues[1]
            val css = match.groupValues[2]
            "<style$attrs>${rewriteCss(css, baseUrl, localPath, loadLocal)}</style>"
        }
        return TAG_REGEX.replace(styled) { tagMatch ->
            val tagName = tagMatch.groupValues[1]
            val lowerTag = tagName.lowercase(Locale.ROOT)
            val rawAttrs = tagMatch.groupValues[2]
            val closing = tagMatch.groupValues[3]
            if (rawAttrs.isBlank()) return@replace tagMatch.value
            var relValue = ""
            ATTR_REGEX.findAll(rawAttrs).forEach { attr ->
                if (attr.groupValues[1].lowercase(Locale.ROOT) == "rel") {
                    relValue = attr.groupValues[4].ifEmpty { attr.groupValues[5] }.ifEmpty { attr.groupValues[6] }
                }
            }

            fun mapReference(raw: String, cssHint: Boolean = false): String? {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || !isFetchableReference(trimmed)) return null
                val resolved = resolveUrl(baseUrl, trimmed) ?: return null
                if (!isHttp(resolved)) return null
                if (!Origin.of(resolved).sameAs(Origin.of(baseUrl))) return null
                val local = loadLocal(resolved, cssHint)
                return if (local != null) {
                    encodeRelativePath(relativeLocalPath(localPath, local))
                } else {
                    // Keep a same-origin resource that failed to download reachable online
                    // (the imported site declares network capability) instead of pointing at
                    // a missing file on the local app origin.
                    resolved.toExternalForm()
                }
            }

            val newAttrs = ATTR_REGEX.replace(rawAttrs) { attr ->
                val attrName = attr.groupValues[1]
                val lowerAttr = attrName.lowercase(Locale.ROOT)
                val eq = attr.groupValues[2]
                val quote = when {
                    attr.groupValues[3].startsWith("\"") -> "\""
                    attr.groupValues[3].startsWith("'") -> "'"
                    else -> ""
                }
                val rawValue = attr.groupValues[4].ifEmpty { attr.groupValues[5] }.ifEmpty { attr.groupValues[6] }
                fun rebuild(value: String): String {
                    val escaped = if (quote == "\"") value.replace("&", "&amp;").replace("\"", "&quot;")
                    else if (quote == "'") value.replace("&", "&amp;").replace("'", "&#39;")
                    else value.replace("&", "&amp;").replace("\"", "%22").replace("'", "%27").replace(" ", "%20")
                    return "$attrName$eq$quote$escaped$quote"
                }
                if (lowerAttr == "style") {
                    val rewritten = rewriteCss(rawValue, baseUrl, localPath, loadLocal)
                    return@replace if (rewritten == rawValue) attr.value else rebuild(rewritten)
                }
                val want = when (lowerTag) {
                    "script", "img", "source", "audio", "track", "embed", "input", "video" ->
                        lowerAttr in setOf("src", "srcset", "poster")
                    "link" -> lowerAttr == "href" && relValue.lowercase(Locale.ROOT).let { rel ->
                        val tokens = rel.split(Regex("\\s+")).filter { it.isNotEmpty() }
                        tokens.isEmpty() || tokens.none { it in SKIPPED_LINK_RELS }
                    }
                    else -> false
                }
                if (!want) return@replace attr.value
                val rewritten: String = if (lowerAttr == "srcset") {
                    rewriteSrcset(rawValue) { raw -> mapReference(raw) ?: raw }
                } else {
                    mapReference(rawValue) ?: rawValue
                }
                if (rewritten == rawValue) attr.value else rebuild(rewritten)
            }
            "<$tagName$newAttrs$closing>"
        }
    }

    private fun rewriteSrcset(raw: String, mapUrl: (String) -> String): String {
        if (raw.isBlank() || raw.contains("data:")) return raw
        return raw.split(',').joinToString(", ") { candidate ->
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) return@joinToString ""
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            val mapped = mapUrl(parts[0])
            if (parts.size > 1) "$mapped ${parts[1]}" else mapped
        }
    }

    /**
     * Rewrites CSS url(...) and quoted @import references. [loadLocal] returns
     * the app-relative local path of a same-origin fetched resource, or null on
     * fetch failure (in which case the absolute original URL is kept so an
     * imported site with network capability can still load it online).
     */
    private fun rewriteCss(
        css: String,
        baseUrl: URL,
        localPath: String,
        loadLocal: (URL, Boolean) -> String?,
    ): String {
        fun resolveTarget(raw: String, cssHint: Boolean): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !isFetchableReference(trimmed)) return null
            val resolved = resolveUrl(baseUrl, trimmed) ?: return null
            if (!isHttp(resolved)) return null
            if (!Origin.of(resolved).sameAs(Origin.of(baseUrl))) return null
            val local = loadLocal(resolved, cssHint)
            return if (local != null) encodeRelativePath(relativeLocalPath(localPath, local)) else resolved.toExternalForm()
        }
        var out = CSS_URL_REGEX.replace(css) { match ->
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
            val mapped = resolveTarget(raw, cssHint = false) ?: return@replace match.value
            val quote = if (match.value.contains("'") && !match.value.contains("\"")) "'" else "\""
            "url($quote${mapped.replace(quote, "%22")}$quote)"
        }
        out = CSS_IMPORT_REGEX.replace(out) { match ->
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val mapped = resolveTarget(raw, cssHint = true) ?: return@replace match.value
            val quote = if (match.value.contains("'") && !match.value.contains("\"")) "'" else "\""
            "@import $quote${mapped.replace(quote, "%22")}$quote"
        }
        return out
    }

    private fun extractTitle(html: String): String? {
        val raw = TITLE_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val stripped = raw.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
            .replace(Regex("\\s+"), " ").trim()
        return stripped.takeIf { it.isNotEmpty() }
    }

    private fun sanitizeSiteName(raw: String): String {
        val cleaned = raw.filterNot { Character.isISOControl(it) }.replace(Regex("\\s+"), " ").trim().trim('.')
        val limited = cleaned.takeCodePoints(32).trim()
        return limited.ifEmpty { "导入的站点" }
    }

    private fun findBaseHref(html: String): String? {
        val baseTag = BASE_TAG_REGEX.find(html)?.value ?: return null
        var href: String? = null
        ATTR_REGEX.findAll(baseTag).forEach { attr ->
            if (attr.groupValues[1].lowercase(Locale.ROOT) == "href") {
                href = attr.groupValues[4].ifEmpty { attr.groupValues[5] }.ifEmpty { attr.groupValues[6] }.trim()
            }
        }
        return href?.takeIf { it.isNotEmpty() }
    }

    private fun isIconRel(rel: String): Boolean {
        val tokens = rel.lowercase(Locale.ROOT).split(Regex("\\s+"))
        return "icon" in tokens || "apple-touch-icon" in tokens || "mask-icon" in tokens
    }

    private fun isUsableIcon(local: String): Boolean {
        val lower = local.lowercase(Locale.ROOT)
        return lower.endsWith(".png") || lower.endsWith(".svg")
    }

    private fun isFetchableReference(raw: String): Boolean {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:") ||
            lower.startsWith("mailto:") || lower.startsWith("tel:") || lower.startsWith("about:") ||
            lower.startsWith("#")
        ) return false
        return true
    }

    private fun resolveUrl(base: URL, raw: String): URL? {
        val cleaned = raw.trim().replace("\n", "").replace("\r", "")
        if (cleaned.isEmpty()) return null
        return try {
            val uri = base.toURI().resolve(URI(cleaned))
            uri.toURL()
        } catch (_: Exception) {
            try {
                URL(base, cleaned)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun isHttp(url: URL): Boolean {
        val p = url.protocol.lowercase(Locale.ROOT)
        return p == "http" || p == "https"
    }

    private fun looksLikeZip(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) return false
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        return (b2 == 3 && b3 == 4) || (b2 == 5 && b3 == 6) || (b2 == 7 && b3 == 8)
    }

    private fun looksLikeHtml(bytes: ByteArray): Boolean {
        val prefix = String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8)
            .removePrefix("\uFEFF").trimStart().lowercase(Locale.ROOT)
        return prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || prefix.contains("<html") || prefix.startsWith("<!--")
    }

    private fun decodeText(bytes: ByteArray, contentType: String): String {
        val charsetName = Regex("charset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1)
        val charset: Charset = runCatching { charsetName?.let { Charset.forName(it) } }.getOrNull() ?: Charsets.UTF_8
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    private fun canonicalKey(url: URL): String {
        val scheme = url.protocol.lowercase(Locale.ROOT)
        val host = url.host.orEmpty().lowercase(Locale.ROOT)
        val port = if (url.port == -1) "" else ":${url.port}"
        val rawPath = runCatching { url.toURI().rawPath }.getOrNull()?.ifEmpty { "/" } ?: "/"
        val query = url.query?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$rawPath$query"
    }

    private fun mapLocalPath(url: URL, isDocument: Boolean): String {
        val uri = runCatching { url.toURI() }.getOrNull() ?: throw AppUrlImportException("网址路径无效。")
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        val endsWithSlash = rawPath.endsWith("/")
        val decodedSegments = rawPath.split('/').filter { it.isNotEmpty() }.map { raw ->
            try {
                URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                throw AppUrlImportException("网址路径编码无效。")
            }
        }
        val safeSegments = decodedSegments.toMutableList()
        if (safeSegments.any { it == "." || it == ".." || it.isEmpty() || it.contains('/') || it.contains('\\') || it.any { ch -> Character.isISOControl(ch) } }) {
            throw AppUrlImportException("网址路径包含不安全的片段。")
        }
        if (isDocument) {
            if (safeSegments.isEmpty()) {
                safeSegments.add("index.html")
            } else if (endsWithSlash) {
                safeSegments.add("index.html")
            } else if (!safeSegments.last().contains('.')) {
                safeSegments.add("index.html")
            }
        } else if (safeSegments.isEmpty() || endsWithSlash) {
            safeSegments.add("index.html")
        }
        if (safeSegments.isEmpty()) throw AppUrlImportException("无法映射网址路径。")
        var joined = safeSegments.joinToString("/")
        if (safeSegments.first() == "__pg__" || safeSegments.first().startsWith(".pg-tmp-") || joined == "app.json") {
            joined = "site-assets/$joined"
        }
        if (PathRules.validate(joined, allowRoot = false) !is PathRules.Parsed.Valid) {
            throw AppUrlImportException("网址路径无法保存为应用文件。")
        }
        return joined
    }

    private fun allocateLocalPath(url: URL, pathToUrl: Map<String, String>, key: String): String? {
        val base = try {
            mapLocalPath(url, isDocument = false)
        } catch (_: AppUrlImportException) {
            return null
        }
        val existingOwner = pathToUrl[base]
        if (existingOwner == null || existingOwner == key) return base
        val dir = base.substringBeforeLast('/', "")
        val name = base.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = (if (dir.isEmpty()) "" else "$dir/") + "$stem-$n$ext"
            val owner = pathToUrl[candidate]
            if (owner == null || owner == key) return candidate
            n += 1
        }
    }

    private fun relativeLocalPath(fromLocal: String, toLocal: String): String {
        val fromDir = fromLocal.substringBeforeLast('/', "")
        val fromSegments = if (fromDir.isEmpty()) emptyList() else fromDir.split('/')
        val toSegments = toLocal.split('/')
        var common = 0
        while (common < fromSegments.size && common < toSegments.size - 1 && fromSegments[common] == toSegments[common]) {
            common += 1
        }
        val ups = List(fromSegments.size - common) { ".." }
        return (ups + toSegments.drop(common)).joinToString("/").ifEmpty { "." }
    }

    private fun encodeRelativePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            if (segment == ".." || segment == ".") segment
            else URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private fun readBounded(input: InputStream, maxBytes: Int, tooLargeMessage: String): ByteArray {
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw AppUrlImportException(tooLargeMessage)
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun networkFailureMessage(error: Throwable): String = when (error) {
        is SocketTimeoutException -> "连接超时"
        is UnknownHostException -> "无法解析域名"
        is ConnectException -> "无法连接服务器"
        is SSLException -> "TLS 握手失败"
        is IOException -> "网络异常"
        else -> "网络异常"
    }

    private data class Origin(val scheme: String, val host: String, val port: Int) {
        fun sameAs(other: Origin): Boolean = scheme == other.scheme && host == other.host && port == other.port

        companion object {
            fun of(url: URL): Origin {
                val scheme = url.protocol.lowercase(Locale.ROOT)
                val port = if (url.port != -1) url.port else if (scheme == "https") 443 else 80
                return Origin(scheme, url.host.orEmpty().lowercase(Locale.ROOT), port)
            }
        }
    }

    companion object {
        const val MAX_URL_LENGTH = 2048
        const val MAX_REDIRECTS = 5
        const val MAX_ARCHIVE_DOWNLOAD_BYTES = 64 * 1024 * 1024
        const val MAX_HTML_BYTES = 8 * 1024 * 1024
        const val MAX_SITE_ASSET_BYTES = 16 * 1024 * 1024
        const val MAX_SITE_RESOURCES = 80
        private const val MANIFEST_RESERVE_BYTES = 16 * 1024L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val USER_AGENT = "AIPlaygroundImporter/1.0"

        private val TAG_REGEX = Regex("(?s)<([a-zA-Z][a-zA-Z0-9:-]*)(\\s[^<>]*?)?(/?)>")
        private val ATTR_REGEX = Regex("([a-zA-Z_:][-a-zA-Z0-9_:.]*)(\\s*=\\s*)(\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))")
        private val STYLE_BLOCK_REGEX = Regex("(?is)<style([^>]*)>(.*?)</style>")
        private val TITLE_REGEX = Regex("(?is)<title[^>]*>(.*?)</title>")
        private val BASE_TAG_REGEX = Regex("(?is)<base\\b[^>]*>")
        private val CSS_URL_REGEX = Regex("(?is)url\\(\\s*(?:\"([^\"]*)\"|'([^']*)'|([^)\"\\s]+))\\s*\\)")
        private val CSS_IMPORT_REGEX = Regex("(?is)@import\\s+(?:\"([^\"]*)\"|'([^']*)')")
        private val SKIPPED_LINK_RELS = setOf(
            "canonical", "alternate", "author", "help", "license", "next", "prev", "search",
            "preconnect", "dns-prefetch", "pingback", "shortlink", "me", "external",
        )
    }
}

private fun String.takeCodePoints(max: Int): String {
    if (codePointCount(0, length) <= max) return this
    val end = offsetByCodePoints(0, max)
    return substring(0, end)
}
