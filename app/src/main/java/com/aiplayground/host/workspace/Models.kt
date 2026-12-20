package com.aiplayground.host.workspace

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Normalized/effective manifest (contract 2.1). Required fields are emitted by
 * serialization; optional icon is omitted when null (explicitNulls=false).
 */
@Serializable
data class Manifest(
    val schema: Int,
    val id: String,
    val name: String,
    val icon: String?,
    val entry: String,
    val permissions: List<String>,
    val orientation: String,
    val keepAwake: Boolean,
    val description: String? = null,
    val category: String? = null,
    val tags: List<String> = emptyList(),
)

@Serializable
data class AppSummary(
    val id: String,
    val name: String,
    val permissions: List<String>,
    val revision: Long,
    val sizeBytes: Long,
    val updatedAt: String,
    @Transient val description: String? = null,
    @Transient val icon: String? = null,
    @Transient val category: String? = null,
    @Transient val tags: List<String> = emptyList(),
    @Transient val favorite: Boolean = false,
)

@Serializable
data class AppDetail(
    val appId: String,
    val manifest: Manifest,
    val revision: Long,
    val sizeBytes: Long,
    val createdAt: String,
    val updatedAt: String,
    val creationPrompt: String? = null,
)

@Serializable
data class FileEntry(
    val path: String,
    val name: String,
    val type: String,
    val sizeBytes: Long,
    val modifiedAt: String,
    val sha256: String? = null,
)

@Serializable
data class FileMetadata(
    val path: String,
    val name: String,
    val type: String,
    val sizeBytes: Long,
    val revision: Long,
    val modifiedAt: String,
    val sha256: String? = null,
)

@Serializable
data class FileListResponse(
    val appId: String,
    val path: String,
    val revision: Long,
    val entries: List<FileEntry>,
)

@Serializable
data class DeleteResult(
    val path: String,
    val type: String,
    val revision: Long,
    val deletedEntries: Int,
)

@Serializable
data class SnapshotInfo(
    val snapshotId: String,
    val appId: String,
    val reason: String,
    val label: String? = null,
    val createdAt: String,
    val revision: Long,
    val sizeBytes: Long,
)

@Serializable
data class SnapshotListResponse(
    val appId: String,
    val snapshots: List<SnapshotInfo>,
)

@Serializable
data class TrashEntry(
    val trashId: String,
    val appId: String,
    val name: String,
    val revision: Long,
    val deletedAt: String,
    val expiresAt: String,
    val sizeBytes: Long,
)

@Serializable
data class TrashListResponse(
    val trash: List<TrashEntry>,
)

@Serializable
data class ClearDataResult(
    val cleared: Boolean,
    val appId: String,
)

@Serializable
data class FileSearchResult(
    val appId: String,
    val query: String,
    val matches: List<FileEntry>,
)

/** Result of a patch operation; route builds FileMetadata + replacedCount. */
data class PatchOutcome(
    val metadata: FileMetadata,
    val replacedCount: Int,
)

/** Result of reading raw content with its metadata (route maps Content-Type/headers). */
data class FileReadOutcome(
    val metadata: FileMetadata,
    val bytes: ByteArray,
)
