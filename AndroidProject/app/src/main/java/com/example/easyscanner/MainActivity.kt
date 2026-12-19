package com.example.easyscanner

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val rootScansDir: File by lazy {
        File(filesDir, "scans").apply { mkdirs() }
    }

    private var currentDir by mutableStateOf<File?>(null)
    private val folders = mutableStateListOf<File>()
    private val pdfFiles = mutableStateListOf<File>()
    private val selectedPaths = mutableStateListOf<String>()
    private var statusMessage by mutableStateOf("Ready to scan")

    private var showNewFolderDialog by mutableStateOf(false)
    private var renameTarget by mutableStateOf<File?>(null)
    private var moveTarget by mutableStateOf<File?>(null)

    private var transferServer by mutableStateOf<TransferServer?>(null)
    private var transferRunning by mutableStateOf(false)
    private var transferBusy by mutableStateOf(false)
    private var transferAddress by mutableStateOf("")

    private val scannerLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val scanningResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                val pdfUri = scanningResult?.pdf?.uri
                val pageCount = scanningResult?.pdf?.pageCount ?: 0

                if (pdfUri != null) {
                    val targetDir = currentDir ?: rootScansDir
                    val savedFile = copyPdfToDir(pdfUri, targetDir)
                    if (savedFile != null) {
                        refreshListing()
                        statusMessage = "Saved ${savedFile.name} ($pageCount pages)"
                    } else {
                        statusMessage = "Failed to save PDF locally"
                    }
                } else {
                    statusMessage = "No PDF returned"
                }
            } else {
                statusMessage = "Scan cancelled"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentDir = rootScansDir
        refreshListing()

        setContent {
            MaterialTheme {
                val activeDir = currentDir ?: rootScansDir
                val relativePath = activeDir.relativeToOrSelf(rootScansDir).path
                    .let { if (it.isBlank() || it == ".") "Root" else "Root / $it" }

                ScannerScreen(
                    pathLabel = relativePath,
                    canGoUp = activeDir.absolutePath != rootScansDir.absolutePath,
                    status = statusMessage,
                    transferRunning = transferRunning,
                    transferBusy = transferBusy,
                    transferAddress = transferAddress,
                    onToggleTransfer = { toggleTransfer() },
                    folders = folders,
                    files = pdfFiles,
                    selectedPaths = selectedPaths,
                    onUpClick = {
                        val parent = activeDir.parentFile
                        if (parent != null && activeDir.absolutePath != rootScansDir.absolutePath) {
                            selectedPaths.clear()
                            currentDir = parent
                            refreshListing()
                        }
                    },
                    onNewFolderClick = { showNewFolderDialog = true },
                    onScanClick = { startDocumentScanner() },
                    onToggleSelect = { toggleSelection(it) },
                    onClearSelection = { selectedPaths.clear() },
                    onShareZipClick = { shareSelectedAsZip() },
                    onFolderClick = { folder ->
                        selectedPaths.clear()
                        currentDir = folder
                        refreshListing()
                    },
                    onRenameClick = { file -> renameTarget = file },
                    onMoveClick = { file -> moveTarget = file },
                    onShareClick = { file -> sharePdfFile(file) }
                )

                if (showNewFolderDialog) {
                    NameInputDialog(
                        title = "New Folder",
                        label = "Folder name",
                        initialValue = "",
                        confirmText = "Create",
                        onDismiss = { showNewFolderDialog = false },
                        onConfirm = { name ->
                            createFolder(name)
                            showNewFolderDialog = false
                        }
                    )
                }

                renameTarget?.let { target ->
                    NameInputDialog(
                        title = "Rename PDF",
                        label = "New file name",
                        initialValue = target.nameWithoutExtension,
                        confirmText = "Rename",
                        onDismiss = { renameTarget = null },
                        onConfirm = { newName ->
                            renamePdf(target, newName)
                            renameTarget = null
                        }
                    )
                }

                moveTarget?.let { target ->
                    val allDirs = listAllDirectories(rootScansDir)
                    MoveFolderDialog(
                        fileName = target.name,
                        directories = allDirs,
                        rootDir = rootScansDir,
                        currentParent = target.parentFile ?: rootScansDir,
                        onDismiss = { moveTarget = null },
                        onConfirm = { destination ->
                            movePdf(target, destination)
                            moveTarget = null
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        transferServer?.stop()
        transferServer = null
        super.onDestroy()
    }

    private fun toggleTransfer() {
        if (transferBusy) return
        if (transferRunning) {
            stopTransfer()
            return
        }
        transferBusy = true
        statusMessage = "Starting PC transfer…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val server = TransferServer(rootScansDir, Build.MODEL)
                    server.start()
                    Result.success(server to (server.localIp ?: "unknown"))
                } catch (e: Exception) {
                    Result.failure<Pair<TransferServer, String>>(e)
                }
            }
            transferBusy = false
            result.onSuccess { (server, ip) ->
                transferServer = server
                transferRunning = true
                transferAddress = "http://$ip:${server.port}"
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                statusMessage = "PC transfer on — open EasyScanner on your PC"
            }.onFailure { error ->
                statusMessage = "PC transfer failed: ${error.message ?: "unknown error"}"
                Toast.makeText(this@MainActivity, statusMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopTransfer() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { transferServer?.stop() }
            transferServer = null
            transferRunning = false
            transferAddress = ""
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            statusMessage = "PC transfer stopped"
        }
    }

    private fun startDocumentScanner() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(20)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        val scanner = GmsDocumentScanning.getClient(options)
        scanner.getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                statusMessage = "Scanner error: ${e.localizedMessage ?: "Unavailable"}"
                Toast.makeText(this, statusMessage, Toast.LENGTH_LONG).show()
            }
    }

    private fun copyPdfToDir(sourceUri: Uri, targetDir: File): File? {
        return try {
            targetDir.mkdirs()
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(targetDir, "Scan_$timestamp.pdf")

            contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null

            outFile
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeName(raw: String): String {
        return raw.trim()
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("""\s+"""), "_")
    }

    private fun createFolder(rawName: String) {
        val safeName = sanitizeName(rawName)
        if (safeName.isEmpty()) {
            Toast.makeText(this, "Invalid folder name", Toast.LENGTH_SHORT).show()
            return
        }
        val activeDir = currentDir ?: rootScansDir
        val newFolder = File(activeDir, safeName)
        if (newFolder.exists()) {
            Toast.makeText(this, "Folder already exists", Toast.LENGTH_SHORT).show()
            return
        }
        if (newFolder.mkdirs()) {
            refreshListing()
            statusMessage = "Created folder: $safeName"
        } else {
            Toast.makeText(this, "Could not create folder", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleSelection(file: File) {
        val path = file.absolutePath
        if (selectedPaths.contains(path)) {
            selectedPaths.remove(path)
        } else {
            selectedPaths.add(path)
        }
    }

    private fun shareSelectedAsZip() {
        val activeDir = currentDir ?: rootScansDir
        val targets = (folders + pdfFiles).filter { selectedPaths.contains(it.absolutePath) }

        if (targets.isEmpty()) {
            Toast.makeText(this, "Select at least one file or folder", Toast.LENGTH_SHORT).show()
            return
        }

        val zipName = if (targets.size == 1) {
            "${targets.first().nameWithoutExtension}.zip"
        } else {
            "${activeDir.name}_bundle.zip"
        }

        val exportsDir = File(cacheDir, "exports").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        val zipFile = File(exportsDir, zipName)

        Thread {
            try {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                    targets.forEach { target ->
                        if (target.isDirectory) {
                            addFolderToZip(zos, target, target.name)
                        } else {
                            addFileToZip(zos, target, target.name)
                        }
                    }
                }

                runOnUiThread {
                    val authority = "$packageName.fileprovider"
                    val contentUri: Uri = FileProvider.getUriForFile(this, authority, zipFile)

                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }

                    selectedPaths.clear()
                    statusMessage = "Prepared ${zipFile.name}"
                    startActivity(Intent.createChooser(shareIntent, "Share ZIP"))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "ZIP failed: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun addFolderToZip(zos: ZipOutputStream, folder: File, baseEntryName: String) {
        val children = folder.listFiles().orEmpty()
        if (children.isEmpty()) {
            zos.putNextEntry(ZipEntry("$baseEntryName/"))
            zos.closeEntry()
            return
        }
        children.forEach { child ->
            val entryName = "$baseEntryName/${child.name}"
            if (child.isDirectory) {
                addFolderToZip(zos, child, entryName)
            } else {
                addFileToZip(zos, child, entryName)
            }
        }
    }

    private fun addFileToZip(zos: ZipOutputStream, file: File, entryName: String) {
        FileInputStream(file).use { fis ->
            BufferedInputStream(fis).use { bis ->
                zos.putNextEntry(ZipEntry(entryName))
                bis.copyTo(zos)
                zos.closeEntry()
            }
        }
    }

    private fun renamePdf(target: File, rawNewName: String) {
        val safeBase = sanitizeName(rawNewName).removeSuffix(".pdf")
        if (safeBase.isEmpty()) {
            Toast.makeText(this, "Invalid file name", Toast.LENGTH_SHORT).show()
            return
        }
        val parent = target.parentFile ?: return
        val dest = File(parent, "$safeBase.pdf")
        if (dest.absolutePath == target.absolutePath) return
        if (dest.exists()) {
            Toast.makeText(this, "A file with this name already exists", Toast.LENGTH_SHORT).show()
            return
        }
        if (target.renameTo(dest)) {
            refreshListing()
            statusMessage = "Renamed to ${dest.name}"
        } else {
            Toast.makeText(this, "Rename failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun movePdf(target: File, destinationDir: File) {
        destinationDir.mkdirs()
        val dest = File(destinationDir, target.name)
        if (dest.absolutePath == target.absolutePath) return
        if (dest.exists()) {
            Toast.makeText(this, "Destination already has ${target.name}", Toast.LENGTH_SHORT).show()
            return
        }
        if (target.renameTo(dest)) {
            selectedPaths.remove(target.absolutePath)
            refreshListing()
            statusMessage = "Moved ${target.name} to ${destinationDir.name}"
        } else {
            Toast.makeText(this, "Move failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun listAllDirectories(base: File): List<File> {
        val result = mutableListOf(base)
        base.walkTopDown()
            .filter { it.isDirectory && it.absolutePath != base.absolutePath }
            .sortedBy { it.absolutePath.lowercase(Locale.ROOT) }
            .forEach { result.add(it) }
        return result
    }

    private fun refreshListing() {
        val activeDir = currentDir ?: rootScansDir
        activeDir.mkdirs()

        val subDirs = activeDir.listFiles { it.isDirectory }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            .orEmpty()

        val pdfs = activeDir.listFiles { file ->
            file.isFile && file.extension.equals("pdf", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() }
            .orEmpty()

        folders.clear()
        folders.addAll(subDirs)

        pdfFiles.clear()
        pdfFiles.addAll(pdfs)
    }

    private fun sharePdfFile(file: File) {
        val authority = "$packageName.fileprovider"
        val contentUri: Uri = FileProvider.getUriForFile(this, authority, file)

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        startActivity(Intent.createChooser(shareIntent, "Share PDF"))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScannerScreen(
    pathLabel: String,
    canGoUp: Boolean,
    status: String,
    transferRunning: Boolean,
    transferBusy: Boolean,
    transferAddress: String,
    onToggleTransfer: () -> Unit,
    folders: List<File>,
    files: List<File>,
    selectedPaths: List<String>,
    onUpClick: () -> Unit,
    onNewFolderClick: () -> Unit,
    onScanClick: () -> Unit,
    onToggleSelect: (File) -> Unit,
    onClearSelection: () -> Unit,
    onShareZipClick: () -> Unit,
    onFolderClick: (File) -> Unit,
    onRenameClick: (File) -> Unit,
    onMoveClick: (File) -> Unit,
    onShareClick: (File) -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("EasyScanner") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onScanClick,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Scan Document")
                }
                OutlinedButton(onClick = onNewFolderClick) {
                    Text("+ Folder")
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("PC Transfer (Wi-Fi)", fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = when {
                                transferBusy -> "Starting server…"
                                transferRunning -> "On · $transferAddress\nKeep this app open while transferring"
                                else -> "Share these files and folders with the desktop app"
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onToggleTransfer,
                        enabled = !transferBusy
                    ) {
                        Text(if (transferRunning) "Stop" else "Start")
                    }
                }
            }

            if (selectedPaths.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onShareZipClick,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Share ZIP (${selectedPaths.size})")
                    }
                    OutlinedButton(onClick = onClearSelection) {
                        Text("Clear")
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = pathLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (canGoUp) {
                    TextButton(onClick = onUpClick) {
                        Text("Back")
                    }
                }
            }

            Text(text = "Status: $status", style = MaterialTheme.typography.bodySmall)
            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(folders, key = { it.absolutePath }) { folder ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onFolderClick(folder) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 14.dp, top = 6.dp, bottom = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Checkbox(
                                    checked = selectedPaths.contains(folder.absolutePath),
                                    onCheckedChange = { onToggleSelect(folder) }
                                )
                                Text("Folder: ${folder.name}", fontWeight = FontWeight.SemiBold)
                            }
                            Text("Open", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                items(files, key = { it.absolutePath }) { file ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 12.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Checkbox(
                                checked = selectedPaths.contains(file.absolutePath),
                                onCheckedChange = { onToggleSelect(file) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(file.name, fontWeight = FontWeight.Medium)
                                val sizeKb = (file.length() / 1024).coerceAtLeast(1)
                                Text("$sizeKb KB", style = MaterialTheme.typography.bodySmall)
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { onRenameClick(file) }) {
                                        Text("Rename")
                                    }
                                    OutlinedButton(onClick = { onMoveClick(file) }) {
                                        Text("Move")
                                    }
                                    OutlinedButton(onClick = { onShareClick(file) }) {
                                        Text("Share")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NameInputDialog(
    title: String,
    label: String,
    initialValue: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(label) },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun MoveFolderDialog(
    fileName: String,
    directories: List<File>,
    rootDir: File,
    currentParent: File,
    onDismiss: () -> Unit,
    onConfirm: (File) -> Unit
) {
    var selectedDir by remember { mutableStateOf(currentParent) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move $fileName") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(directories, key = { it.absolutePath }) { dir ->
                    val label = dir.relativeToOrSelf(rootDir).path
                        .let { if (it.isBlank() || it == ".") "Root" else "Root / $it" }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedDir = dir }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selectedDir.absolutePath == dir.absolutePath,
                            onClick = { selectedDir = dir }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(label)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selectedDir) }) {
                Text("Move")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}