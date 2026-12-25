package at.koerb.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import at.koerb.Photo
import at.koerb.receipt.PhotoText
import at.koerb.receipt.TextFragment
import at.koerb.receipt.TextPoint
import at.koerb.refresh.RefreshPolicy
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.datetime.todayIn
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Clock

/**
 * Recognises the text of a photographed receipt or shelf label on the phone (ML Kit). The camera app writes the photo to
 * Körb's cache; it is deleted as soon as it has been read. The photo and its text stay
 * on the phone; ML Kit itself reports usage and performance to Google, without them.
 *
 * Tried on a phone (25.12.2026) with a receipt drawn in memory, not with a real photo yet: the parsing was measured with
 * text recognised on a Mac.
 */
object PhotoReader {
    /** Enough for the small print of a long receipt: about 50 pixels per line with 60 lines. Bigger pictures cost memory. */
    private const val LONGEST_SIDE = 3000

    /** The QR code is only a bonus; its model may still have to be downloaded. */
    private const val CODE_TIMEOUT_MS = 3_000L

    private fun file(context: Context) = File(File(context.cacheDir, "photos"), "photo.jpg")

    /** Where the camera app shall put the photo. */
    fun emptyPhoto(context: Context): Uri {
        val file = file(context)
        file.parentFile?.mkdirs()
        file.delete()
        return FileProvider.getUriForFile(context, "${context.packageName}.photos", file)
    }

    fun deletePhoto(context: Context) {
        file(context).delete()
    }

    suspend fun readFromCamera(context: Context): Photo? = try {
        read(context, Uri.fromFile(file(context)), Clock.System.todayIn(RefreshPolicy.ZONE))
    } finally {
        deletePhoto(context)
    }

    /** [takenOn]: null to take it from the photo's own data, if it says so. */
    suspend fun read(context: Context, uri: Uri, takenOn: LocalDate?): Photo? = withContext(Dispatchers.Default) {
        val exif = context.contentResolver.openInputStream(uri)?.use { stream -> runCatching { ExifInterface(stream) }.getOrNull() }
        val bitmap = load(context, uri, exif) ?: return@withContext null
        val image = InputImage.fromBitmap(bitmap, 0)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val lines = recognizer.use { it.process(image).await() }.textBlocks.flatMap { it.lines }
        val fragments = lines.mapNotNull { line ->
            val corners = line.cornerPoints?.takeIf { it.size == 4 }?.map { TextPoint(it.x.toFloat(), it.y.toFloat()) } ?: return@mapNotNull null
            TextFragment.ofCorners(line.text, corners[0], corners[1], corners[2], corners[3])
        }
        Photo(PhotoText(fragments, codes(image)), bitmap.asImageBitmap(), takenOn ?: exif?.day())
    }

    private suspend fun codes(image: InputImage): List<String> = try {
        val options = BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        withTimeoutOrNull(CODE_TIMEOUT_MS) { BarcodeScanning.getClient(options).use { it.process(image).await() } }.orEmpty().mapNotNull { it.rawValue }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList() // no Play services, or the model isn't there yet
    }

    /** Upright and at most [LONGEST_SIDE] pixels long. */
    private fun load(context: Context, uri: Uri, exif: ExifInterface?): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, size) }
        val longest = max(size.outWidth, size.outHeight)
        if (longest <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (longest / (inSampleSize * 2) >= LONGEST_SIDE) inSampleSize *= 2
        }
        val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val scale = (LONGEST_SIDE.toFloat() / max(raw.width, raw.height)).coerceAtMost(1f)
        val degrees = when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (scale == 1f && degrees == 0f) return raw
        val matrix = Matrix().apply {
            postScale((raw.width * scale).roundToInt() / raw.width.toFloat(), (raw.height * scale).roundToInt() / raw.height.toFloat())
            postRotate(degrees)
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }

    /** "2026:12:24 18:03:00" */
    private fun ExifInterface.day(): LocalDate? = getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
        ?.let { runCatching { LocalDate.parse(it.take(10).replace(':', '-')) }.getOrNull() }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
        addOnFailureListener { if (continuation.isActive) continuation.resumeWithException(it) }
        addOnCanceledListener { continuation.cancel() }
    }
}
