package at.koerb.android

import android.content.Context
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Google code scanner: Play services shows the camera UI, so the app needs no camera permission.
 * Phones without Play services get null (Phase 2: manual EAN entry as fallback).
 */
object BarcodeScanner {
    private val options = GmsBarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E)
        .enableAutoZoom()
        .build()

    suspend fun scan(context: Context): String? = suspendCancellableCoroutine { continuation ->
        fun finish(value: String?) {
            if (continuation.isActive) continuation.resume(value)
        }
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { barcode -> finish(barcode.rawValue) }
            .addOnCanceledListener { finish(null) }
            .addOnFailureListener { finish(null) }
    }
}
