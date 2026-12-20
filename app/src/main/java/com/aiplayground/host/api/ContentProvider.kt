package com.aiplayground.host.api

import com.aiplayground.host.settings.ForegroundSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Versioned public/Agent content. P1-04 generates these resources at build time
 * from `app/src/main/content` (see GenerateHostContentTask): versions and paths
 * are injected from ApiContract.kt and the shared-library manifest, and content
 * is validated before packaging.
 */
interface ContentProvider {
    val version: String
    fun bootstrapMarkdown(): String
    fun fileGuideMarkdown(): String
    fun manualJson(): JsonObject
    fun topicsJson(): JsonArray
    fun topicMarkdown(topicId: String): String?
    fun toolSpecJson(settings: ForegroundSettings): JsonObject = ToolSpec.build(settings, version)
    fun relayDeployPromptMarkdown(): String = ""
}

data class ManualTopic(val id: String, val title: String, val summary: String)

object DefaultContentProvider : ContentProvider {
    private val content: LoadedContent by lazy { LoadedContent.load() }

    override val version: String
        get() = content.manual.getValue("version").jsonPrimitive.content

    override fun bootstrapMarkdown(): String = content.bootstrap

    override fun fileGuideMarkdown(): String = content.fileGuide

    override fun manualJson(): JsonObject = content.manual

    override fun topicsJson(): JsonArray = content.manual.getValue("topics").jsonArray

    override fun topicMarkdown(topicId: String): String? = content.topics[topicId]

    override fun relayDeployPromptMarkdown(): String = content.relayDeployPrompt
}

private class LoadedContent(
    val manual: JsonObject,
    val bootstrap: String,
    val fileGuide: String,
    val topics: Map<String, String>,
    val relayDeployPrompt: String,
) {
    companion object {
        fun load(): LoadedContent {
            val manual = Json.parseToJsonElement(readResource("content/manual.json")).jsonObject
            val version = manual.getValue("version").jsonPrimitive.content
            check(version == com.aiplayground.host.core.ApiContract.MANUAL_VERSION) {
                "Generated manual.json version $version does not match ApiContract.MANUAL_VERSION"
            }
            val topics = manual.getValue("topics").jsonArray.associate { element ->
                val id = element.jsonObject.getValue("id").jsonPrimitive.content
                id to readResource("content/topics/${id.replace('/', '-')}.md")
            }
            return LoadedContent(
                manual = manual,
                bootstrap = readResource("content/bootstrap.md"),
                fileGuide = readResource("content/file-guide.md"),
                topics = topics,
                relayDeployPrompt = readResource("content/relay-deploy-prompt.md"),
            )
        }

        private fun readResource(name: String): String {
            val stream = DefaultContentProvider::class.java.classLoader?.getResourceAsStream(name)
                ?: error("Generated content resource is missing: $name (run the P1-04 content pipeline)")
            return stream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }
}
