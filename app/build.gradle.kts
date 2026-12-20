import java.io.File
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing credentials live outside the repository. Point Gradle at the
// credentials file with -PpgReleaseSigningProperties=<absolute path> (or the
// PG_RELEASE_SIGNING_PROPERTIES environment variable); never commit the file,
// its passwords, or the keystore. Debug builds work without any signing input;
// release tasks fail early when no credentials file is supplied.
val releaseSigningPropertiesPath: String? =
    providers.gradleProperty("pgReleaseSigningProperties").orNull
        ?: System.getenv("PG_RELEASE_SIGNING_PROPERTIES")
val releaseSigningPropertiesFile: File? = releaseSigningPropertiesPath?.let {
    val candidate = File(it)
    if (candidate.isAbsolute) candidate else File(rootProject.projectDir, it)
}
val releaseTaskRequested: Boolean = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true)
}
if (releaseTaskRequested && releaseSigningPropertiesFile == null) {
    throw GradleException(
        "Release builds require release signing credentials outside the repository: " +
            "pass -PpgReleaseSigningProperties=<absolute path to release-signing.properties> " +
            "or set PG_RELEASE_SIGNING_PROPERTIES. The keystore/passwords must never be committed.",
    )
}
val releaseSigningValues: Properties? = releaseSigningPropertiesFile?.let { propertiesFile ->
    if (!propertiesFile.isFile) {
        throw GradleException(
            "Release signing properties file does not exist: ${propertiesFile.absolutePath}",
        )
    }
    Properties().apply {
        propertiesFile.inputStream().use { load(it) }
    }
}
fun releaseSigningValue(name: String, trim: Boolean = false): String {
    val raw = releaseSigningValues?.getProperty(name)
        ?: throw GradleException("Missing '$name' in release signing properties.")
    val value = if (trim) raw.trim() else raw
    if (value.isBlank()) throw GradleException("'$name' must not be blank in release signing properties.")
    return value
}
val releaseSigningStoreFile: File? = releaseSigningValues?.let {
    val rawPath = releaseSigningValue("storeFile", trim = true)
    val rawFile = File(rawPath)
    if (rawFile.isAbsolute) rawFile else File(releaseSigningPropertiesFile?.parentFile, rawPath)
}

/**
 * Content pipeline: renders versioned Markdown/Manual resources, injects
 * versions from ApiContract.kt and the shared-library manifest, validates
 * placeholders, Markdown tables/code fences/links and forbidden secret patterns,
 * then writes generated content consumed by DefaultContentProvider.
 */
