package com.personal.docscanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.personal.docscanner.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var scannerLauncher: ActivityResultLauncher<IntentSenderRequest>
    private var lastSavedPdfFile: File? = null
    private var lastSavedPdfUri: Uri? = null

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
                if (scanResult != null) {
                    handleScanResult(scanResult)
                } else {
                    binding.tvStatus.text = "No scan data returned."
                }
            } else {
                binding.tvStatus.text = "Scan cancelled."
            }
        }

        binding.btnScanDocument.setOnClickListener {
            startDocumentScan()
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
    }

    private fun startDocumentScan() {
        // SCANNER_MODE_FULL provides auto-framing, edge detection, cropping,
        // and multi-page scanning with no page limit when pageLimit is not capped.
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF
            )
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        binding.tvStatus.text = "Launching scanner..."
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                binding.tvStatus.text = "Scanner error: ${e.localizedMessage ?: "Unsupported or Play Services busy"}"
            }
    }

    private fun handleScanResult(result: GmsDocumentScanningResult) {
        val pages = result.pages.orEmpty()
        val pdfUriFromScanner = result.pdf?.uri

        if (pages.isEmpty() && pdfUriFromScanner == null) {
            binding.tvStatus.text = "No pages captured."
            return
        }

        binding.btnScanDocument.isEnabled = false
        binding.btnCopyText.isEnabled = false
        binding.btnSharePdf.isEnabled = false
        binding.tvStatus.text = "Saving PDF and running offline OCR on ${pages.size} page(s)..."

        lifecycleScope.launch {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "Scan_$timestamp.pdf"

                val savedOutput = withContext(Dispatchers.IO) {
                    val pdfFile = savePdfToAppStorage(pdfUriFromScanner, fileName)
                    val mediaStoreUri = savePdfToDownloads(pdfFile, fileName)
                    val extractedText = runOcrOnPages(pages.map { it.imageUri })
                    Triple(pdfFile, mediaStoreUri, extractedText)
                }

                lastSavedPdfFile = savedOutput.first
                lastSavedPdfUri = savedOutput.second
                binding.etOcrText.setText(savedOutput.third)

                val pageCount = result.pdf?.pageCount ?: pages.size
                binding.tvStatus.text = "Done! $pageCount page(s) saved as $fileName in Downloads."
                binding.btnCopyText.isEnabled = savedOutput.third.isNotBlank()
                binding.btnSharePdf.isEnabled = lastSavedPdfFile != null || lastSavedPdfUri != null
            } catch (e: Exception) {
                binding.tvStatus.text = "Processing error: ${e.localizedMessage ?: e.javaClass.simpleName}"
            } finally {
                binding.btnScanDocument.isEnabled = true
            }
        }
    }

    private fun savePdfToAppStorage(sourceUri: Uri?, fileName: String): File {
        val scansDir = File(filesDir, "scans").apply { mkdirs() }
        val outFile = File(scansDir, fileName)
        if (sourceUri != null) {
            contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            }
        }
        return outFile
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

    private suspend fun runOcrOnPages(pageUris: List<Uri>): String {
        val sb = StringBuilder()
        pageUris.forEachIndexed { index, uri ->
            val image = InputImage.fromFilePath(this, uri)
            val pageText = recognizeTextSuspend(image)
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("--- Page ${index + 1} ---\n")
            sb.append(pageText.trim())
        }
        return sb.toString()
    }

    private suspend fun recognizeTextSuspend(image: InputImage): String =
        suspendCancellableCoroutine { cont ->
            textRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) cont.resume(visionText.text)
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
