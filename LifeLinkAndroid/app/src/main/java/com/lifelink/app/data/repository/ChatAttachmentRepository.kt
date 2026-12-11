package com.lifelink.app.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.lifelink.app.data.remote.AttachmentRegistrationRequest
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.data.remote.StorageDeleteRequest
import com.lifelink.app.data.remote.SupabaseStorageApi
import com.lifelink.app.domain.ChatAttachment
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

private const val CHAT_ATTACHMENT_BUCKET = "lifelink-chat-attachments"
private const val MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024
private const val MAX_ATTACHMENT_PIXELS = 20_000_000L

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

interface ChatAttachmentRepository {
    suspend fun upload(conversationId: String, uri: Uri): Result<ChatAttachment>
    suspend fun downloadToCache(attachment: ChatAttachment): Result<File>
    suspend fun deleteUnsent(attachment: ChatAttachment): Result<Unit>
}

class ChatAttachmentRepositoryImpl(
    private val context: Context,
    private val api: LifeLinkApi,
    private val storageApi: SupabaseStorageApi,
    private val ownerId: String,
    private val publishableKey: String,
    private val accessTokenProvider: () -> String?,
) : ChatAttachmentRepository {
    override suspend fun upload(conversationId: String, uri: Uri): Result<ChatAttachment> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable { uploadImage(conversationId, uri) }
        }

    private suspend fun uploadImage(conversationId: String, uri: Uri): ChatAttachment {
        require(conversationId.isNotBlank()) { "Open a conversation before attaching an image." }
        val token = requireToken()
        val prepared = prepareImage(uri)
        val attachmentId = UUID.randomUUID().toString()
        val storagePath = "$conversationId/$ownerId/$attachmentId.${prepared.extension}"
        uploadToStorage(prepared, storagePath, conversationId, attachmentId, token)
        return registerUploadedAttachment(
            conversationId = conversationId,
            attachmentId = attachmentId,
            storagePath = storagePath,
            prepared = prepared,
            token = token,
        )
    }

    private fun prepareImage(uri: Uri): PreparedChatImage {
        val sourceMime = context.contentResolver.getType(uri)?.substringBefore(';')?.lowercase()
            ?: throw IOException("The selected file type could not be identified.")
        val mime = if (sourceMime == "image/jpg") "image/jpeg" else sourceMime
        val extension = extensionFor(mime)
        val source = context.contentResolver.openInputStream(uri)?.use(::readBounded)
            ?: throw IOException("The selected image could not be opened.")
        if (source.isEmpty()) throw IOException("The selected image is empty.")
        val normalized = normalizeImage(source, mime)
        if (normalized.size > MAX_ATTACHMENT_BYTES) {
            throw IOException("The optimized image must be 10 MB or smaller.")
        }
        return PreparedChatImage(
            bytes = normalized,
            mimeType = mime,
            extension = extension,
            fileName = safeDisplayName(uri, extension),
            sha256 = sha256(normalized),
        )
    }

    private suspend fun uploadToStorage(
        prepared: PreparedChatImage,
        storagePath: String,
        conversationId: String,
        attachmentId: String,
        token: String,
    ) {
        val response = try {
            storageApi.upload(
                CHAT_ATTACHMENT_BUCKET,
                storagePath,
                "Bearer $token",
                publishableKey,
                "false",
                prepared.bytes.toRequestBody(prepared.mimeType.toMediaType()),
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            throw cancelled
        }
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException(
                "The image could not be uploaded to private storage (HTTP ${response.code()}).",
            )
        }
        response.body()?.close()
    }

    private suspend fun registerUploadedAttachment(
        conversationId: String,
        attachmentId: String,
        storagePath: String,
        prepared: PreparedChatImage,
        token: String,
    ): ChatAttachment {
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
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            throw cancelled
        } catch (failure: Exception) {
            cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            throw IOException(
                "The image upload could not be registered with this conversation.",
                failure,
            )
        }
        if (!response.isSuccessful) {
            val statusCode = response.code()
            response.errorBody()?.close()
            cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            throw IOException(
                "The image upload could not be registered with this conversation (HTTP $statusCode).",
            )
        }
        val saved = checkNotNull(response.body()) { "The server returned no attachment metadata." }
        return ChatAttachment(
            saved.attachmentId,
            saved.conversationId,
            saved.uploaderId,
            saved.storagePath,
            saved.fileName,
            saved.mimeType,
            saved.sizeBytes,
            saved.sha256,
        )
    }

    override suspend fun downloadToCache(attachment: ChatAttachment): Result<File> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                require(attachment.storagePath.startsWith("${attachment.conversationId}/")) {
                    "This attachment does not belong to the current conversation."
                }
                val token = requireToken()
                val response = storageApi.download(
                    CHAT_ATTACHMENT_BUCKET,
                    attachment.storagePath,
                    "Bearer $token",
                    publishableKey,
                )
                if (!response.isSuccessful) {
                    response.errorBody()?.close()
                    throw IOException("The private image could not be downloaded (HTTP ${response.code()}).")
                }
                val bytes = checkNotNull(response.body()).use { body -> body.byteStream().use(::readBounded) }
                if (bytes.size.toLong() != attachment.sizeBytes || sha256(bytes) != attachment.sha256) {
                    throw IOException("The downloaded image failed its integrity check.")
                }
                verifyImage(bytes, attachment.mimeType)
                val directory = chatAttachmentCacheDirectory(context, ownerId).apply { mkdirs() }
                val extension = extensionFor(attachment.mimeType)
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
                require(attachment.storagePath.startsWith("${attachment.conversationId}/${ownerId}/")) {
                    "This image does not belong to this account."
                }
                val token = requireToken()
                val metadata = api.deleteAttachment(attachment.conversationId, attachment.attachmentId)
                if (!metadata.isSuccessful && metadata.code() != 404) {
                    metadata.errorBody()?.close()
                    throw IOException("The unsent image could not be removed from the conversation.")
                }
                metadata.errorBody()?.close()
                val stored = storageApi.delete(
                    CHAT_ATTACHMENT_BUCKET,
                    "Bearer $token",
                    publishableKey,
                    StorageDeleteRequest(listOf(attachment.storagePath)),
                )
                if (!stored.isSuccessful && stored.code() != 404) {
                    stored.errorBody()?.close()
                    throw IOException("The unsent image could not be removed from private storage.")
                }
                stored.errorBody()?.close()
                Unit
            }
        }

    private suspend fun cleanupUploadedObject(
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
            storageApi.delete(
                CHAT_ATTACHMENT_BUCKET,
                "Bearer $token",
                publishableKey,
                StorageDeleteRequest(listOf(storagePath)),
            ).errorBody()?.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // RLS prevents deleting an object that is still referenced by metadata.
        }
    }

    private fun requireToken(): String =
        accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Sign in again before using chat attachments.")

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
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

    private fun normalizeImage(bytes: ByteArray, mime: String): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > MAX_ATTACHMENT_PIXELS) {
            throw IOException("This image has unsupported dimensions.")
        }
        var sampleSize = 1
        while ((bounds.outWidth / sampleSize).toLong() * (bounds.outHeight / sampleSize) > 8_000_000L) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("The selected image could not be decoded.")
        return try {
            val output = ByteArrayOutputStream()
            val format = when (mime) {
                "image/jpeg" -> Bitmap.CompressFormat.JPEG
                "image/png" -> Bitmap.CompressFormat.PNG
                "image/webp" -> Bitmap.CompressFormat.WEBP
                else -> throw IOException("Choose a JPG, PNG, or WebP image.")
            }
            if (!bitmap.compress(format, if (mime == "image/png") 100 else 90, output)) {
                throw IOException("The image could not be safely optimized.")
            }
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun verifyImage(bytes: ByteArray, mime: String) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > MAX_ATTACHMENT_PIXELS) {
            throw IOException("The downloaded image has unsupported dimensions.")
        }
        var sampleSize = 1
        while ((bounds.outWidth / sampleSize).toLong() * (bounds.outHeight / sampleSize) > 8_000_000L) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("The downloaded image could not be decoded.")
        bitmap.recycle()
        val signatureValid = when (mime) {
            "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            )
            "image/webp" -> bytes.size >= 12 &&
                bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
                bytes.copyOfRange(8, 12).decodeToString() == "WEBP"
            else -> false
        }
        if (!signatureValid) throw IOException("The downloaded image type does not match its metadata.")
    }

    private fun safeDisplayName(uri: Uri, extension: String): String {
        val original = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        val base = original?.substringBeforeLast('.', original)?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?.take(48)?.trim('_')?.takeIf { it.isNotBlank() } ?: "image"
        return "$base.$extension"
    }

    private fun extensionFor(mime: String): String = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> throw IOException("Choose a JPG, PNG, or WebP image.")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