abstract class GenerateHostContentTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apiContractFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apiRegistryFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val librariesManifestFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val docsContractFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val relayDeployPromptFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val src = sourceDir.get().asFile
        val outRoot = outputDir.get().asFile
        if (!src.isDirectory) throw GradleException("Content source directory is missing: ${src.absolutePath}")
        val contractText = docsContractFile.get().asFile.readText(Charsets.UTF_8)
        val apiContractText = apiContractFile.get().asFile.readText(Charsets.UTF_8)
        val registryText = apiRegistryFile.get().asFile.readText(Charsets.UTF_8)
        val librariesText = librariesManifestFile.get().asFile.readText(Charsets.UTF_8)

        fun version(name: String, pattern: String): String {
            val match = Regex(pattern).find(apiContractText)
                ?: throw GradleException("ApiContract.kt is missing $name")
            return match.groupValues[1]
        }
        val versions = mapOf(
            "API_VERSION" to version("API_VERSION", """const\s+val\s+API_VERSION\s*=\s*"([^"]+)""""),
            "SDK_VERSION" to version("SDK_VERSION", """const\s+val\s+SDK_VERSION\s*=\s*"([^"]+)""""),
            "MANUAL_VERSION" to version("MANUAL_VERSION", """const\s+val\s+MANUAL_VERSION\s*=\s*"([^"]+)""""),
            "CONTRACT_VERSION" to version("CONTRACT_VERSION", """const\s+val\s+CONTRACT_VERSION\s*=\s*"([^"]+)""""),
            "TOOL_SPEC_VERSION" to version("TOOL_SPEC_VERSION", """const\s+val\s+TOOL_SPEC_VERSION\s*=\s*(\d+)"""),
        )
        val toolCount = Regex("""(?m)^\s*ToolDefinition\($""").findAll(registryText).count()
        if (toolCount != 34) throw GradleException("Expected 34 ToolDefinition entries in ApiRegistry.kt, found $toolCount")
        fun libraryVersion(name: String): String {
            val match = Regex(""""name":\s*"${Regex.escape(name)}"[\s\S]*?"version":\s*"([^"]+)"""").find(librariesText)
                ?: throw GradleException("Shared library '$name' is missing from libraries/manifest.json")
            return match.groupValues[1]
        }
        val replacements = versions + mapOf(
            "TOOL_COUNT" to toolCount.toString(),
            "THREE_VERSION" to libraryVersion("three"),
            "RAPIER_VERSION" to libraryVersion("rapier3d-compat"),
        )
        val secretPatterns = listOf(
            "long key" to Regex("pgk_[A-Za-z0-9_-]{43}"),
            "direct ticket" to Regex("PGT1\\.[A-Za-z0-9_-]{30,}"),
            "relay ticket" to Regex("PGR1\\.[A-Za-z0-9_-]{30,}"),
            "phone id" to Regex("ph_[A-Za-z0-9_-]{22}"),
            "private key" to Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
            "ssh key" to Regex("ssh-rsa\\s+AAAA"),
            "access key" to Regex("AKIA[0-9A-Z]{16}"),
            "credential assignment" to Regex("(?i)(password|passwd|secret)\\s*[:=]\\s*[A-Za-z0-9_!@#\$%^&*.-]{6,}"),
        )
        val unresolvedPattern = Regex("\\{\\{[A-Z0-9_]+\\}\\}")

        fun render(raw: String, origin: String): String {
            var rendered = raw
            for ((key, value) in replacements) rendered = rendered.replace("{{$key}}", value)
            val unresolved = unresolvedPattern.find(rendered)
            if (unresolved != null) {
                throw GradleException("$origin contains unresolved placeholder ${unresolved.value}")
            }
            return rendered
        }
        fun validateText(text: String, origin: String) {
            for ((label, pattern) in secretPatterns) {
                if (pattern.containsMatchIn(text)) {
                    throw GradleException("$origin contains a forbidden sensitive pattern: $label")
                }
            }
            if (unresolvedPattern.containsMatchIn(text)) {
                throw GradleException("$origin contains an unresolved placeholder")
            }
        }
        fun cellCount(line: String): Int =
            line.trim().removePrefix("|").removeSuffix("|").split("|").size
        fun validateMarkdown(text: String, origin: String, sourceFile: File) {
            validateText(text, origin)
            val lines = text.lines()
            val fenceCount = lines.count { it.trimStart().startsWith("```") }
            if (fenceCount % 2 != 0) throw GradleException("$origin has an unbalanced code fence ($fenceCount markers)")
            var index = 0
            while (index < lines.size) {
                if (lines[index].trimStart().startsWith("|")) {
                    val block = mutableListOf<String>()
                    while (index < lines.size && lines[index].trimStart().startsWith("|")) {
                        block += lines[index].trim()
                        index += 1
                    }
                    if (block.size < 2) throw GradleException("$origin has a table without a separator row: ${block.first()}")
                    val counts = block.map(::cellCount).distinct()
                    if (counts.size != 1 || counts.first() < 2) {
                        throw GradleException("$origin has a table with inconsistent cell counts: ${block.first()}")
                    }
                    val separatorCells = block[1].trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
                    if (separatorCells.any { !Regex("^:?-{3,}:?$").matches(it) }) {
                        throw GradleException("$origin has an invalid table separator row: ${block[1]}")
                    }
                } else {
                    index += 1
                }
            }
            val linkPattern = Regex("\\[[^\\]]+\\]\\(([^)]+)\\)")
            for (match in linkPattern.findAll(text)) {
                val target = match.groupValues[1].trim()
                when {
                    target.isEmpty() -> throw GradleException("$origin has an empty link")
                    target.startsWith("#") -> Unit
                    target.startsWith("https://") || target.startsWith("http://") -> Unit
                    target.startsWith("/api/") -> {
                        val path = target.substringBefore("#").substringBefore("?")
                        if (!contractText.contains(path)) {
                            throw GradleException("$origin links to undocumented API path: $target")
                        }
                    }
                    target.startsWith("/") -> throw GradleException("$origin has an unsupported absolute link: $target")
                    else -> {
                        val relative = File(target.substringBefore("#"))
                        val resolved = if (relative.isAbsolute) relative else File(sourceFile.parentFile, relative.path)
                        if (!resolved.isFile) throw GradleException("$origin has a broken relative link: $target")
                    }
                }
            }
        }

        fun readRequired(name: String): String {
            val file = File(src, name)
            if (!file.isFile) throw GradleException("Required content source is missing: ${file.absolutePath}")
            return file.readText(Charsets.UTF_8)
        }
        fun renderFile(name: String, origin: String, outputName: String, markdown: Boolean = true): String {
            val sourceFile = File(src, name)
            val rendered = render(readRequired(name), origin)
            if (markdown) validateMarkdown(rendered, origin, sourceFile) else validateText(rendered, origin)
            val outputFile = File(outRoot, outputName)
            outputFile.parentFile.mkdirs()
            outputFile.writeText(rendered, Charsets.UTF_8)
            return rendered
        }
        fun jsonQuote(value: String): String = buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) append(String.format("\\u%04x", ch.code)) else append(ch)
                }
            }
            append('"')
        }
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        outRoot.deleteRecursively()
        outRoot.mkdirs()

        val expectedTopics = listOf(
            "overview", "manifest", "permissions", "api/files", "api/motion", "api/haptics",
            "api/camera", "api/env", "api/location", "rendering", "physics", "audio",
            "performance", "templates", "limits", "errors", "debugging",
        )
        val topics = readRequired("topics.tsv").lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split("|").map { it.trim() }
                if (parts.size != 3 || parts.any { it.isEmpty() }) {
                    throw GradleException("topics.tsv row must have 3 non-empty columns: $line")
                }
                parts
            }
        if (topics.map { it[0] } != expectedTopics) {
            throw GradleException("topics.tsv must list exactly the 17 expected topics in order")
        }
        val generatedFiles = mutableMapOf<String, ByteArray>()

        val bootstrap = renderFile("bootstrap.md", "bootstrap.md", "content/bootstrap.md")
        val fileGuide = renderFile("file-guide.md", "file-guide.md", "content/file-guide.md")
        val quickstart = renderFile("quickstart.md", "quickstart.md", "content/quickstart.md")
        val userGuide = renderFile("user-guide.md", "user-guide.md", "content/user-guide.md")
        val agentGuide = renderFile("agent-guide.md", "agent-guide.md", "content/agent-guide.md")
        // Keep generatedFiles in sync with files written by renderFile for the manifest.
        generatedFiles["content/bootstrap.md"] = bootstrap.toByteArray(Charsets.UTF_8)
        generatedFiles["content/file-guide.md"] = fileGuide.toByteArray(Charsets.UTF_8)
        generatedFiles["content/quickstart.md"] = quickstart.toByteArray(Charsets.UTF_8)
        generatedFiles["content/user-guide.md"] = userGuide.toByteArray(Charsets.UTF_8)
        generatedFiles["content/agent-guide.md"] = agentGuide.toByteArray(Charsets.UTF_8)
        // Canonical relay deployment prompt maintained with the reference relay
        // (relay-reference/DEPLOY_PROMPT.md). It contains embedded JS source, so
        // it is packaged verbatim rather than validated as an API Markdown topic.
        val relayDeployPrompt = relayDeployPromptFile.get().asFile.readText(Charsets.UTF_8)
        val relayPromptFile = File(outRoot, "content/relay-deploy-prompt.md")
        relayPromptFile.writeText(relayDeployPrompt, Charsets.UTF_8)
        generatedFiles["content/relay-deploy-prompt.md"] = relayDeployPrompt.toByteArray(Charsets.UTF_8)

        for ((id, title, summary) in topics) {
            val sourceName = if (id == "api/files") "file-guide.md" else "topics/${id.replace('/', '-')}.md"
            val outputName = "content/topics/${id.replace('/', '-')}.md"
            val sourceFile = File(src, sourceName)
            val sourceRendered = render(readRequired(sourceName), "topic $id")
            validateMarkdown(sourceRendered, "topic $id", sourceFile)
            val footer = "\n\n---\n\n内容版本：Manual ${versions.getValue("MANUAL_VERSION")} · SDK ${versions.getValue("SDK_VERSION")}。相关入口：[Manual](/api/v1/manual)、[主题目录](/api/v1/manual/topics)、[文件指南](/api/v1/file-guide)。\n"
            val rendered = sourceRendered + footer
            validateMarkdown(rendered, "topic $id (with footer)", sourceFile)
            val outputFile = File(outRoot, outputName)
            outputFile.parentFile.mkdirs()
            outputFile.writeText(rendered, Charsets.UTF_8)
            generatedFiles[outputName] = rendered.toByteArray(Charsets.UTF_8)
            if (title.isEmpty() || summary.isEmpty()) throw GradleException("topic $id has empty title/summary")
        }

        val manualJson = buildString {
            append("{\n")
            append("  \"version\": ").append(jsonQuote(versions.getValue("MANUAL_VERSION"))).append(",\n")
            append("  \"title\": \"AI Playground 使用手册\",\n")
            append("  \"quickstart\": ").append(jsonQuote(quickstart)).append(",\n")
            append("  \"userGuide\": ").append(jsonQuote(userGuide)).append(",\n")
            append("  \"agentGuide\": ").append(jsonQuote(agentGuide)).append(",\n")
            append("  \"topics\": [\n")
            topics.forEachIndexed { index, (id, title, summary) ->
                append("    {\"id\": ").append(jsonQuote(id))
                    .append(", \"title\": ").append(jsonQuote(title))
                    .append(", \"summary\": ").append(jsonQuote(summary)).append("}")
                append(if (index == topics.lastIndex) "\n" else ",\n")
            }
            append("  ],\n")
            append("  \"toolSpecUrl\": \"/api/v1/agent-tools\",\n")
            append("  \"fileGuideUrl\": \"/api/v1/file-guide\"\n")
            append("}\n")
        }
        validateText(manualJson, "manual.json")
        val manualFile = File(outRoot, "content/manual.json")
        manualFile.writeText(manualJson, Charsets.UTF_8)
        generatedFiles["content/manual.json"] = manualJson.toByteArray(Charsets.UTF_8)

        val manifestJson = buildString {
            append("{\n")
            append("  \"contentVersion\": ").append(jsonQuote(versions.getValue("MANUAL_VERSION"))).append(",\n")
            append("  \"apiVersion\": ").append(jsonQuote(versions.getValue("API_VERSION"))).append(",\n")
            append("  \"sdkVersion\": ").append(jsonQuote(versions.getValue("SDK_VERSION"))).append(",\n")
            append("  \"contractVersion\": ").append(jsonQuote(versions.getValue("CONTRACT_VERSION"))).append(",\n")
            append("  \"toolSpecVersion\": ").append(versions.getValue("TOOL_SPEC_VERSION")).append(",\n")
            append("  \"toolCount\": ").append(toolCount).append(",\n")
            append("  \"libraries\": {\"three\": ").append(jsonQuote(replacements.getValue("THREE_VERSION")))
                .append(", \"rapier3d-compat\": ").append(jsonQuote(replacements.getValue("RAPIER_VERSION"))).append("},\n")
            append("  \"files\": [\n")
            val entries = generatedFiles.toSortedMap()
            entries.entries.forEachIndexed { index, entry ->
                append("    {\"path\": ").append(jsonQuote(entry.key))
                    .append(", \"bytes\": ").append(entry.value.size)
                    .append(", \"sha256\": ").append(jsonQuote(sha256(entry.value))).append("}")
                append(if (index == entries.size - 1) "\n" else ",\n")
            }
            append("  ]\n")
            append("}\n")
        }
        validateText(manifestJson, "content manifest")
        File(outRoot, "content/manifest.json").writeText(manifestJson, Charsets.UTF_8)
    }
}

