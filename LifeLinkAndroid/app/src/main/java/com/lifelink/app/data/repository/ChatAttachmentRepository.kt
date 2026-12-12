package com.lifelink.app.data.repository

import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.lifelink.app.data.local.ChatAttachmentUploadEntity
import com.lifelink.app.data.local.ChatAttachmentUploadJournalDao
import com.lifelink.app.data.local.ChatAttachmentUploadState
import com.lifelink.app.data.local.ChatOutboxRepository
import com.lifelink.app.data.local.enqueueChatAttachmentRecovery
import com.lifelink.app.data.remote.AttachmentRegistrationRequest
import com.lifelink.app.data.remote.ChatStorageFunctionRequest
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.data.remote.SupabaseStorageApi
import com.lifelink.app.domain.ChatAttachment
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

private const val UPLOAD_PROCESSOR_LEASE_MILLIS = 3 * 60 * 1000L
private const val UPLOAD_FOREGROUND_RETRY_ATTEMPTS = 240
private const val UPLOAD_FOREGROUND_RETRY_DELAY_MILLIS = 250L
private const val MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024
private const val MAX_ATTACHMENT_PIXELS = 20_000_000L
private const val MAX_DECODED_IMAGE_PIXELS = 8_000_000L
private const val STREAM_BUFFER_SIZE_BYTES = 8 * 1024
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CONFLICT = 409
private const val JPEG_SIGNATURE_LENGTH = 3
private const val PNG_SIGNATURE_LENGTH = 8
private const val WEBP_HEADER_LENGTH = 12
private const val WEBP_FORMAT_OFFSET = 8
private const val DISPLAY_NAME_MAX_LENGTH = 48
private const val JPEG_QUALITY = 90
private const val PNG_QUALITY = 100
private val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1)

private data class PreparedChatImage(
    val bytes: ByteArray,
    val mimeType: String,
    val extension: String,
    val fileName: String,
    val sha256: String,
)

