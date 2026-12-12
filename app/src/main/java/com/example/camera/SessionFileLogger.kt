package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.example.camera.model.SessionLogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

class SessionFileLogger(
    private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val writeMutex = Mutex()
    private val pendingQueue = ConcurrentLinkedQueue<SessionLogEntry>()
    private val sessionStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val logFileName = "optica_tucana_$sessionStamp.log"

    private val bufferedLines = mutableListOf<String>()
    private var mediaStoreLogUri: Uri? = null
    private var safLogFileUri: Uri? = null
    private var directSdcardFile: File? = null
    private var activeLocationLabel: String = "Initialisation du journal…"

    init {
        bufferedLines += buildSessionHeader()
    }

    fun getInitialSafSuggestedUri(): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:OPTICA/LOG",
            )
        }.getOrNull()
    }

    fun hasSafBinding(): Boolean = !prefs.getString(KEY_SAF_TREE_URI, null).isNullOrBlank()

    fun enqueue(entries: List<SessionLogEntry>) {
        pendingQueue.addAll(entries)
    }

    suspend fun bindSafTreeUri(treeUri: Uri): String = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            prefs.edit().putString(KEY_SAF_TREE_URI, treeUri.toString()).apply()
            safLogFileUri = null
            drainQueueLocked()
            flushLocked()
            activeLocationLabel
        }
    }

    suspend fun appendEntries(entries: List<SessionLogEntry>): String {
        if (entries.isNotEmpty()) {
            pendingQueue.addAll(entries)
        }
        return flushPending()
    }

    suspend fun flushPending(): String = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val drained = drainQueueLocked()
            if (drained || (mediaStoreLogUri == null && directSdcardFile == null && safLogFileUri == null)) {
                flushLocked()
            }
            activeLocationLabel
        }
    }

    suspend fun getActiveLocation(): String = flushPending()

    private fun drainQueueLocked(): Boolean {
        var any = false
        while (true) {
            val entry = pendingQueue.poll() ?: break
            bufferedLines += "${entry.timestamp} [${entry.level.name}] [ID:${entry.cameraId}] ${entry.message}"
            any = true
        }
        return any
    }

    private fun flushLocked() {
        val fullText = bufferedLines.joinToString(separator = "\n", postfix = "\n")
        val targets = mutableListOf<String>()

        // 1. Try direct /sdcard/OPTICA/LOG (works on legacy/permissive ROMs or rooted shells)
        if (tryWriteDirectSdcard(fullText)) {
            targets += "/sdcard/OPTICA/LOG/$logFileName"
        }

        // 2. Try SAF-persisted folder (allows exact /sdcard/OPTICA/LOG on Android 11+ Scoped Storage)
        if (tryWriteSafTree(fullText)) {
            targets += "Dossier lié ($logFileName)"
        }

        // 3. Always maintain zero-permission MediaStore log in /sdcard/Documents/OPTICA/LOG
        if (targets.isEmpty() && tryWriteMediaStoreDocuments(fullText)) {
            targets += "/sdcard/Documents/OPTICA/LOG/$logFileName"
        }

        // 4. App-scoped external fallback (/sdcard/Android/data/<pkg>/files/OPTICA/LOG)
        if (targets.isEmpty()) {
            val fallback = tryWriteAppExternal(fullText)
            if (fallback != null) {
                targets += fallback
            }
        }

        activeLocationLabel = if (targets.isNotEmpty()) {
            targets.joinToString(" + ")
        } else {
            "Mémoire uniquement (écriture stockage indisponible)"
        }
    }

    @Suppress("DEPRECATION")
    private fun tryWriteDirectSdcard(content: String): Boolean {
        return runCatching {
            val file = directSdcardFile ?: run {
                val root = Environment.getExternalStorageDirectory() ?: return false
                val dir = File(root, "OPTICA/LOG")
                if (!dir.exists() && !dir.mkdirs()) return false
                if (!dir.canWrite()) return false
                File(dir, logFileName).also { directSdcardFile = it }
            }
            file.writeText(content)
            true
        }.getOrDefault(false)
    }

    private fun tryWriteSafTree(content: String): Boolean {
        val treeUriStr = prefs.getString(KEY_SAF_TREE_URI, null) ?: return false
        val treeUri = runCatching { Uri.parse(treeUriStr) }.getOrNull() ?: return false
        val resolver = context.contentResolver

        return runCatching {
            val docUri = safLogFileUri ?: run {
                val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
                val created = DocumentsContract.createDocument(
                    resolver,
                    parentUri,
                    "text/plain",
                    logFileName,
                ) ?: return false
                safLogFileUri = created
                created
            }

            resolver.openOutputStream(docUri, "wt")?.use { out ->
                out.write(content.toByteArray())
                out.flush()
            } ?: return false
            true
        }.getOrElse {
            safLogFileUri = null
            false
        }
    }

    private fun tryWriteMediaStoreDocuments(content: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val resolver = context.contentResolver

        return runCatching {
            val uri = mediaStoreLogUri ?: run {
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, logFileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/OPTICA/LOG")
                }
                val inserted = resolver.insert(collection, values) ?: return false
                mediaStoreLogUri = inserted
                inserted
            }

            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(content.toByteArray())
                out.flush()
            } ?: return false
            true
        }.getOrDefault(false)
    }

    private fun tryWriteAppExternal(content: String): String? {
        return runCatching {
            val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
            val logDir = File(baseDir, "OPTICA/LOG").apply { mkdirs() }
            val file = File(logDir, logFileName)
            file.writeText(content)
            file.absolutePath
        }.getOrNull()
    }

    private fun buildSessionHeader(): String = buildString {
        appendLine("====================================================")
        appendLine("OPTICA LIVE LOG - XIAOMI MI NOTE 10 (TUCANA)")
        appendLine("====================================================")
        appendLine("Session   : $sessionStamp")
        appendLine("Package   : ${context.packageName}")
        appendLine("Device    : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.BOARD})")
        appendLine("Android   : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        append("Build     : ${Build.DISPLAY}")
    }

    companion object {
        private const val PREFS_NAME = "optica_logger_prefs"
        private const val KEY_SAF_TREE_URI = "saf_optica_log_tree_uri"
    }
}
