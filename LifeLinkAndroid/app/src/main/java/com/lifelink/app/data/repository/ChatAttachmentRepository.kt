package com.lifelink.app.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.lifelink.app.data.remote.AttachmentRegistrationRequest
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.data.remote.ChatStorageFunctionRequest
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

private const val MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024
private const val MAX_ATTACHMENT_PIXELS = 20_000_000L
private const val MAX_DECODED_IMAGE_PIXELS = 8_000_000L
private const val STREAM_BUFFER_SIZE_BYTES = 8 * 1024
private const val HTTP_NOT_FOUND = 404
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
        val prepared = prepareImage(uri).getOrThrow()
        val attachmentId = UUID.randomUUID().toString()
        val storagePath = "$conversationId/$ownerId/$attachmentId.${prepared.extension}"
        uploadToStorage(prepared, storagePath, conversationId, attachmentId, token).getOrThrow()
        return registerUploadedAttachment(
            conversationId = conversationId,
            attachmentId = attachmentId,
            storagePath = storagePath,
            prepared = prepared,
            token = token,
        ).getOrThrow()
    }

    @Suppress("ReturnCount") // Early Result failures keep each image-validation boundary explicit.
    private fun prepareImage(uri: Uri): Result<PreparedChatImage> {
        val sourceMime = runCatching {
            context.contentResolver.getType(uri)?.substringBefore(';')?.lowercase()
        }.getOrNull() ?: return Result.failure(IOException("The selected file type could not be identified."))
        val mime = if (sourceMime == "image/jpg") "image/jpeg" else sourceMime
        val extension = extensionFor(mime)
            ?: return Result.failure(IOException("Choose a JPG, PNG, or WebP image."))
        val source = runCatching {
            context.contentResolver.openInputStream(uri)?.use(::readBounded)
        }.getOrElse { return Result.failure(it) }
            ?: return Result.failure(IOException("The selected image could not be opened."))
        if (source.isEmpty()) return Result.failure(IOException("The selected image is empty."))
        val normalized = runCatching { normalizeImage(source, mime) }
            .getOrElse { return Result.failure(it) }
        if (normalized.size > MAX_ATTACHMENT_BYTES) {
            return Result.failure(IOException("The optimized image must be 10 MB or smaller."))
        }
        val fileName = runCatching { safeDisplayName(uri, extension) }.getOrDefault("image.$extension")
        return Result.success(
            PreparedChatImage(
                bytes = normalized,
                mimeType = mime,
                extension = extension,
                fileName = fileName,
                sha256 = sha256(normalized),
            ),
        )
    }

    @Suppress("ReturnCount") // Each failure path closes the response and cleans up its uploaded object.
    private suspend fun uploadToStorage(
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
                "false",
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

    private suspend fun registerUploadedAttachment(
        conversationId: String,
        attachmentId: String,
        storagePath: String,
        prepared: PreparedChatImage,
        token: String,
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
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            throw cancelled
        } catch (failure: IOException) {
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            return Result.failure(
                IOException("The image upload could not be registered with this conversation.", failure),
            )
        }
        if (!response.isSuccessful) {
            val statusCode = response.code()
            response.errorBody()?.close()
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
            return Result.failure(
                IOException("The image upload could not be registered with this conversation (HTTP $statusCode)."),
            )
        }
        val saved = response.body()
        if (saved == null) {
            withContext(NonCancellable) {
                cleanupUploadedObject(conversationId, attachmentId, storagePath, token)
            }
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

    override suspend fun downloadToCache(attachment: ChatAttachment): Result<File> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                require(attachment.storagePath.startsWith("${attachment.conversationId}/")) {
                    "This attachment does not belong to the current conversation."
                }
                val token = requireToken()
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
                val extension = extensionFor(attachment.mimeType)
                    ?: throw IOException("This image type cannot be removed from chat storage.")
                require(
                    attachment.uploaderId == ownerId &&
                        attachment.storagePath ==
                        "${attachment.conversationId}/${ownerId}/${attachment.attachmentId}.$extension"
                ) {
                    "This image does not belong to this account or conversation."
                }
                val token = requireToken()
                val metadata = api.deleteAttachment(attachment.conversationId, attachment.attachmentId)
                if (!metadata.isSuccessful && metadata.code() != HTTP_NOT_FOUND) {
                    metadata.errorBody()?.close()
                    throw IOException("The unsent image could not be removed from the conversation.")
                }
                metadata.errorBody()?.close()
                val stored = storageApi.attachmentFunction(
                    "Bearer $token",
                    publishableKey,
                    ChatStorageFunctionRequest(
                        action = "delete-unregistered",
                        conversationId = attachment.conversationId,
                        storagePath = attachment.storagePath,
                    ),
                )
                if (!stored.isSuccessful && stored.code() != HTTP_NOT_FOUND) {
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

    private fun requireToken(): String =
        accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Sign in again before using chat attachments.")

    private fun readBounded(input: java.io.InputStream): ByteArray {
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

    private fun normalizeImage(bytes: ByteArray, mime: String): ByteArray {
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

    private fun verifyImage(bytes: ByteArray, mime: String) {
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

    private fun safeDisplayName(uri: Uri, extension: String): String {
        val original = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        val base = original?.substringBeforeLast('.', original)?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?.take(DISPLAY_NAME_MAX_LENGTH)?.trim('_')?.takeIf { it.isNotBlank() } ?: "image"
        return "$base.$extension"
    }

    private fun extensionFor(mime: String): String? = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> null
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
