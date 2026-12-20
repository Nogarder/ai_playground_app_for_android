package com.aiplayground.host.core

/**
 * Phase 1 contract constants. Keep in sync with docs/API_CONTRACT.md and
 * docs/schemas/phase1-api.schema.json (guarded by contract tests).
 */
object ApiContract {
    const val API_VERSION = "v1"
    const val SDK_VERSION = "2.10.0"
    const val MANUAL_VERSION = "2.10.0"
    const val CONTRACT_VERSION = "2.10.0"
    const val TOOL_SPEC_VERSION = 4
    const val API_PREFIX = "/api/v1"
    const val DEFAULT_PORT = 8765

    const val MAX_JSON_BODY_BYTES = 1_048_576
    const val MAX_WRITE_JSON_BODY_BYTES = 45_088_768
    const val MAX_FILE_BYTES = 33_554_432
    const val MAX_APP_BYTES = 209_715_200
    const val MAX_WORKSPACE_BYTES = 1_073_741_824
    const val MAX_CREATION_PROMPT_CHARS = 8000

    const val TOKEN_PREFIX = "pgk_"
    const val TOKEN_LENGTH = 47 // "pgk_" + 43 Base64URL chars (32 random bytes, no padding)
    val TOKEN_REGEX = Regex("^pgk_[A-Za-z0-9_-]{43}$")
    const val TICKET_PREFIX = "PGT1."

    val TEMPLATE_IDS = listOf("blank", "sensor", "camera", "physics-3d", "audio")
    val ALLOWED_PERMISSIONS = setOf("motion", "haptics", "network", "camera", "microphone", "location")
    val APP_ID_REGEX = Regex("^[a-z][a-z0-9-]{1,30}[a-z0-9]$")

    val DEFAULT_TEMPLATES: List<TemplateInfo> = listOf(
        TemplateInfo("blank", "空白应用", "空白页面与基础样式，适合从零开始。", "index.html", emptyList(), "工具", listOf("空白模板")),
        TemplateInfo("sensor", "传感器", "运动传感器与触觉反馈示例。", "index.html", listOf("motion", "haptics"), "工具", listOf("传感器", "运动")),
        TemplateInfo("camera", "相机", "相机预览与抓帧示例。", "index.html", listOf("camera"), "工具", listOf("相机", "拍照")),
        TemplateInfo("physics-3d", "3D 物理", "Three.js + Rapier3D 的实例化刚体、地面与固定步长示例。", "index.html", emptyList(), "游戏", listOf("3D", "物理")),
        TemplateInfo("audio", "音频", "Web Audio 交互与音效示例。", "index.html", emptyList(), "娱乐", listOf("音频", "音乐")),
    )
}

data class TemplateInfo(
    val id: String,
    val name: String,
    val description: String,
    val entry: String,
    val permissions: List<String>,
    val category: String? = null,
    val tags: List<String> = emptyList(),
    val kind: String = "template",
    val readOnly: Boolean = true,
    val userVisible: Boolean = false,
)
