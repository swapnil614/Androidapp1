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
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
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

    enum class ColorMode(val label: String, val tag: String) {
        GRAYSCALE("Grayscale Paper", "GRAY"),
        COLOR("Color Paper", "COLOR")
    }

    enum class ImageQuality(
        val label: String,
        val tag: String,
        val ocrMaxDimension: Int,
        val pdfMaxDimension: Int,
        val jpegQuality: Int,
        val contrast: Float,
        val brightnessOffset: Float
    ) {
        COMPACT(
            label = "Compact (~1.0–1.8 MB / 4p)",
            tag = "COMPACT",
            ocrMaxDimension = 1800,
            pdfMaxDimension = 1350,
            jpegQuality = 72,
            contrast = 1.24f,
            brightnessOffset = 16f
        ),
        BALANCED(
            label = "Balanced (~1.8–2.8 MB / 4p)",
            tag = "BALANCED",
            ocrMaxDimension = 2048,
            pdfMaxDimension = 1550,
            jpegQuality = 78,
            contrast = 1.25f,
            brightnessOffset = 15f
        ),
        HIGH(
            label = "High (~2.8–4.5 MB / 4p)",
            tag = "HIGH",
            ocrMaxDimension = 2400,
            pdfMaxDimension = 1850,
            jpegQuality = 85,
            contrast = 1.18f,
            brightnessOffset = 10f
        )
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var scannerLauncher: ActivityResultLauncher<IntentSenderRequest>

    private val queuedPageFiles = mutableListOf<File>()
    private var lastSavedPdfFile: File? = null
    private var lastSavedPdfUri: Uri? = null

    private var selectedColorMode: ColorMode = ColorMode.GRAYSCALE
    private var selectedQuality: ImageQuality = ImageQuality.BALANCED

    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupSpinners()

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

    private fun setupSpinners() {
        val colorAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            ColorMode.entries.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerColorMode.adapter = colorAdapter
        binding.spinnerColorMode.setSelection(ColorMode.entries.indexOf(selectedColorMode).coerceAtLeast(0))
        binding.spinnerColorMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedColorMode = ColorMode.entries.getOrElse(position) { ColorMode.GRAYSCALE }
                updateQueueUi()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val qualityAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            ImageQuality.entries.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerQuality.adapter = qualityAdapter
        binding.spinnerQuality.setSelection(ImageQuality.entries.indexOf(selectedQuality).coerceAtLeast(0))
        binding.spinnerQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedQuality = ImageQuality.entries.getOrElse(position) { ImageQuality.BALANCED }
                updateQueueUi()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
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
        binding.tvPageCount.text = "Queued pages: $count • ${selectedColorMode.tag} • ${selectedQuality.tag}"
        binding.btnSaveSearchablePdf.isEnabled = count > 0
        binding.btnClearPages.isEnabled = count > 0
    }

    private fun buildAndSaveSearchablePdf() {
        if (queuedPageFiles.isEmpty()) return

        val pagesSnapshot = queuedPageFiles.toList()
        val colorMode = selectedColorMode
        val quality = selectedQuality

        binding.btnScanAppend.isEnabled = false
        binding.btnSaveSearchablePdf.isEnabled = false
        binding.btnClearPages.isEnabled = false
        binding.btnCopyText.isEnabled = false
        binding.btnSharePdf.isEnabled = false
        binding.spinnerColorMode.isEnabled = false
        binding.spinnerQuality.isEnabled = false
        binding.tvStatus.text = "Running OCR (${quality.tag}, ${colorMode.tag}) for ${pagesSnapshot.size} page(s)..."

        lifecycleScope.launch {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "Searchable_${colorMode.tag}_${quality.tag}_$timestamp.pdf"

                val resultPair = withContext(Dispatchers.IO) {
                    val scansDir = File(filesDir, "scans").apply { mkdirs() }
                    val outPdfFile = File(scansDir, fileName)
                    val ocrBuilder = StringBuilder()

                    val pdfDocument = PdfDocument()
                    try {
                        pagesSnapshot.forEachIndexed { pageIndex, pageFile ->
                            val ocrBitmap = decodePlainPaperBitmap(
                                file = pageFile,
                                maxDimension = quality.ocrMaxDimension,
                                colorMode = colorMode,
                                contrast = quality.contrast,
                                brightnessOffset = quality.brightnessOffset
                            ) ?: return@forEachIndexed

                            val ocrWidth = ocrBitmap.width
                            val ocrHeight = ocrBitmap.height

                            val visionText = recognizeTextSuspend(InputImage.fromBitmap(ocrBitmap, 0))
                            if (ocrBuilder.isNotEmpty()) ocrBuilder.append("\n\n")
                            ocrBuilder.append("--- Page ${pageIndex + 1} ---\n")
                            ocrBuilder.append(visionText.text.trim())

                            val pdfBitmap = resizeAndCompressForPdf(
                                source = ocrBitmap,
                                pdfMaxDimension = quality.pdfMaxDimension,
                                jpegQuality = quality.jpegQuality
                            )
                            ocrBitmap.recycle()

                            addSearchablePageToDocument(
                                document = pdfDocument,
                                pageNumber = pageIndex + 1,
                                pdfBitmap = pdfBitmap,
                                ocrSourceWidth = ocrWidth,
                                ocrSourceHeight = ocrHeight,
                                visionText = visionText
                            )
                            pdfBitmap.recycle()
                        }

                        FileOutputStream(outPdfFile).use { fos ->
                            pdfDocument.writeTo(fos)
                        }
                    } finally {
                        pdfDocument.close()
                    }

                    val downloadsUri = savePdfToDownloads(outPdfFile, fileName)
                    val sizeKb = outPdfFile.length() / 1024.0
                    Triple(outPdfFile to downloadsUri, ocrBuilder.toString(), sizeKb)
                }

                lastSavedPdfFile = resultPair.first.first
                lastSavedPdfUri = resultPair.first.second
                val extractedText = resultPair.second
                val sizeMb = resultPair.third / 1024.0

                binding.etOcrText.setText(extractedText)
                binding.btnCopyText.isEnabled = extractedText.isNotBlank()
                binding.btnSharePdf.isEnabled = lastSavedPdfFile != null || lastSavedPdfUri != null
                binding.tvStatus.text = String.format(
                    Locale.US,
                    "Saved %s (%.2f MB) in Downloads.",
                    fileName,
                    sizeMb
                )
            } catch (e: Exception) {
                binding.tvStatus.text = "PDF build error: ${e.localizedMessage ?: e.javaClass.simpleName}"
            } finally {
                binding.btnScanAppend.isEnabled = true
                binding.spinnerColorMode.isEnabled = true
                binding.spinnerQuality.isEnabled = true
                updateQueueUi()
            }
        }
    }

    private fun decodePlainPaperBitmap(
        file: File,
        maxDimension: Int,
        colorMode: ColorMode,
        contrast: Float,
        brightnessOffset: Float
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        var sampleSize = 1
        while (width / sampleSize > maxDimension || height / sampleSize > maxDimension) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOptions) ?: return null

        val largestSide = maxOf(decoded.width, decoded.height)
        val scaled = if (largestSide > maxDimension) {
            val ratio = maxDimension.toFloat() / largestSide.toFloat()
            val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it != decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val processed = applyPlainPaperFilter(
            source = scaled,
            colorMode = colorMode,
            contrast = contrast,
            brightnessOffset = brightnessOffset
        )
        if (processed != scaled) scaled.recycle()
        return processed
    }

    private fun applyPlainPaperFilter(
        source: Bitmap,
        colorMode: ColorMode,
        contrast: Float,
        brightnessOffset: Float
    ): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)

        val paperMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, brightnessOffset,
                0f, contrast, 0f, 0f, brightnessOffset,
                0f, 0f, contrast, 0f, brightnessOffset,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val combinedMatrix = ColorMatrix().apply {
            postConcat(paperMatrix)
            if (colorMode == ColorMode.GRAYSCALE) {
                val grayMatrix = ColorMatrix().apply { setSaturation(0f) }
                postConcat(grayMatrix)
            }
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(combinedMatrix)
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return result
    }

    private fun resizeAndCompressForPdf(
        source: Bitmap,
        pdfMaxDimension: Int,
        jpegQuality: Int
    ): Bitmap {
        val largestSide = maxOf(source.width, source.height)
        val targetBitmap = if (largestSide > pdfMaxDimension) {
            val ratio = pdfMaxDimension.toFloat() / largestSide.toFloat()
            val targetW = (source.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (source.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(source, targetW, targetH, true)
        } else {
            source
        }

        val jpegBytes = ByteArrayOutputStream().use { out ->
            targetBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            out.toByteArray()
        }
        if (targetBitmap != source) {
            targetBitmap.recycle()
        }

        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
    }

    private fun addSearchablePageToDocument(
        document: PdfDocument,
        pageNumber: Int,
        pdfBitmap: Bitmap,
        ocrSourceWidth: Int,
        ocrSourceHeight: Int,
        visionText: Text
    ) {
        val pageWidth = 595 // Standard A4 width in PDF points (~72 dpi)
        val aspectRatio = ocrSourceHeight.toFloat() / ocrSourceWidth.toFloat().coerceAtLeast(1f)
        val pageHeight = (pageWidth * aspectRatio).toInt().coerceAtLeast(1)

        val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
        val page = document.startPage(pageInfo)
        val canvas: Canvas = page.canvas

        canvas.drawColor(Color.WHITE)

        // 1. Draw the visible compressed document image
        val destRect = Rect(0, 0, pageWidth, pageHeight)
        canvas.drawBitmap(pdfBitmap, null, destRect, null)

        // 2. Map ML Kit bounding boxes directly from the OCR bitmap coordinate space to PDF points
        val scaleX = pageWidth.toFloat() / ocrSourceWidth.toFloat().coerceAtLeast(1f)
        val scaleY = pageHeight.toFloat() / ocrSourceHeight.toFloat().coerceAtLeast(1f)

        val textPaint = Paint().apply {
            color = Color.argb(1, 0, 0, 0)
            isAntiAlias = true
        }

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val words = line.elements
                if (words.isNotEmpty()) {
                    for (word in words) {
                        val box = word.boundingBox ?: continue
                        val wordText = word.text
                        if (wordText.isBlank()) continue
                        drawAlignedTextBox(canvas, textPaint, wordText, box, scaleX, scaleY)
                    }
                } else {
                    val box = line.boundingBox ?: continue
                    val lineText = line.text
                    if (lineText.isBlank()) continue
                    drawAlignedTextBox(canvas, textPaint, lineText, box, scaleX, scaleY)
                }
            }
        }

        document.finishPage(page)
    }

    private fun drawAlignedTextBox(
        canvas: Canvas,
        paint: Paint,
        text: String,
        box: Rect,
        scaleX: Float,
        scaleY: Float
    ) {
        val left = box.left * scaleX
        val top = box.top * scaleY
        val right = box.right * scaleX
        val bottom = box.bottom * scaleY

        val boxHeight = (bottom - top).coerceAtLeast(3f)
        val boxWidth = (right - left).coerceAtLeast(3f)

        paint.textScaleX = 1f
        paint.textSize = (boxHeight * 0.85f).coerceAtLeast(2f)

        val metrics = paint.fontMetrics
        val glyphHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1f)
        if (glyphHeight > boxHeight * 1.15f) {
            paint.textSize = (paint.textSize * ((boxHeight * 1.05f) / glyphHeight)).coerceAtLeast(2f)
        }

        val updatedMetrics = paint.fontMetrics
        val baselineY = top - updatedMetrics.ascent + ((boxHeight - (updatedMetrics.descent - updatedMetrics.ascent)) * 0.5f)

        val measuredWidth = paint.measureText(text).coerceAtLeast(1f)
        paint.textScaleX = (boxWidth / measuredWidth).coerceIn(0.35f, 2.5f)

        canvas.drawText(text, left, baselineY, paint)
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