internal fun chatAttachmentCacheDirectory(context: Context, ownerId: String): File {
    val key = MessageDigest.getInstance("SHA-256")
        .digest(ownerId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return File(context.cacheDir, "chat-attachments/$key")
}

internal fun chatAttachmentStagingDirectory(context: Context, ownerId: String): File {
    val key = MessageDigest.getInstance("SHA-256")
        .digest(ownerId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return File(context.noBackupFilesDir, "chat-attachment-uploads/$key")
}

internal fun pruneUnjournaledChatAttachmentStagingFiles(
    directory: File,
    journaledFilePaths: Set<String>,
): Int {
    if (!directory.isDirectory) return 0
    val canonicalDirectory = directory.canonicalFile
    val referencedPaths = journaledFilePaths.mapNotNull { path ->
        runCatching { File(path).canonicalPath }.getOrNull()
    }.toSet()
    var removed = 0
    directory.listFiles()?.forEach { candidate ->
        if (!candidate.isFile) return@forEach
        val canonical = candidate.canonicalFile
        if (canonical.parentFile != canonicalDirectory || canonical.path in referencedPaths) return@forEach
        val name = candidate.name
        val extension = name.substringAfterLast('.', missingDelimiterValue = "")
        if (extension !in setOf("jpg", "png", "webp", "tmp")) return@forEach
        val id = name.substringBeforeLast('.', missingDelimiterValue = "")
        val canonicalId = runCatching { UUID.fromString(id).toString() }.getOrNull()
        if (!canonicalId.equals(id, ignoreCase = true)) return@forEach
        if (candidate.delete()) removed += 1
    }
    return removed
}

internal fun resolveChatAttachmentStagedFile(
    directory: File,
    ownerId: String,
    entry: ChatAttachmentUploadEntity,
): File {
    require(ownerId.isNotBlank() && entry.ownerId == ownerId)
    require(entry.conversationId.isNotBlank())
    require(entry.sizeBytes in 1L..MAX_ATTACHMENT_BYTES.toLong())
    require(entry.sha256.matches(Regex("^[0-9a-f]{64}$")))
    val extension = when (entry.mimeType) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> throw IllegalArgumentException("Unsupported staged attachment type.")
    }
    require(entry.attachmentId == runCatching { UUID.fromString(entry.attachmentId).toString() }.getOrNull())
    require(
        entry.storagePath ==
            "${entry.conversationId}/$ownerId/${entry.attachmentId}.$extension",
    )
    val expected = File(directory.canonicalFile, "${entry.attachmentId}.$extension").absoluteFile
    val stored = File(entry.stagedFilePath)
    require(stored.isAbsolute && stored.canonicalFile == expected) {
        "The staged image path does not belong to this account."
    }
    return expected
}

interface ChatAttachmentRepository {
    suspend fun upload(conversationId: String, uri: Uri): Result<ChatAttachment>
    suspend fun recoverPendingUploads(): Result<Unit>
    suspend fun downloadToCache(attachment: ChatAttachment): Result<File>
    suspend fun deleteUnsent(attachment: ChatAttachment): Result<Unit>
    suspend fun cleanupPendingUnsentAttachments(): Result<Unit> = Result.success(Unit)
}

internal data class ChatAttachmentNetworkDependencies(
    val context: Context,
    val api: LifeLinkApi,
    val storageApi: SupabaseStorageApi,
    val publishableKey: String,
    val accessTokenProvider: () -> String?,
)

internal data class ChatAttachmentUploadDependencies(
    val ownerId: String,
    val journalDao: ChatAttachmentUploadJournalDao,
    val chatOutbox: ChatOutboxRepository,
    val runAccountWrite: suspend (suspend () -> Unit) -> Boolean,
)

internal object ChatAttachmentImageSupport {
    fun readBounded(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_ATTACHMENT_BYTES) throw IOException("Images must be 10 MB or smaller.")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    fun normalizeImage(bytes: ByteArray, mime: String): ByteArray {
        val bitmap = decodeSupportedImage(bytes, "This image")
        return try {
            val output = ByteArrayOutputStream()
            val format = compressionFormatFor(mime)
            val quality = if (mime == "image/png") PNG_QUALITY else JPEG_QUALITY
            if (!bitmap.compress(format, quality, output)) {
                throw IOException("The image could not be safely optimized.")
            }
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun compressionFormatFor(mime: String): Bitmap.CompressFormat = when (mime) {
        "image/jpeg" -> Bitmap.CompressFormat.JPEG
        "image/png" -> Bitmap.CompressFormat.PNG
        "image/webp" -> Bitmap.CompressFormat.WEBP
        else -> throw IOException("Choose a JPG, PNG, or WebP image.")
    }

    fun verifyImage(bytes: ByteArray, mime: String) {
        val bitmap = decodeSupportedImage(bytes, "The downloaded image")
        bitmap.recycle()
        if (!matchesImageSignature(bytes, mime)) {
            throw IOException("The downloaded image type does not match its metadata.")
        }
    }

    private fun decodeSupportedImage(bytes: ByteArray, subject: String): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > MAX_ATTACHMENT_PIXELS) {
            throw IOException("$subject has unsupported dimensions.")
        }
        val sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("$subject could not be decoded.")
    }

    private fun calculateSampleSize(width: Int, height: Int): Int {
        var sampleSize = 1
        while ((width / sampleSize).toLong() * (height / sampleSize) > MAX_DECODED_IMAGE_PIXELS) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun matchesImageSignature(bytes: ByteArray, mime: String): Boolean = when (mime) {
        "image/jpeg" -> bytes.size >= JPEG_SIGNATURE_LENGTH &&
            bytes.take(JPEG_SIGNATURE_LENGTH).joinToString("") { "%02X".format(it) } == "FFD8FF"
        "image/png" -> bytes.size >= PNG_SIGNATURE_LENGTH &&
            bytes.copyOfRange(0, PNG_SIGNATURE_LENGTH).contentEquals(PNG_SIGNATURE)
        "image/webp" -> bytes.size >= WEBP_HEADER_LENGTH &&
            bytes.copyOfRange(0, WEBP_FORMAT_OFFSET).decodeToString().startsWith("RIFF") &&
            bytes.copyOfRange(WEBP_FORMAT_OFFSET, WEBP_HEADER_LENGTH).decodeToString() == "WEBP"
        else -> false
    }

    fun safeDisplayName(context: Context, uri: Uri, extension: String): String {
        val original = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        val base = original?.substringBeforeLast('.', original)?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?.take(DISPLAY_NAME_MAX_LENGTH)?.trim('_')?.takeIf { it.isNotBlank() } ?: "image"
        return "$base.$extension"
    }

    fun extensionFor(mime: String): String? = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> null
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

internal class ChatAttachmentAlreadySentException :
    IOException("This image is already attached to a sent message and was kept.")

private class ChatAttachmentStagingFiles(
    private val context: Context,
    private val ownerId: String,
) {
    fun stagingFiles.persistStagedImage(attachmentId: String, prepared: PreparedChatImage): File {
        val directory = chatAttachmentStagingDirectory(context, ownerId)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("The image could not be saved securely for upload.")
        }
        val destination = File(directory, "$attachmentId.${prepared.extension}")
        val temporary = File(directory, "$attachmentId.tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(prepared.bytes)
                stream.fd.sync()
            }
            if (!temporary.renameTo(destination)) {
                throw IOException("The image could not be staged safely for upload.")
            }
            return destination
        } finally {
            temporary.delete()
        }
    }


    fun stagingFiles.readStagedImage(entry: ChatAttachmentUploadEntity): ByteArray {
        val stagedFile = resolveChatAttachmentStagedFile(
            chatAttachmentStagingDirectory(context, ownerId),
            ownerId,
            entry,
        )
        if (!stagedFile.isFile) {
            throw IOException("The saved image is missing. Select it again to retry.")
        }
        val bytes = stagedFile.inputStream().use({ ChatAttachmentImageSupport.readBounded(it) })
        if (bytes.size.toLong() != entry.sizeBytes || ChatAttachmentImageSupport.sha256(bytes) != entry.sha256) {
            throw IOException("The saved image failed its integrity check.")
        }
        ChatAttachmentImageSupport.verifyImage(bytes, entry.mimeType)
        return bytes
    }


    fun stagingFiles.deleteStagedImage(entry: ChatAttachmentUploadEntity) {
        val stagedFile = resolveChatAttachmentStagedFile(
            chatAttachmentStagingDirectory(context, ownerId),
            ownerId,
            entry,
        )
        if (stagedFile.exists() && !stagedFile.delete()) {
            throw IOException("The staged image could not be removed safely.")
        }
    }


    @Suppress("ReturnCount") // Early Result failures keep each image-validation boundary explicit.
    fun prepareImage(uri: Uri): Result<PreparedChatImage> {
        val sourceMime = runCatching {
            context.contentResolver.getType(uri)?.substringBefore(';')?.lowercase()
        }.getOrNull() ?: return Result.failure(IOException("The selected file type could not be identified."))
        val mime = if (sourceMime == "image/jpg") "image/jpeg" else sourceMime
        val extension = ChatAttachmentImageSupport.extensionFor(mime)
            ?: return Result.failure(IOException("Choose a JPG, PNG, or WebP image."))
        val source = runCatching {
            context.contentResolver.openInputStream(uri)?.use({ ChatAttachmentImageSupport.readBounded(it) })
        }.getOrElse { return Result.failure(it) }
            ?: return Result.failure(IOException("The selected image could not be opened."))
        if (source.isEmpty()) return Result.failure(IOException("The selected image is empty."))
        val normalized = runCatching { ChatAttachmentImageSupport.normalizeImage(source, mime) }
            .getOrElse { return Result.failure(it) }
        if (normalized.size > MAX_ATTACHMENT_BYTES) {
            return Result.failure(IOException("The optimized image must be 10 MB or smaller."))
        }
        val fileName = runCatching { ChatAttachmentImageSupport.safeDisplayName(context, uri, extension) }.getOrDefault("image.$extension")
        return Result.success(
            PreparedChatImage(
                bytes = normalized,
                mimeType = mime,
                extension = extension,
                fileName = fileName,
                sha256 = ChatAttachmentImageSupport.sha256(normalized),
            ),
        )
    }


}

private class ChatAttachmentUploadTransport(
    network: ChatAttachmentNetworkDependencies,
) {
    private val api = network.api
    private val storageApi = network.storageApi
    private val publishableKey = network.publishableKey
    private val accessTokenProvider = network.accessTokenProvider

    @Suppress("ReturnCount") // Each failure path closes the response and cleans up its uploaded object.
    suspend fun uploadTransport.uploadToStorage(
        prepared: PreparedChatImage,
        storagePath: String,
        conversationId: String,
        attachmentId: String,
        token: String,
    ): Result<Unit> {
        val signed = try {
            storageApi.attachmentFunction(
                "Bearer $token",
                publishableKey,
                ChatStorageFunctionRequest(
                    action = "create-upload",
                    conversationId = conversationId,
                    storagePath = storagePath,
                    mimeType = prepared.mimeType,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            return Result.failure(IOException("A secure upload URL could not be created.", failure))
        }
        if (!signed.isSuccessful) {
            val statusCode = signed.code()
            signed.errorBody()?.close()
            return Result.failure(IOException("A secure upload URL could not be created (HTTP $statusCode)."))
        }
        val signedUrl = signed.body()?.signedUrl
            ?: return Result.failure(IOException("The secure upload URL was missing."))
        val response = try {
            storageApi.uploadSigned(
                signedUrl,
                publishableKey,
                "true",
                prepared.bytes.toRequestBody(prepared.mimeType.toMediaType()),
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            throw cancelled
        } catch (failure: IOException) {
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            return Result.failure(failure)
        }
        if (!response.isSuccessful) {
            val statusCode = response.code()
            response.errorBody()?.close()
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            return Result.failure(
                IOException("The image could not be uploaded to private storage (HTTP $statusCode)."),
            )
        }
        response.body()?.close()
        return Result.success(Unit)
    }


    suspend fun uploadTransport.registerUploadedAttachment(
        conversationId: String,
        attachmentId: String,
        storagePath: String,
        prepared: PreparedChatImage,
    ): Result<ChatAttachment> {
        val response = try {
            api.registerAttachment(
                conversationId,
                AttachmentRegistrationRequest(
                    attachmentId = attachmentId,
                    storagePath = storagePath,
                    fileName = prepared.fileName,
                    mimeType = prepared.mimeType,
                    sizeBytes = prepared.bytes.size.toLong(),
                    sha256 = prepared.sha256,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            return Result.failure(
                IOException("The image upload could not be registered with this conversation.", failure),
            )
        }
        if (!response.isSuccessful) {
            val statusCode = response.code()
            response.errorBody()?.close()
            return Result.failure(
                IOException("The image upload could not be registered with this conversation (HTTP $statusCode)."),
            )
        }
        val saved = response.body()
        if (saved == null) {
            return Result.failure(IOException("The server returned no attachment metadata."))
        }
        return Result.success(
            ChatAttachment(
                saved.attachmentId,
                saved.conversationId,
                saved.uploaderId,
                saved.storagePath,
                saved.fileName,
                saved.mimeType,
                saved.sizeBytes,
                saved.sha256,
            ),
        )
    }


    suspend fun cleanupUploadedObject(
        conversationId: String,
        attachmentId: String,
        storagePath: String,
        token: String,
    ) {
        try {
            api.deleteAttachment(conversationId, attachmentId).errorBody()?.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The upload remains private if metadata removal cannot be confirmed.
        }
        try {
            storageApi.attachmentFunction(
                "Bearer $token",
                publishableKey,
                ChatStorageFunctionRequest(
                    action = "delete-unregistered",
                    conversationId = conversationId,
                    storagePath = storagePath,
                ),
            ).errorBody()?.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The Edge Function refuses deletion while attachment metadata exists.
        }
    }


    fun uploadTransport.requireToken(): String =
        accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Sign in again before using chat attachments.")

}

// This coordinator owns the durable upload, registration, and outbox transition sequence.
internal class ChatAttachmentUploadCoordinator(
    network: ChatAttachmentNetworkDependencies,
    upload: ChatAttachmentUploadDependencies,
) {
    private val context = network.context
    private val ownerId = upload.ownerId
    private val stagingFiles = ChatAttachmentStagingFiles(context, ownerId)
    private val uploadTransport = ChatAttachmentUploadTransport(network)
    private val journalDao = upload.journalDao
    private val chatOutbox = upload.chatOutbox
    private val runAccountWrite = upload.runAccountWrite

    suspend fun upload(conversationId: String, uri: Uri): Result<ChatAttachment> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { uploadImage(conversationId, uri) }
        }

    suspend fun recoverPendingUploads(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            pruneUnjournaledStagedFiles()
            journalDao.pendingForOwner(ownerId).forEach { entry ->
                val processed = processJournalEntry(entry, UUID.randomUUID().toString())
                if (processed == null) {
                    val current = journalDao.find(ownerId, entry.attachmentId)
                    if (current != null && current.leaseUntilEpochMillis > System.currentTimeMillis()) {
                        throw IOException("A chat attachment upload is still active and will be retried.")
                    }
                }
            }
            Unit
        }
    }

    suspend fun cleanupPendingUnsentAttachments(
        cleanupAttachment: suspend (ChatAttachment) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val sessionIsCurrent = runAccountWrite {
                val candidates = (
                    journalDao.pendingForOwner(ownerId).map { it.toChatAttachment() } +
                        chatOutbox.pendingAttachmentsForCleanup()
                    ).distinctBy { it.attachmentId }
                var firstFailure: Exception? = null
                candidates.forEach { attachment ->
                    try {
                        cleanupAttachment(attachment)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: ChatAttachmentAlreadySentException) {
                        // The server confirms this image is already attached to a sent message.
                    } catch (failure: IOException) {
                        if (firstFailure == null) firstFailure = failure
                    } catch (failure: IllegalArgumentException) {
                        if (firstFailure == null) {
                            firstFailure = IOException("A pending attachment failed its ownership check.", failure)
                        }
                    }
                }
                firstFailure?.let {
                    throw IOException("Some pending chat images could not be removed from private storage.", it)
                }
            }
            check(sessionIsCurrent) { "The signed-in account changed during pending attachment cleanup." }
        }
    }

    suspend fun runForActiveAccount(block: suspend () -> Unit): Boolean = runAccountWrite(block)

    private suspend fun pruneUnjournaledStagedFiles() {
        val sessionIsCurrent = runAccountWrite {
            val journaledPaths = journalDao.pendingForOwner(ownerId)
                .map { it.stagedFilePath }
                .toSet()
            pruneUnjournaledChatAttachmentStagingFiles(
                chatAttachmentStagingDirectory(context, ownerId),
                journaledPaths,
            )
        }
        check(sessionIsCurrent) { "The signed-in account changed during attachment recovery." }
    }

    private suspend fun uploadImage(conversationId: String, uri: Uri): ChatAttachment {
        val entry = stageAndJournalImage(conversationId, uri)
        return processForegroundUpload(entry)
    }

    private suspend fun stageAndJournalImage(
        conversationId: String,
        uri: Uri,
    ): ChatAttachmentUploadEntity {
        require(conversationId.isNotBlank()) { "Open a conversation before attaching an image." }
        uploadTransport.requireToken()
        val prepared = stagingFiles.prepareImage(uri).getOrThrow()
        val attachmentId = UUID.randomUUID().toString()
        val storagePath = "$conversationId/$ownerId/$attachmentId.${prepared.extension}"
        var stagedFile: File? = null
        var entry: ChatAttachmentUploadEntity? = null
        val inserted = try {
            runCatchingCancellable {
                runAccountWrite {
                    val file = stagingFiles.persistStagedImage(attachmentId, prepared)
                    stagedFile = file
                    val candidate = ChatAttachmentUploadEntity(
                        ownerId = ownerId,
                        attachmentId = attachmentId,
                        conversationId = conversationId,
                        storagePath = storagePath,
                        fileName = prepared.fileName,
                        mimeType = prepared.mimeType,
                        sizeBytes = prepared.bytes.size.toLong(),
                        sha256 = prepared.sha256,
                        stagedFilePath = file.absolutePath,
                    )
                    entry = candidate
                    journalDao.insert(candidate)
                }
            }
        } catch (cancelled: CancellationException) {
            val savedEntry = entry
            val savedFile = stagedFile
            if (savedEntry != null && savedFile != null) {
                cleanupStagedFileAfterJournalFailure(savedEntry, savedFile)
            }
            throw cancelled
        }
        if (inserted.isFailure) {
            val savedEntry = entry
            val savedFile = stagedFile
            if (savedEntry != null && savedFile != null) {
                cleanupStagedFileAfterJournalFailure(savedEntry, savedFile)
            }
            inserted.getOrThrow()
        }
        check(inserted.getOrNull() == true) {
            "The signed-in session changed before the image could be queued."
        }
        return checkNotNull(entry) { "The image could not be saved for upload." }
    }

    private suspend fun cleanupStagedFileAfterJournalFailure(
        entry: ChatAttachmentUploadEntity,
        stagedFile: File,
    ) {
        withContext(NonCancellable) {
            runAccountWrite {
                var lookupSucceeded = false
                val existing = try {
                    journalDao.find(ownerId, entry.attachmentId).also { lookupSucceeded = true }
                } catch (_: SQLiteException) {
                    null
                }
                val stagedFileStillReferenced =
                    !lookupSucceeded || existing?.stagedFilePath == entry.stagedFilePath
                if (stagedFileStillReferenced) {
                    runCatching { enqueueChatAttachmentRecovery(context, ownerId) }
                } else {
                    stagedFile.delete()
                }
            }
        }
    }

    private suspend fun processForegroundUpload(entry: ChatAttachmentUploadEntity): ChatAttachment {
        val processorId = UUID.randomUUID().toString()
        return try {
            val result = runCatchingCancellable { awaitForegroundUpload(entry, processorId) }
            if (result.isFailure) deferAttachmentRecovery(entry, processorId)
            result.getOrThrow()
        } catch (cancelled: CancellationException) {
            deferAttachmentRecovery(entry, processorId)
            throw cancelled
        }
    }

    private suspend fun awaitForegroundUpload(
        entry: ChatAttachmentUploadEntity,
        processorId: String,
    ): ChatAttachment {
        repeat(UPLOAD_FOREGROUND_RETRY_ATTEMPTS) {
            val processed = processJournalEntry(entry, processorId)
            if (processed != null) return processed
            if (journalDao.find(ownerId, entry.attachmentId) == null) {
                val queued = chatOutbox.findAttachmentOnce(entry.attachmentId)
                if (queued != null) return queued
                if (accessTokenProvider() != null) return entry.toChatAttachment()
                throw IOException(
                    "The upload was cleared before delivery could be confirmed. Check the conversation before retrying.",
                )
            }
            delay(UPLOAD_FOREGROUND_RETRY_DELAY_MILLIS)
        }
        throw IOException("The image is still being recovered. Reopen chat to check its delivery status.")
    }

    private suspend fun deferAttachmentRecovery(
        entry: ChatAttachmentUploadEntity,
        processorId: String,
    ) {
        withContext(NonCancellable) {
            runAccountWrite {
                journalDao.release(ownerId, entry.attachmentId, processorId)
                enqueueChatAttachmentRecovery(context, ownerId)
            }
        }
    }

    private suspend fun processJournalEntry(
        initial: ChatAttachmentUploadEntity,
        processorId: String,
    ): ChatAttachment? {
        val now = System.currentTimeMillis()
        var claimed = 0
        val currentSession = runAccountWrite {
            claimed = journalDao.claim(
                ownerId = ownerId,
                attachmentId = initial.attachmentId,
                processorId = processorId,
                leaseUntilEpochMillis = now + UPLOAD_PROCESSOR_LEASE_MILLIS,
                nowEpochMillis = now,
            )
        }
        if (!currentSession || claimed != 1) return null

        val result = try {
            runCatchingCancellable { processClaimedJournalEntry(initial, processorId) }
        } catch (cancelled: CancellationException) {
            releaseAttachmentProcessor(initial.attachmentId, processorId)
            throw cancelled
        }
        if (result.isFailure) releaseAttachmentProcessor(initial.attachmentId, processorId)
        return result.getOrThrow()
    }

    private suspend fun processClaimedJournalEntry(
        initial: ChatAttachmentUploadEntity,
        processorId: String,
    ): ChatAttachment {
        val entry = checkNotNull(journalDao.find(ownerId, initial.attachmentId)) {
            "The pending image record is no longer available."
        }
        val uploaded = uploadStagedEntryIfNeeded(entry, processorId, uploadTransport.requireToken())
        val registered = registerUploadedEntryIfNeeded(uploaded, processorId)
        check(registered.uploadState == ChatAttachmentUploadState.REGISTERED) {
            "The image upload has an unsupported recovery state."
        }
        val attachment = registered.toChatAttachment()
        val finalized = runAccountWrite {
            chatOutbox.enqueueAttachmentOnce(registered.conversationId, attachment)
            stagingFiles.deleteStagedImage(registered)
            journalDao.delete(ownerId, registered.attachmentId, processorId)
        }
        check(finalized) { "The signed-in session changed before the image could be queued." }
        return attachment
    }

    private suspend fun uploadStagedEntryIfNeeded(
        entry: ChatAttachmentUploadEntity,
        processorId: String,
        token: String,
    ): ChatAttachmentUploadEntity {
        if (entry.uploadState != ChatAttachmentUploadState.STAGED) return entry
        val prepared = entry.toPreparedChatImage()
        val uploadCompletedForCurrentSession = runAccountWrite {
            uploadTransport.uploadToStorage(
                prepared = prepared,
                storagePath = entry.storagePath,
                conversationId = entry.conversationId,
                attachmentId = entry.attachmentId,
                token = token,
            ).getOrThrow()
        }
        check(uploadCompletedForCurrentSession) {
            "The signed-in session changed before the image upload completed."
        }
        var updated = 0
        val savedForCurrentSession = runAccountWrite {
            updated = journalDao.updateState(
                ownerId,
                entry.attachmentId,
                processorId,
                ChatAttachmentUploadState.UPLOADED,
            )
        }
        check(savedForCurrentSession && updated == 1) {
            "The image upload progress could not be saved for the active session."
        }
        return findJournalEntry(entry.attachmentId)
    }

    private suspend fun registerUploadedEntryIfNeeded(
        entry: ChatAttachmentUploadEntity,
        processorId: String,
    ): ChatAttachmentUploadEntity {
        if (entry.uploadState != ChatAttachmentUploadState.UPLOADED) return entry
        var registeredAttachment: ChatAttachment? = null
        val registrationCompletedForCurrentSession = runAccountWrite {
            registeredAttachment = uploadTransport.registerUploadedAttachment(
                conversationId = entry.conversationId,
                attachmentId = entry.attachmentId,
                storagePath = entry.storagePath,
                prepared = entry.toPreparedChatImage(),
            ).getOrThrow()
        }
        check(registrationCompletedForCurrentSession) {
            "The signed-in session changed before the image could be registered."
        }
        checkNotNull(registeredAttachment)
        var updated = 0
        val savedForCurrentSession = runAccountWrite {
            updated = journalDao.updateState(
                ownerId,
                entry.attachmentId,
                processorId,
                ChatAttachmentUploadState.REGISTERED,
            )
        }
        check(savedForCurrentSession && updated == 1) {
            "The image registration progress could not be saved for the active session."
        }
        return findJournalEntry(entry.attachmentId)
    }

    private fun ChatAttachmentUploadEntity.toPreparedChatImage(): PreparedChatImage {
        val extension = ChatAttachmentImageSupport.extensionFor(mimeType)
            ?: throw IOException("The saved image type is no longer supported.")
        return PreparedChatImage(
            bytes = stagingFiles.readStagedImage(this),
            mimeType = mimeType,
            extension = extension,
            fileName = fileName,
            sha256 = sha256,
        )
    }

    private suspend fun findJournalEntry(attachmentId: String): ChatAttachmentUploadEntity =
        journalDao.find(ownerId, attachmentId)
            ?: throw IOException("The pending image record could not be reloaded.")

    private suspend fun releaseAttachmentProcessor(attachmentId: String, processorId: String) {
        withContext(NonCancellable) {
            runAccountWrite {
                journalDao.release(ownerId, attachmentId, processorId)
            }
        }
    }

    private fun ChatAttachmentUploadEntity.toChatAttachment(): ChatAttachment = ChatAttachment(
        attachmentId = attachmentId,
        conversationId = conversationId,
        uploaderId = ownerId,
        storagePath = storagePath,
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        sha256 = sha256,
    )


}

// The repository exposes attachment upload, retrieval, and safe deletion to chat screens.
internal class ChatAttachmentRepositoryImpl(
    network: ChatAttachmentNetworkDependencies,
    upload: ChatAttachmentUploadDependencies,
) : ChatAttachmentRepository {
    private val context = network.context
    private val api = network.api
    private val storageApi = network.storageApi
    private val publishableKey = network.publishableKey
    private val accessTokenProvider = network.accessTokenProvider
    private val ownerId = upload.ownerId
    private val uploadCoordinator = ChatAttachmentUploadCoordinator(network, upload)

    override suspend fun upload(conversationId: String, uri: Uri): Result<ChatAttachment> =
        uploadCoordinator.upload(conversationId, uri)

    override suspend fun recoverPendingUploads(): Result<Unit> =
        uploadCoordinator.recoverPendingUploads()

    override suspend fun cleanupPendingUnsentAttachments(): Result<Unit> =
        uploadCoordinator.cleanupPendingUnsentAttachments(::deleteUnsentNow)

    override suspend fun downloadToCache(attachment: ChatAttachment): Result<File> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                require(attachment.storagePath.startsWith("${attachment.conversationId}/")) {
                    "This attachment does not belong to the current conversation."
                }
                val token = uploadTransport.requireToken()
                val signed = storageApi.attachmentFunction(
                    "Bearer $token",
                    publishableKey,
                    ChatStorageFunctionRequest(
                        action = "signed-download",
                        conversationId = attachment.conversationId,
                        storagePath = attachment.storagePath,
                    ),
                )
                if (!signed.isSuccessful) {
                    signed.errorBody()?.close()
                    throw IOException("A secure download URL could not be created.")
                }
                val signedUrl = signed.body()?.signedUrl
                    ?: throw IOException("The secure download URL was missing.")
                val response = storageApi.downloadSigned(signedUrl)
                if (!response.isSuccessful) {
                    response.errorBody()?.close()
                    throw IOException("The private image could not be downloaded (HTTP ${response.code()}).")
                }
                val bytes = checkNotNull(response.body()).use { body ->
                    body.byteStream().use { stream ->
                        ChatAttachmentImageSupport.readBounded(stream)
                    }
                }
                if (bytes.size.toLong() != attachment.sizeBytes || ChatAttachmentImageSupport.sha256(bytes) != attachment.sha256) {
                    throw IOException("The downloaded image failed its integrity check.")
                }
                ChatAttachmentImageSupport.verifyImage(bytes, attachment.mimeType)
                val directory = chatAttachmentCacheDirectory(context, ownerId).apply { mkdirs() }
                val extension = ChatAttachmentImageSupport.extensionFor(attachment.mimeType)
                val destination = File(directory, "${attachment.attachmentId}.$extension")
                val temporary = File(directory, "${attachment.attachmentId}.tmp")
                if (destination.exists()) destination.delete()
                temporary.writeBytes(bytes)
                if (!temporary.renameTo(destination)) {
                    temporary.delete()
                    throw IOException("The downloaded image could not be saved safely.")
                }
                destination
            }
        }

    override suspend fun deleteUnsent(attachment: ChatAttachment): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val currentSession = uploadCoordinator.runForActiveAccount {
                    deleteUnsentNow(attachment)
                }
                check(currentSession) { "The signed-in account changed before the image could be removed." }
            }
        }

    private suspend fun deleteUnsentNow(attachment: ChatAttachment) {
        validateUnsentAttachmentOwnership(attachment)
        val token = uploadTransport.requireToken()
        deleteUnsentAttachmentMetadata(attachment)
        deleteUnsentAttachmentObject(attachment, token)
    }

    private fun validateUnsentAttachmentOwnership(attachment: ChatAttachment) {
        val extension = ChatAttachmentImageSupport.extensionFor(attachment.mimeType)
            ?: throw IOException("This image type cannot be removed from chat storage.")
        require(
            attachment.uploaderId == ownerId &&
                attachment.storagePath ==
                "${attachment.conversationId}/${ownerId}/${attachment.attachmentId}.$extension"
        ) {
            "This image does not belong to this account or conversation."
        }
    }

    private suspend fun deleteUnsentAttachmentMetadata(attachment: ChatAttachment) {
        val response = api.deleteAttachment(attachment.conversationId, attachment.attachmentId)
        val statusCode = response.code()
        response.errorBody()?.close()
        if (!response.isSuccessful && statusCode == HTTP_CONFLICT) {
            throw ChatAttachmentAlreadySentException()
        }
        if (!response.isSuccessful && statusCode != HTTP_NOT_FOUND) {
            throw IOException("The unsent image could not be removed from the conversation (HTTP $statusCode).")
        }
    }

    private suspend fun deleteUnsentAttachmentObject(attachment: ChatAttachment, token: String) {
        val response = storageApi.attachmentFunction(
            "Bearer $token",
            publishableKey,
            ChatStorageFunctionRequest(
                action = "delete-unregistered",
                conversationId = attachment.conversationId,
                storagePath = attachment.storagePath,
            ),
        )
        val statusCode = response.code()
        response.errorBody()?.close()
        if (!response.isSuccessful && statusCode != HTTP_NOT_FOUND) {
            throw IOException("The unsent image could not be removed from private storage (HTTP $statusCode).")
        }
    }

    private fun uploadTransport.requireToken(): String =
        accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Sign in again before using chat attachments.")
}
