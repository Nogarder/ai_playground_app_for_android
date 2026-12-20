package com.aiplayground.host.workspace

import com.aiplayground.host.core.ApiContract
import com.aiplayground.host.core.TemplateInfo

/**
 * Template resources for POST /apps. Implementations return files excluding
 * app.json (the store writes the manifest with the generated appId and name).
 */
interface TemplateRepository {
    val templates: List<TemplateInfo>
    /** Template files keyed by app-relative path. Must not include app.json. */
    fun files(templateId: String): Map<String, ByteArray>
}

/**
 * Built-in MVP templates (P1-10): blank, sensor, camera, physics-3d, audio.
 * Shared offline libraries (Three.js 0.187.0, Rapier3D 0.21.0) are packaged
 * under assets/libraries and exposed read-only at /__pg__/libs/... by the
 * runtime asset server.
 */
object MvpTemplateRepository : TemplateRepository {
    override val templates: List<TemplateInfo> = ApiContract.DEFAULT_TEMPLATES

    override fun files(templateId: String): Map<String, ByteArray> {
        require(templateId in SUPPORTED) { "unknown template $templateId" }
        return mapOf(
            "index.html" to BuiltinTemplatePages.page(templateId).toByteArray(Charsets.UTF_8),
            "style.css" to BuiltinTemplatePages.styleCss().toByteArray(Charsets.UTF_8),
            "icon.png" to TemplateIcons.png(templateId),
        )
    }

    private val SUPPORTED = setOf("blank", "sensor", "camera", "physics-3d", "audio")
}
