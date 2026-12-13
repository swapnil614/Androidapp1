package com.personal.docscanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.personal.docscanner.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : AppCompatActivity() {

    enum class ScanQuality(
        val label: String,
        val maxDimension: Int,
        val jpegQuality: Int,
        val contrast: Float,
        val brightnessOffset: Float
    ) {
        COMPACT(
            label = "Compact (~1.5–2.5 MB / 4 pages)",
            maxDimension = 1600,
            jpegQuality = 78,
            contrast = 1.22f,
            brightnessOffset = 14f
        ),
        BALANCED(
            label = "Balanced / Crisp (~2.5–4.5 MB / 4 pages)",
            maxDimension = 2000,
            jpegQuality = 88,
            contrast = 1.25f,
            brightnessOffset = 16f
        ),
        HIGH(
            label = "High Detail (~4.5–8 MB / 4 pages)",
            maxDimension = 2480,
            jpegQuality = 94,
            contrast = 1.18f,
            brightnessOffset = 10f
        )
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var scannerLauncher: ActivityResultLauncher<IntentSenderRequest>

    private val queuedPageFiles = mutableListOf<File>()
    private var lastSavedPdfFile: File? = null
    private var lastSavedPdfUri: Uri? = null
    private var selectedQuality: ScanQuality = ScanQuality.BALANCED

    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        scannerLauncher = registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            if (result.resultCode == RESULT_OK) {
                val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                val newPages = scanResult?.pages.orEmpty()
                if (newPages.isNotEmpty()) {
                    appendScannedPages(newPages.map { it.imageUri })
                } else {
                    binding.tvStatus.text = "No new pages returned from scanner."
                }
            } else {
                binding.tvStatus.text = "Scan cancelled. Existing queued pages remain kept."
            }
        }

        binding.btnScanAppend.setOnClickListener {
            startDocumentScan()
        }

        // Long-press 'Save Searchable PDF' anytime to pick image quality without changing XML
        binding.btnSaveSearchablePdf.setOnLongClickListener {
            showQualityPickerDialog()
            true
        }

        binding.btnSaveSearchablePdf.setOnClickListener {
            buildAndSaveSearchablePdf()
        }

        binding.btnClearPages.setOnClickListener {
            clearQueuedPages()
        }

        binding.btnCopyText.setOnClickListener {
            val text = binding.etOcrText.text?.toString().orEmpty()
            if (text.isNotEmpty()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Scanned OCR Text", text))
                Toast.makeText(this, "OCR text copied", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSharePdf.setOnClickListener {
            shareSavedPdf()
        }

        updateQueueUi()
    }

    private fun showQualityPickerDialog() {
        val items = ScanQuality.entries.map { it.label }.toTypedArray()
        val currentIndex = ScanQuality.entries.indexOf(selectedQuality).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("PDF Image Quality")
            .setSingleChoiceItems(items, currentIndex) { dialog, which ->
                selectedQuality = ScanQuality.entries[which]
                updateQueueUi()
                Toast.makeText(this, "Quality set: ${selectedQuality.name}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startDocumentScan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        binding.tvStatus.text = "Opening scanner to capture/append pages..."
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                binding.tvStatus.text = "Scanner launch failed: ${e.localizedMessage ?: "Check Google Play Services"}"
            }
    }

    private fun appendScannedPages(sourceUris: List<Uri>) {
        binding.btnScanAppend.isEnabled = false
        binding.btnSaveSearchablePdf.isEnabled = false
        binding.btnClearPages.isEnabled = false
        binding.tvStatus.text = "Appending ${sourceUris.size} page(s)..."

        lifecycleScope.launch {
            try {
                val addedCount = withContext(Dispatchers.IO) {
                    val cacheDirPages = File(cacheDir, "queued_pages").apply { mkdirs() }
                    var count = 0
                    sourceUris.forEachIndexed { idx, uri ->
                        val pageFile = File(
                            cacheDirPages,
                            "page_${System.currentTimeMillis()}_${queuedPageFiles.size + idx + 1}.jpg"
                        )
                        contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(pageFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (pageFile.exists() && pageFile.length() > 0L) {
                            queuedPageFiles.add(pageFile)
                            count++
                        }
                    }
                    count
                }
                binding.tvStatus.text = "Appended $addedCount page(s). Tap 'Scan / Append Pages' to add more or 'Save Searchable PDF' to create the PDF."
            } catch (e: Exception) {
                binding.tvStatus.text = "Failed to append pages: ${e.localizedMessage ?: e.javaClass.simpleName}"
            } finally {
                binding.btnScanAppend.isEnabled = true
                updateQueueUi()
            }
        }
    }

    private fun clearQueuedPages() {
        queuedPageFiles.forEach { file ->
            if (file.exists()) file.delete()
        }
        queuedPageFiles.clear()
        updateQueueUi()
        binding.tvStatus.text = "Cleared queued pages."
    }

    private fun updateQueueUi() {
        val count = queuedPageFiles.size
        binding.tvPageCount.text = "Queued pages: $count • Quality: ${selectedQuality.name}"
        binding.btnSaveSearchablePdf.isEnabled = count > 0
        binding.btnClearPages.isEnabled = count > 0
    }

    private fun buildAndSaveSearchablePdf() {
        if (queuedPageFiles.isEmpty()) return

        val pagesSnapshot = queuedPageFiles.toList()
        val quality = selectedQuality

        binding.btnScanAppend.isEnabled = false
        binding.btnSaveSearchablePdf.isEnabled = false
        binding.btnClearPages.isEnabled = false
        binding.btnCopyText.isEnabled = false
        binding.btnSharePdf.isEnabled = false
        binding.tvStatus.text = "Running OCR (${quality.name}) for ${pagesSnapshot.size} page(s)..."

        lifecycleScope.launch {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "Searchable_Scan_${quality.name}_$timestamp.pdf"

                val resultPair = withContext(Dispatchers.IO) {
                    val scansDir = File(filesDir, "scans").apply { mkdirs() }
                    val outPdfFile = File(scansDir, fileName)
                    val ocrBuilder = StringBuilder()

                    val pdfDocument = PdfDocument()
                    try {
                        pagesSnapshot.forEachIndexed { pageIndex, pageFile ->
                            val cleanBitmap = decodePlainPaperBitmap(pageFile, quality)
                                ?: return@forEachIndexed

                            // Run OCR on the clean, un-recompressed bitmap so small text isn't lost
                            val visionText = recognizeTextSuspend(InputImage.fromBitmap(cleanBitmap, 0))
                            if (ocrBuilder.isNotEmpty()) ocrBuilder.append("\n\n")
                            ocrBuilder.append("--- Page ${pageIndex + 1} ---\n")
                            ocrBuilder.append(visionText.text.trim())

                            val embedBitmap = compressForEmbedding(cleanBitmap, quality.jpegQuality)
                            cleanBitmap.recycle()

                            addSearchablePageToDocument(
                                document = pdfDocument,
                                pageNumber = pageIndex + 1,
                                bitmap = embedBitmap,
                                visionText = visionText
                            )
                            embedBitmap.recycle()
                        }

                        FileOutputStream(outPdfFile).use { fos ->
                            pdfDocument.writeTo(fos)
                        }
                    } finally {
                        pdfDocument.close()
                    }

                    val downloadsUri = savePdfToDownloads(outPdfFile, fileName)
                    Pair(outPdfFile to downloadsUri, ocrBuilder.toString())
                }

                lastSavedPdfFile = resultPair.first.first
                lastSavedPdfUri = resultPair.first.second
                val extractedText = resultPair.second

                binding.etOcrText.setText(extractedText)
                binding.btnCopyText.isEnabled = extractedText.isNotBlank()
                binding.btnSharePdf.isEnabled = lastSavedPdfFile != null || lastSavedPdfUri != null
                binding.tvStatus.text = "Saved $fileName (${quality.name}) in Downloads."
            } catch (e: Exception) {
                binding.tvStatus.text = "PDF build error: ${e.localizedMessage ?: e.javaClass.simpleName}"
            } finally {
                binding.btnScanAppend.isEnabled = true
                updateQueueUi()
            }
        }
    }

    private fun decodePlainPaperBitmap(file: File, quality: ScanQuality): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        var sampleSize = 1
        while (width / sampleSize > quality.maxDimension || height / sampleSize > quality.maxDimension) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOptions) ?: return null

        val largestSide = maxOf(decoded.width, decoded.height)
        val scaled = if (largestSide > quality.maxDimension) {
            val ratio = quality.maxDimension.toFloat() / largestSide.toFloat()
            val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it != decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val paperBitmap = toPlainPaperBitmap(scaled, quality.contrast, quality.brightnessOffset)
        if (paperBitmap != scaled) scaled.recycle()
        return paperBitmap
    }

    private fun toPlainPaperBitmap(
        source: Bitmap,
        contrast: Float,
        brightnessOffset: Float
    ): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)

        val matrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, brightnessOffset,
                0f, contrast, 0f, 0f, brightnessOffset,
                0f, 0f, contrast, 0f, brightnessOffset,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return result
    }

    private fun compressForEmbedding(source: Bitmap, jpegQuality: Int): Bitmap {
        val jpegBytes = ByteArrayOutputStream().use { out ->
            source.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            out.toByteArray()
        }
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
    }

    private fun addSearchablePageToDocument(
        document: PdfDocument,
        pageNumber: Int,
        bitmap: Bitmap,
        visionText: Text
    ) {
        val pageWidth = 595 // Standard A4 width in PDF points (~72 dpi)
        val aspectRatio = bitmap.height.toFloat() / bitmap.width.toFloat().coerceAtLeast(1f)
        val pageHeight = (pageWidth * aspectRatio).toInt().coerceAtLeast(1)

        val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
        val page = document.startPage(pageInfo)
        val canvas: Canvas = page.canvas

        canvas.drawColor(Color.WHITE)

        val destRect = Rect(0, 0, pageWidth, pageHeight)
        canvas.drawBitmap(bitmap, null, destRect, null)

        val scaleX = pageWidth.toFloat() / bitmap.width.toFloat().coerceAtLeast(1f)
        val scaleY = pageHeight.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)

        val textPaint = Paint().apply {
            color = Color.argb(1, 0, 0, 0)
            isAntiAlias = true
        }

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val lineText = line.text
                if (lineText.isBlank()) continue

                val left = box.left * scaleX
                val top = box.top * scaleY
                val bottom = box.bottom * scaleY
                val boxHeight = (bottom - top).coerceAtLeast(4f)
                val boxWidth = ((box.right - box.left) * scaleX).coerceAtLeast(4f)

                textPaint.textSize = boxHeight * 0.85f
                val measuredWidth = textPaint.measureText(lineText).coerceAtLeast(1f)
                textPaint.textScaleX = (boxWidth / measuredWidth).coerceIn(0.4f, 2.5f)

                canvas.drawText(lineText, left, bottom - (boxHeight * 0.15f), textPaint)
            }
        }

        document.finishPage(page)
    }

    private fun savePdfToDownloads(pdfFile: File, fileName: String): Uri? {
        if (!pdfFile.exists() || pdfFile.length() == 0L) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    pdfFile.inputStream().use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            return uri
        }
        return null
    }

    private suspend fun recognizeTextSuspend(image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            textRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) cont.resume(visionText)
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }

    private fun shareSavedPdf() {
        val uriToShare: Uri? = lastSavedPdfUri ?: lastSavedPdfFile?.let { file ->
            if (file.exists()) {
                FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            } else {
                null
            }
        }
        if (uriToShare == null) {
            Toast.makeText(this, "No PDF available to share", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uriToShare)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share PDF"))
    }

    override fun onDestroy() {
        super.onDestroy()
        textRecognizer.close()
    }
}