val contentSourceDirProvider = providers.provider {
    val override = providers.gradleProperty("pgContentSourceDir").orNull
    if (override != null) file(override) else layout.projectDirectory.dir("src/main/content").asFile
}
val contentOutputDirProvider = providers.provider {
    val override = providers.gradleProperty("pgContentOutputDir").orNull
    if (override != null) file(override) else layout.buildDirectory.dir("generated/pg-content").get().asFile
}
val generateHostContent = tasks.register<GenerateHostContentTask>("generateHostContent") {
    sourceDir.set(layout.dir(contentSourceDirProvider))
    outputDir.set(layout.dir(contentOutputDirProvider))
    apiContractFile.set(layout.projectDirectory.file("src/main/java/com/aiplayground/host/core/ApiContract.kt"))
    apiRegistryFile.set(layout.projectDirectory.file("src/main/java/com/aiplayground/host/api/ApiRegistry.kt"))
    librariesManifestFile.set(layout.projectDirectory.file("src/main/assets/libraries/manifest.json"))
    docsContractFile.set(layout.projectDirectory.file("../docs/API_CONTRACT.md"))
    relayDeployPromptFile.set(layout.projectDirectory.file("../relay-reference/DEPLOY_PROMPT.md"))
}
tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("process") && name.endsWith("JavaRes"))) {
        dependsOn(generateHostContent)
    }
}

android {
    namespace = "com.aiplayground.host"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiplayground.host"
        minSdk = 28
        targetSdk = 36
        versionCode = 14
        versionName = "2.10.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (releaseSigningValues != null) {
            create("release") {
                storeFile = releaseSigningStoreFile
                storePassword = releaseSigningValue("storePassword")
                keyAlias = releaseSigningValue("keyAlias", trim = true)
                keyPassword = releaseSigningValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
            )
        }
    }

    sourceSets {
        // Generated by the content pipeline (generateHostContent) and
        // packaged as Java resources so DefaultContentProvider can read them in
        // both JVM tests and the Android process.
        getByName("main").resources.srcDir(layout.buildDirectory.dir("generated/pg-content"))
        // Expose docs/API_CONTRACT.md and docs/schemas/*.json to JVM unit tests as
        // contract guard resources; this does not package them into the APK.
        getByName("test").resources.srcDir("../docs")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)
    implementation(libs.jsch)
    implementation(libs.bouncycastle.bcprov)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
