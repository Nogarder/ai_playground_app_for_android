package com.aiplayground.host.api

import com.aiplayground.host.core.ApiContract

/**
 * Single source of truth for Phase 1 API route templates. Tool metadata in
 * ApiRegistry and the Ktor router both use these constants.
 */
object ApiPaths {
    private const val ROOT = ApiContract.API_PREFIX
    const val HTTP_ROOT = "/"
    const val API_ROOT_GUIDE = ROOT
    const val ROOT_PATH = ROOT
    const val BOOTSTRAP = "$ROOT/bootstrap"
    const val FILE_GUIDE = "$ROOT/file-guide"
    const val HANDSHAKE = "$ROOT/handshake"
    const val AGENT_TOOLS = "$ROOT/agent-tools"
    const val INFO = "$ROOT/info"
    const val MANUAL = "$ROOT/manual"
    const val MANUAL_TOPICS = "$ROOT/manual/topics"
    const val MANUAL_TOPIC = "$ROOT/manual/topics/{topicId}"
    const val TEMPLATES = "$ROOT/templates"
    const val APPS = "$ROOT/apps"
    const val APP_DETAIL = "$ROOT/apps/{appId}"
    const val APP_DATA = "$ROOT/apps/{appId}/data"
    const val APP_SNAPSHOTS = "$ROOT/apps/{appId}/snapshots"
    const val APP_SNAPSHOT_RESTORE = "$ROOT/apps/{appId}/snapshots/{snapshotId}/restore"
    const val TRASH = "$ROOT/trash"
    const val TRASH_RESTORE = "$ROOT/trash/{trashId}/restore"
    const val APP_FILES = "$ROOT/apps/{appId}/files"
    const val APP_FILE_STAT = "$ROOT/apps/{appId}/files/stat"
    const val APP_FILE_SEARCH = "$ROOT/apps/{appId}/files/search"
    const val APP_FILE_CONTENT = "$ROOT/apps/{appId}/files/content"
    const val APP_FILE_WRITE = "$ROOT/apps/{appId}/files/write"
    const val APP_FILE_PATCH = "$ROOT/apps/{appId}/files/patch"
    const val APP_FILE_MKDIR = "$ROOT/apps/{appId}/files/mkdir"
    const val APP_FILE_MOVE = "$ROOT/apps/{appId}/files/move"
    const val APP_FILE_COPY = "$ROOT/apps/{appId}/files/copy"
    const val APP_RUN = "$ROOT/apps/{appId}/run"
    const val APP_RELOAD = "$ROOT/apps/{appId}/reload"
    const val APP_STOP = "$ROOT/apps/{appId}/stop"
    const val APP_LOGS = "$ROOT/apps/{appId}/logs"
    const val APP_SCREENSHOT = "$ROOT/apps/{appId}/screenshot"
    const val APP_EVAL = "$ROOT/apps/{appId}/eval"
    const val APP_PERF = "$ROOT/apps/{appId}/perf"
}
