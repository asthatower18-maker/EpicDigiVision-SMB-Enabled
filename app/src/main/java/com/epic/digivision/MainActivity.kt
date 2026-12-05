package com.epic.digivision

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import jcifs.smb.SmbFile
import jcifs.smb.SmbFileInputStream
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.CIFSContext
import jcifs.context.SingletonContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "digivision_android_prefs"
        private const val KEY_TREE_URI = "saved_folder_tree_uri"
        private const val KEY_LOCAL_FOLDER = "saved_local_folder_path"
        private const val KEY_SMB_HOST = "saved_smb_host"
        private const val KEY_SMB_SHARE = "saved_smb_share"
        private const val KEY_SMB_USER = "saved_smb_user"
        private const val KEY_SMB_PASS = "saved_smb_pass"
        private const val REQ_READ_STORAGE = 2001
    }

    private data class ExplorerChoice(
        val label: String,
        val component: ComponentName?,
        val isBuiltInLocal: Boolean = false,
        val isSystemChooser: Boolean = false
    )

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isExitDialogShowing = false
    private var pendingPrintRequest = false
    private var pendingBrowserMode: String? = null // "folder" or "files"
    private val smbFiles = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var smbRootUrl: String? = null
    private var smbContext: CIFSContext? = null
    private var pendingSmbBrowserMode: String? = null

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback ?: return@registerForActivityResult
            filePathCallback = null

            if (result.resultCode != Activity.RESULT_OK || result.data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }

            val data = result.data!!
            val uris = mutableListOf<Uri>()

            val clipData = data.clipData
            if (clipData != null) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }

            callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
            if (treeUri == null) return@registerForActivityResult

            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            } catch (_: SecurityException) {
                try {
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
            }

            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TREE_URI, treeUri.toString())
                .remove(KEY_LOCAL_FOLDER)
                .remove(KEY_SMB_HOST).remove(KEY_SMB_SHARE).remove(KEY_SMB_USER).remove(KEY_SMB_PASS)
                .apply()

            loadFolderTreeToWebView(treeUri, isRefresh = false)
        }

    private fun getSavedTreeUri(): Uri? {
        val raw = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null) ?: return null
        return try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun getSavedLocalFolder(): File? {
        val path = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LOCAL_FOLDER, null) ?: return null
        val dir = File(path)
        return if (dir.exists() && dir.isDirectory) dir else null
    }

    private fun saveLocalFolder(dir: File) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LOCAL_FOLDER, dir.absolutePath)
            .remove(KEY_TREE_URI)
            .remove(KEY_SMB_HOST).remove(KEY_SMB_SHARE).remove(KEY_SMB_USER).remove(KEY_SMB_PASS)
            .apply()
    }

    private fun showSmbConnectionDialog() {
        val saved = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(28, 8, 28, 0)
        }
        fun field(hint: String, value: String = "", password: Boolean = false): android.widget.EditText {
            return android.widget.EditText(this).apply {
                this.hint = hint
                setSingleLine(true)
                setText(value)
                if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                box.addView(this)
            }
        }
        val host = field("PC IP address (e.g. 172.24.6.138)", saved.getString(KEY_SMB_HOST, "") ?: "")
        val share = field("Share folder name (e.g. Plot)", saved.getString(KEY_SMB_SHARE, "") ?: "")
        val user = field("Username", saved.getString(KEY_SMB_USER, "") ?: "")
        val pass = field("Password", saved.getString(KEY_SMB_PASS, "") ?: "", true)
        AlertDialog.Builder(this)
            .setTitle("Connect PC Shared Folder")
            .setMessage("Enter the Windows PC share details. The phone and PC must be on the same network.")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val h = host.text.toString().trim()
                val sh = share.text.toString().trim().trim('/')
                val u = user.text.toString()
                val pw = pass.text.toString()
                if (h.isBlank() || sh.isBlank()) {
                    showSmbError("IP address and share folder name are required.")
                } else {
                    saved.edit().putString(KEY_SMB_HOST, h).putString(KEY_SMB_SHARE, sh)
                        .putString(KEY_SMB_USER, u).putString(KEY_SMB_PASS, pw)
                        .remove(KEY_TREE_URI).remove(KEY_LOCAL_FOLDER).apply()
                    connectSmbShare(h, sh, u, pw)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSmbError(message: String) {
        runOnUiThread {
            webView.evaluateJavascript("window.onAndroidFolderError && window.onAndroidFolderError(${JSONObject.quote(message)})", null)
        }
    }

    private fun connectSmbShare(host: String, share: String, user: String, password: String) {
        Thread {
            try {
                val auth = NtlmPasswordAuthenticator("", user, password)
                val context = SingletonContext.getInstance().withCredentials(auth)
                val rootUrl = "smb://${host}/$share/"
                val root = SmbFile(rootUrl, context)
                if (!root.exists() || !root.isDirectory) throw Exception("Share not found or access denied: $rootUrl")
                smbRootUrl = rootUrl
                smbContext = context
                smbFiles.clear()
                val payload = JSONArray()
                collectSmbFiles(root, "", payload, context)
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_SMB_HOST, host).putString(KEY_SMB_SHARE, share)
                    .putString(KEY_SMB_USER, user).putString(KEY_SMB_PASS, password).apply()
                val safeName = JSONObject.quote(share)
                val json = payload.toString()
                val pickerMode = pendingSmbBrowserMode
                pendingSmbBrowserMode = null
                runOnUiThread {
                    when (pickerMode) {
                        "files", "openFolder" -> showNativeSmbBrowser(rootUrl, pickerMode)
                        else -> webView.evaluateJavascript("window.onAndroidFolderSelected && window.onAndroidFolderSelected($json, $safeName)", null)
                    }
                }
            } catch (e: Exception) {
                showSmbError("SMB connection failed: ${e.message ?: "Check IP, share name, username and password."}")
            }
        }.start()
    }

    private fun collectSmbFiles(directory: SmbFile, relative: String, out: JSONArray, context: CIFSContext) {
        // Keep the listing on the authenticated CIFS context and normalize names returned by
        // different Windows/Samba servers (some expose a trailing slash or an SMB ;version suffix).
        val children = directory.listFiles()
        for (child in children) {
            val rawName = child.name.trim().trimEnd('/')
            if (rawName.isBlank() || rawName == "." || rawName == ".." || rawName.startsWith(".")) continue
            val name = rawName.substringAfterLast('/')
            if (name.isBlank()) continue
            val rel = if (relative.isEmpty()) name else "$relative/$name"
            val isDir = try { child.isDirectory || child.name.endsWith("/") } catch (_: Exception) { child.name.endsWith("/") }
            if (isDir) {
                out.put(JSONObject().apply {
                    put("name", name)
                    put("relativePath", rel)
                    put("kind", "directory")
                })
                collectSmbFiles(child, rel, out, context)
            } else if (isSupportedPatternFile(name)) {
                val token = UUID.randomUUID().toString()
                smbFiles[token] = child.toString()
                out.put(JSONObject().apply {
                    put("name", name.substringBeforeLast(';'))
                    put("relativePath", rel.substringBeforeLast(';'))
                    put("uri", "smbfile://$token")
                })
            }
        }
    }

    private fun loadSavedSmbShare(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val host = prefs.getString(KEY_SMB_HOST, null) ?: return false
        val share = prefs.getString(KEY_SMB_SHARE, null) ?: return false
        connectSmbShare(host, share, prefs.getString(KEY_SMB_USER, "") ?: "", prefs.getString(KEY_SMB_PASS, "") ?: "")
        return true
    }

    private fun isSupportedPatternFile(name: String): Boolean {
        // Windows/Samba servers may return names with padding or an SMB version suffix (e.g. ;1).
        val normalized = name.trim().substringBeforeLast(';').trimEnd('.').lowercase()
        return normalized.endsWith(".plt") ||
            normalized.endsWith(".hpgl") ||
            normalized.endsWith(".hpg") ||
            normalized.endsWith(".zip")
    }

    /**
     * Queries installed apps that can open documents/files or folders (including Google Drive
     * and preinstalled/third-party explorers) and shows a popup chooser.
     */
    private fun showExplorerPopupChooser(mode: String) {
        if (isFinishing) return

        val probeIntent = if (mode == "folder") {
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }

        val resolveFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PackageManager.MATCH_DEFAULT_ONLY
        } else {
            0
        }

        val resolvedList: List<ResolveInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    probeIntent,
                    PackageManager.ResolveInfoFlags.of(resolveFlags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(probeIntent, resolveFlags)
            }
        } catch (_: Exception) {
            emptyList()
        }

        val choices = mutableListOf<ExplorerChoice>()
        val seenPackages = mutableSetOf<String>()

        for (info in resolvedList) {
            val actInfo = info.activityInfo ?: continue
            if (actInfo.packageName == packageName) continue
            if (!seenPackages.add(actInfo.packageName)) continue

            val appLabel = try {
                info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }.ifEmpty { actInfo.packageName }

            val comp = ComponentName(actInfo.packageName, actInfo.name)
            val prefix = if (actInfo.packageName.contains("drive", ignoreCase = true) ||
                appLabel.contains("drive", ignoreCase = true)
            ) {
                "☁️ "
            } else {
                "📂 "
            }

            choices.add(
                ExplorerChoice(
                    label = "$prefix$appLabel",
                    component = comp
                )
            )
        }

        choices.add(0, ExplorerChoice("🌐 Connect PC Shared Folder (SMB)", null, isBuiltInLocal = false))

        // Always include built-in local/USB explorer option
        choices.add(
            ExplorerChoice(
                label = "📐 Built-in DigiVision Local / USB Browser",
                component = null,
                isBuiltInLocal = true
            )
        )

        // Include standard Android chooser if external handlers exist
        if (resolvedList.isNotEmpty()) {
            choices.add(
                ExplorerChoice(
                    label = "🔀 System Chooser (All Matching Apps)",
                    component = null,
                    isSystemChooser = true
                )
            )
        }

        val labels = choices.map { it.label }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(
                if (mode == "folder") "Choose Folder Explorer / App"
                else "Choose File Explorer / Drive App"
            )
            .setItems(labels) { dialog, which ->
                dialog.dismiss()
                val chosen = choices[which]

                if (chosen.label.startsWith("🌐 Connect PC Shared Folder")) {
                    pendingSmbBrowserMode = mode
                    showSmbConnectionDialog()
                    return@setItems
                }

                if (chosen.isBuiltInLocal) {
                    openBuiltInLocalBrowser(mode)
                    return@setItems
                }

                if (chosen.isSystemChooser) {
                    launchIntentWithMode(probeIntent, mode, useChooser = true)
                    return@setItems
                }

                if (chosen.component != null) {
                    val targetedIntent = Intent(probeIntent).apply {
                        component = chosen.component
                    }
                    launchIntentWithMode(targetedIntent, mode, useChooser = false)
                }
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                if (mode == "files") {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                dialog.dismiss()
                hideSystemBars()
            }
            .setOnCancelListener {
                if (mode == "files") {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                hideSystemBars()
            }
            .show()
    }

    private fun launchIntentWithMode(baseIntent: Intent, mode: String, useChooser: Boolean) {
        try {
            if (mode == "folder") {
                val launchIntent = if (useChooser) {
                    Intent.createChooser(baseIntent, "Select Folder")
                } else {
                    baseIntent
                }
                startActivityForResultOrTree(launchIntent)
            } else {
                val launchIntent = if (useChooser) {
                    Intent.createChooser(baseIntent, "Select PLT / HPGL / ZIP Files")
                } else {
                    baseIntent
                }
                filePickerLauncher.launch(launchIntent)
            }
        } catch (_: Exception) {
            openBuiltInLocalBrowser(mode)
        }
    }

    private fun startActivityForResultOrTree(intent: Intent) {
        if (intent.action == Intent.ACTION_OPEN_DOCUMENT_TREE) {
            folderPickerLauncher.launch(getSavedTreeUri())
        } else {
            // When wrapped in ACTION_CHOOSER, forward the underlying tree intent to folderPickerLauncher
            val extraIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
            }
            if (extraIntent?.action == Intent.ACTION_OPEN_DOCUMENT_TREE) {
                folderPickerLauncher.launch(getSavedTreeUri())
            } else {
                filePickerLauncher.launch(intent)
            }
        }
    }

    private fun openBuiltInLocalBrowser(mode: String) {
        if (!hasStorageReadPermission()) {
            requestStoragePermissionForBrowser(mode)
        } else {
            showNativeStorageBrowser(getInitialBrowserDirectory(), mode)
        }
    }

    private fun hasStorageReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasRead = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            return hasRead || canReadAnyStorageRoot()
        }
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun canReadAnyStorageRoot(): Boolean {
        val roots = getCandidateStorageRoots()
        return roots.any { it.exists() && it.canRead() && (it.listFiles()?.isNotEmpty() == true) }
    }

    private fun requestStoragePermissionForBrowser(mode: String) {
        pendingBrowserMode = mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            REQ_READ_STORAGE
        )
    }

    override fun onResume() {
        super.onResume()
        val mode = pendingBrowserMode
        if (mode != null) {
            pendingBrowserMode = null
            showNativeStorageBrowser(getInitialBrowserDirectory(), mode)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_READ_STORAGE) {
            val mode = pendingBrowserMode
            pendingBrowserMode = null
            if (mode != null) {
                showNativeStorageBrowser(getInitialBrowserDirectory(), mode)
            }
        }
    }

    private fun getCandidateStorageRoots(): List<File> {
        val roots = mutableListOf<File>()

        Environment.getExternalStorageDirectory()?.let {
            if (it.exists()) roots.add(it)
        }

        val storageMount = File("/storage")
        if (storageMount.exists() && storageMount.isDirectory) {
            storageMount.listFiles()?.forEach { child ->
                if (child.isDirectory &&
                    child.name != "emulated" &&
                    child.name != "self"
                ) {
                    roots.add(child)
                }
            }
        }

        getExternalFilesDirs(null)?.filterNotNull()?.forEach { appDir ->
            if (appDir.exists()) roots.add(appDir)
            var cur: File? = appDir
            var steps = 0
            while (cur != null && steps < 4) {
                if (cur.absolutePath == "/storage" || cur.absolutePath == "/storage/emulated/0") {
                    roots.add(cur)
                    break
                }
                if (cur.parentFile?.absolutePath == "/storage" && cur.name != "emulated" && cur.name != "self") {
                    roots.add(cur)
                    break
                }
                cur = cur.parentFile
                steps++
            }
        }

        return roots.distinctBy { it.absolutePath }
    }

    private fun getInitialBrowserDirectory(): File {
        getSavedLocalFolder()?.let { return it }
        val primary = Environment.getExternalStorageDirectory()
        if (primary != null && primary.exists() && primary.canRead()) {
            return primary
        }
        return getCandidateStorageRoots().firstOrNull() ?: File("/storage/emulated/0")
    }

    /** Root-folder picker with explicit Enter navigation (single click only selects). */
    private fun showNativeRootFolderBrowser(initialDir: File) {
        val history = mutableListOf(initialDir)
        var historyIndex = 0
        var selected: File? = null
        lateinit var render: () -> Unit
        render = {
            val current = history[historyIndex]
            selected = null
            val root = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(18, 12, 18, 8)
            }
            root.addView(android.widget.TextView(this).apply {
                text = current.absolutePath
                textSize = 14f
                setPadding(4, 4, 4, 10)
            })
            val rows = mutableListOf<File>()
            current.parentFile?.takeIf { current.absolutePath != "/" && current.absolutePath != "/storage" }?.let { rows.add(it) }
            current.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }?.let { rows.addAll(it) }
            val labels = rows.map { f ->
                if (f == current.parentFile) "⬆️ .. (${f.name.ifEmpty { f.absolutePath }})" else "📁 ${f.name}"
            }
            val list = android.widget.ListView(this)
            list.choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, labels)
            list.setOnItemClickListener { _, _, position, _ -> selected = rows[position]; list.setItemChecked(position, true) }
            root.addView(list, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))

            val bar = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
            lateinit var dlg: AlertDialog
            fun button(label: String, enabled: Boolean = true, action: () -> Unit) {
                bar.addView(android.widget.Button(this).apply {
                    text = label; isEnabled = enabled; setOnClickListener { action() }
                }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            }
            button("Enter") {
                val folder = selected
                if (folder?.isDirectory == true) {
                    while (history.size > historyIndex + 1) history.removeAt(history.lastIndex)
                    history.add(folder); historyIndex++; dlg.dismiss(); render()
                } else android.widget.Toast.makeText(this, "Select a folder first.", android.widget.Toast.LENGTH_SHORT).show()
            }
            button("Back", historyIndex > 0) { historyIndex--; dlg.dismiss(); render() }
            button("Forward", historyIndex < history.lastIndex) { historyIndex++; dlg.dismiss(); render() }
            button("Use This Folder") {
                dlg.dismiss()
                saveLocalFolder(current)
                loadLocalFolderToWebView(current, isRefresh = false)
                hideSystemBars()
            }
            button("Cancel") { dlg.dismiss(); hideSystemBars() }
            root.addView(bar)
            dlg = AlertDialog.Builder(this).setTitle("Set Root Folder").setView(root).create()
            dlg.setOnCancelListener { hideSystemBars() }
            dlg.show()
            dlg.window?.setLayout((resources.displayMetrics.widthPixels * .96).toInt(), (resources.displayMetrics.heightPixels * .88).toInt())
        }
        render()
    }

    private fun showNativeStorageBrowser(currentDir: File, mode: String) {
        if (mode == "folder") { showNativeRootFolderBrowser(currentDir); return }
        if (isFinishing) return
        if (mode == "files") {
            showNativeFilePickerWithNavigation(currentDir)
            return
        }

        val entries = mutableListOf<Pair<String, File?>>()
        val roots = getCandidateStorageRoots()
        if (roots.size > 1) {
            entries.add("💾 Switch Storage / USB Drive..." to null)
        }

        val parent = currentDir.parentFile
        if (parent != null && currentDir.absolutePath != "/" && currentDir.absolutePath != "/storage") {
            entries.add("⬆️ .. (${parent.name.ifEmpty { parent.absolutePath }})" to parent)
        }

        val children = currentDir.listFiles()?.sortedWith(
            compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
        ) ?: emptyList()

        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                entries.add("📁 ${child.name}" to child)
            } else if (isSupportedPatternFile(child.name)) {
                val icon = if (child.name.lowercase().endsWith(".zip")) "🗜️" else "📐"
                entries.add("$icon ${child.name}" to child)
            }
        }

        if (entries.isEmpty()) {
            entries.add("⚙️ Grant All Files Access (if empty/restricted)" to File("__GRANT_ACCESS__"))
        }

        val labels = entries.map { it.first }.toTypedArray()

        val dialogBuilder = AlertDialog.Builder(this)
            .setTitle(
                if (mode == "folder") "Set Root Folder: ${currentDir.absolutePath}"
                else if (mode == "openFolder") "Load Folder: ${currentDir.absolutePath}"
                else "Select File: ${currentDir.absolutePath}"
            )
            .setItems(labels) { dialog, which ->
                val target = entries[which].second
                dialog.dismiss()
                if (target == null) {
                    showStorageRootChooser(mode)
                    return@setItems
                }
                if (target.path == "__GRANT_ACCESS__") {
                    requestStoragePermissionForBrowser(mode)
                    return@setItems
                }
                if (target.isDirectory) {
                    showNativeStorageBrowser(target, mode)
                } else {
                    if (mode == "files") {
                        val cb = filePathCallback
                        filePathCallback = null
                        cb?.onReceiveValue(arrayOf(Uri.fromFile(target)))
                    } else if (mode == "folder") {
                        val parentDir = target.parentFile ?: currentDir
                        saveLocalFolder(parentDir)
                        loadLocalFolderToWebView(parentDir, isRefresh = false)
                    } else {
                        // Open Folder is a folder-import workflow; clicking a file must not
                        // silently replace the saved Explorer root.
                        showNativeStorageBrowser(currentDir, mode)
                    }
                    hideSystemBars()
                }
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                if (mode == "files") {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                dialog.dismiss()
                hideSystemBars()
            }
            .setOnCancelListener {
                if (mode == "files") {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                hideSystemBars()
            }

        if (mode == "folder") {
            dialogBuilder.setPositiveButton("Use This Folder") { dialog, _ ->
                dialog.dismiss()
                saveLocalFolder(currentDir)
                loadLocalFolderToWebView(currentDir, isRefresh = false)
                hideSystemBars()
            }
        } else if (mode == "openFolder") {
            dialogBuilder.setPositiveButton("Load Folder") { dialog, _ ->
                dialog.dismiss()
                val hasSubfolders = currentDir.listFiles()?.any { it.isDirectory && !it.name.startsWith(".") } == true
                fun load(include: Boolean) { Thread { val payload=JSONArray(); if(include) collectLocalFilesRecursively(currentDir,"",payload) else collectLocalFilesDirect(currentDir,"",payload); val json=payload.toString(); val safeName=JSONObject.quote(currentDir.name.ifEmpty{currentDir.absolutePath}); runOnUiThread { webView.evaluateJavascript("window.onAndroidOpenFolderSelected && window.onAndroidOpenFolderSelected($json, $safeName)",null); hideSystemBars() } }.start() }
                if (hasSubfolders) AlertDialog.Builder(this).setTitle("Load folder contents").setMessage("Subfolders are available. Include files from subfolders too?").setPositiveButton("Open With Subfolder"){_,_->load(true)}.setNegativeButton("Open Without Subfolder"){_,_->load(false)}.setNeutralButton("Cancel"){dialog,_->dialog.dismiss();hideSystemBars()}.show() else load(false)
            }
        }

        dialogBuilder.show()
    }


    /** Open Files browser: selection is single-click; Enter navigates into a folder. */
    private fun showNativeFilePickerWithNavigation(initialDir: File) {
        val history = mutableListOf(initialDir)
        var historyIndex = 0
        var selected: File? = null
        lateinit var render: () -> Unit
        fun finishFolder(folder: File) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            val subfolders = folder.listFiles()?.any { it.isDirectory && !it.name.startsWith(".") } == true
            val load = { include: Boolean ->
                Thread {
                    val payload = JSONArray()
                    if (include) collectLocalFilesRecursively(folder, "", payload)
                    else collectLocalFilesDirect(folder, "", payload)
                    val json = payload.toString(); val name = JSONObject.quote(folder.name.ifEmpty { folder.absolutePath })
                    runOnUiThread { webView.evaluateJavascript("window.onAndroidOpenFolderSelected && window.onAndroidOpenFolderSelected($json, $name)", null); hideSystemBars() }
                }.start()
            }
            if (subfolders) AlertDialog.Builder(this).setTitle("Load folder contents")
                .setMessage("Subfolders are available. Include files from subfolders too?")
                .setPositiveButton("Open With Subfolder") { _, _ -> load(true) }
                .setNegativeButton("Open Without Subfolder") { _, _ -> load(false) }
                .setNeutralButton("Cancel") { dialog, _ -> dialog.dismiss(); hideSystemBars() }
                .setOnCancelListener { hideSystemBars() }.show()
            else load(false)
        }
        render = {
            val current = history[historyIndex]; selected = null
            val root = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(18,12,18,8) }
            root.addView(android.widget.TextView(this).apply { text=current.absolutePath; textSize=14f; setPadding(4,4,4,10) })
            val list = android.widget.ListView(this)
            val rows = mutableListOf<File>()
            current.listFiles()?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))?.forEach { f -> if (!f.name.startsWith(".") && (f.isDirectory || isSupportedPatternFile(f.name))) rows.add(f) }
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, rows.map { (if(it.isDirectory) "📁 " else "📄 ")+it.name })
            list.choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            list.setOnItemClickListener { _,_,pos,_ -> selected=rows[pos]; list.setItemChecked(pos,true) }
            root.addView(list, android.widget.LinearLayout.LayoutParams(-1,0,1f))
            val actions=android.widget.LinearLayout(this).apply { gravity=android.view.Gravity.CENTER; orientation=android.widget.LinearLayout.HORIZONTAL }
            lateinit var dialog: AlertDialog
            fun btn(label:String, enabled:Boolean=true, action:()->Unit) { actions.addView(android.widget.Button(this).apply { text=label; isEnabled=enabled; setOnClickListener { action() } }, android.widget.LinearLayout.LayoutParams(0,-2,1f)) }
            btn("Load All File") { dialog.dismiss(); finishFolder(selected?.takeIf{it.isDirectory} ?: current) }
            btn("Single File") { val f=selected; if(f?.isFile==true && isSupportedPatternFile(f.name)){ filePathCallback?.onReceiveValue(arrayOf(Uri.fromFile(f))); filePathCallback=null; dialog.dismiss(); hideSystemBars() } else android.widget.Toast.makeText(this,"Select one PLT / HPGL / ZIP file.",0).show() }
            btn("Enter") { val f=selected; if(f?.isDirectory==true){ while(history.size>historyIndex+1) history.removeAt(history.lastIndex); history.add(f); historyIndex++; dialog.dismiss(); render() } }
            btn("Back", historyIndex>0) { historyIndex--; dialog.dismiss(); render() }
            btn("Forward", historyIndex<history.lastIndex) { historyIndex++; dialog.dismiss(); render() }
            btn("Cancel") { filePathCallback?.onReceiveValue(null); filePathCallback=null; dialog.dismiss(); hideSystemBars() }
            root.addView(actions)
            dialog=AlertDialog.Builder(this).setTitle("Open Files / Folder").setView(root).create()
            dialog.setOnCancelListener { filePathCallback?.onReceiveValue(null); filePathCallback=null; hideSystemBars() }
            dialog.show(); dialog.window?.setLayout((resources.displayMetrics.widthPixels*.96).toInt(),(resources.displayMetrics.heightPixels*.88).toInt())
        }
        render()
    }

    private fun collectLocalFilesDirect(directory: File, relative: String, out: JSONArray) {
        directory.listFiles()?.forEach { child ->
            if (child.name.startsWith(".")) return@forEach
            if (child.isFile && isSupportedPatternFile(child.name)) out.put(JSONObject().apply { put("name",child.name); put("relativePath",if(relative.isEmpty()) child.name else "$relative/${child.name}"); put("uri",Uri.fromFile(child).toString()) })
        }
    }

    /** Authenticated SMB browser used by both Open Files and Open Folder dialogs. */
    private fun showNativeSmbBrowser(startUrl: String, mode: String) {
        val context = smbContext ?: return showSmbError("SMB session expired. Please reconnect.")
        val history = mutableListOf(startUrl); var index=0; var selected:SmbFile?=null
        lateinit var render:()->Unit
        fun loadRemoteFolder(folder:SmbFile, include:Boolean) {
            Thread {
                val payload=JSONArray()
                fun walk(dir:SmbFile, rel:String) { dir.listFiles().forEach { f -> val nm=f.name.trim().trimEnd('/').substringAfterLast('/'); if(nm.isBlank()||nm=="."||nm=="..") return@forEach
                    val path=if(rel.isEmpty()) nm else "$rel/$nm"
                    if(f.isDirectory) { if(include) { payload.put(JSONObject().put("name",nm).put("relativePath",path).put("kind","directory")); walk(f,path) } }
                    else if(isSupportedPatternFile(nm)) { val token=UUID.randomUUID().toString(); smbFiles[token]=f.toString(); payload.put(JSONObject().put("name",nm.substringBeforeLast(';')).put("relativePath",path.substringBeforeLast(';')).put("uri","smbfile://$token")) }
                } }
                try { walk(folder,""); val json=payload.toString(); val name=JSONObject.quote(folder.name.trimEnd('/')); runOnUiThread { webView.evaluateJavascript("window.onAndroidOpenFolderSelected && window.onAndroidOpenFolderSelected($json, $name)",null); hideSystemBars() } }
                catch(e:Exception){ showSmbError("Unable to load SMB folder: ${e.message}") }
            }.start()
        }
        fun chooseFolder(folder:SmbFile) {
            Thread { try { val hasSub=folder.listFiles().any{it.isDirectory}; runOnUiThread {
                val load={ include:Boolean -> loadRemoteFolder(folder,include) }
                if(hasSub) AlertDialog.Builder(this).setTitle("Load folder contents").setMessage("Subfolders are available. Include files from subfolders too?").setPositiveButton("Open With Subfolder"){_,_->load(true)}.setNegativeButton("Open Without Subfolder"){_,_->load(false)}.setNeutralButton("Cancel"){dialog,_->dialog.dismiss();hideSystemBars()}.show()
                else load(false)
            } } catch(e:Exception){ showSmbError("Unable to inspect SMB folder: ${e.message}") } }.start()
        }
        render={ val current=history[index]; selected=null
            Thread { try { val dir=SmbFile(current,context); val entries=dir.listFiles().filter{it.name!="./"&&it.name!="../"}.sortedWith(compareBy<SmbFile>({!it.isDirectory},{it.name.lowercase()})); runOnUiThread {
                val root=android.widget.LinearLayout(this).apply{orientation=1;setPadding(18,12,18,8)}; root.addView(android.widget.TextView(this).apply{text=current;textSize=14f})
                val list=android.widget.ListView(this); list.adapter=android.widget.ArrayAdapter(this,android.R.layout.simple_list_item_activated_1,entries.map{(if(it.isDirectory)"📁 " else "📄 ")+it.name.trimEnd('/')}); list.choiceMode=1
                list.setOnItemClickListener{_,_,p,_->selected=entries[p];list.setItemChecked(p,true)}
                root.addView(list,android.widget.LinearLayout.LayoutParams(-1,0,1f)); val bar=android.widget.LinearLayout(this).apply{gravity=android.view.Gravity.CENTER}
                lateinit var dlg:AlertDialog
                fun b(t:String,en:Boolean=true,a:()->Unit){bar.addView(android.widget.Button(this).apply{text=t;isEnabled=en;setOnClickListener{a()}},android.widget.LinearLayout.LayoutParams(0,-2,1f))}
                b("Load All File"){dlg.dismiss();filePathCallback?.onReceiveValue(null);filePathCallback=null;chooseFolder(selected?.takeIf{it.isDirectory}?:dir)}
                b("Single File"){val f=selected;if(f!=null&&!f.isDirectory&&isSupportedPatternFile(f.name)){val token=UUID.randomUUID().toString();smbFiles[token]=f.toString();filePathCallback?.onReceiveValue(arrayOf(Uri.parse("smbfile://$token")));filePathCallback=null;dlg.dismiss();hideSystemBars()}else android.widget.Toast.makeText(this,"Select one PLT / HPGL / ZIP file.",0).show()}
                b("Enter"){val f=selected;if(f?.isDirectory==true){history.add(f.toString());index++;dlg.dismiss();render()}}
                b("Back",index>0){index--;dlg.dismiss();render()}; b("Forward",index<history.lastIndex){index++;dlg.dismiss();render()}; b("Cancel"){filePathCallback?.onReceiveValue(null);filePathCallback=null;dlg.dismiss();hideSystemBars()}
                root.addView(bar); dlg=AlertDialog.Builder(this).setTitle("SMB: $current").setView(root).create();dlg.setOnCancelListener{filePathCallback?.onReceiveValue(null);filePathCallback=null;hideSystemBars()};dlg.show();dlg.window?.setLayout((resources.displayMetrics.widthPixels*.96).toInt(),(resources.displayMetrics.heightPixels*.88).toInt())
            } } catch(e:Exception){showSmbError("SMB folder navigation failed: ${e.message}")} }.start()
        }
        render()
    }

    private fun showStorageRootChooser(mode: String) {
        val roots = getCandidateStorageRoots()
        val labels = roots.map { root ->
            when {
                root.absolutePath == "/storage/emulated/0" -> "📱 Internal Storage (${root.absolutePath})"
                root.absolutePath.contains("/Android/data/") -> "📂 App Folder (${root.absolutePath})"
                else -> "🔌 External / USB (${root.name}: ${root.absolutePath})"
            }
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select Storage Location")
            .setItems(labels) { dialog, which ->
                dialog.dismiss()
                showNativeStorageBrowser(roots[which], mode)
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                if (mode == "files") {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                dialog.dismiss()
                hideSystemBars()
            }
            .show()
    }

    private fun loadLocalFolderToWebView(folder: File, isRefresh: Boolean) {
        Thread {
            val folderName = folder.name.ifEmpty { folder.absolutePath }
            val filesArray = JSONArray()
            collectLocalFilesRecursively(folder, "", filesArray)
            val jsonPayload = filesArray.toString()
            val safeName = JSONObject.quote(folderName)
            val jsCallback = if (isRefresh) {
                "window.onAndroidFolderRefreshed && window.onAndroidFolderRefreshed($jsonPayload, $safeName)"
            } else {
                "window.onAndroidFolderSelected && window.onAndroidFolderSelected($jsonPayload, $safeName)"
            }
            runOnUiThread {
                webView.evaluateJavascript(jsCallback, null)
            }
        }.start()
    }

    private fun collectLocalFilesRecursively(
        directory: File,
        currentPath: String,
        outArray: JSONArray
    ) {
        val children = directory.listFiles() ?: return
        for (child in children) {
            val childName = child.name
            if (childName.startsWith(".")) continue
            val relPath = if (currentPath.isEmpty()) childName else "$currentPath/$childName"

            if (child.isDirectory) {
                outArray.put(JSONObject().apply {
                    put("name", childName)
                    put("relativePath", relPath)
                    put("kind", "directory")
                })
                collectLocalFilesRecursively(child, relPath, outArray)
            } else if (child.isFile && isSupportedPatternFile(childName)) {
                val obj = JSONObject().apply {
                    put("name", childName)
                    put("relativePath", relPath)
                    put("uri", Uri.fromFile(child).toString())
                }
                outArray.put(obj)
            }
        }
    }

    private fun loadFolderTreeToWebView(treeUri: Uri, isRefresh: Boolean) {
        Thread {
            val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
            val folderName = rootDoc?.name ?: "Android Folder"
            val filesArray = JSONArray()
            if (rootDoc != null) {
                collectFileMetadataRecursively(rootDoc, "", filesArray)
            }
            val jsonPayload = filesArray.toString()
            val safeName = JSONObject.quote(folderName)
            val jsCallback = if (isRefresh) {
                "window.onAndroidFolderRefreshed && window.onAndroidFolderRefreshed($jsonPayload, $safeName)"
            } else {
                "window.onAndroidFolderSelected && window.onAndroidFolderSelected($jsonPayload, $safeName)"
            }

            runOnUiThread {
                webView.evaluateJavascript(jsCallback, null)
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setInitialScale(100)
        }
        setContentView(webView)

        @Suppress("DEPRECATION")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (pendingPrintRequest && view != null) {
                    pendingPrintRequest = false
                    createWebPrintJob(view)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                showExplorerPopupChooser("files")
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: android.webkit.JsResult?
            ): Boolean {
                if (isFinishing) {
                    result?.cancel()
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("DigiVision")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ ->
                        result?.confirm()
                        hideSystemBars()
                    }
                    .setOnCancelListener {
                        result?.cancel()
                        hideSystemBars()
                    }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackOrCloseRequest()
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
        webView.requestFocus()
    }

    private fun collectFileMetadataRecursively(
        directory: DocumentFile,
        currentPath: String,
        outArray: JSONArray
    ) {
        directory.listFiles().forEach { entry ->
            val entryName = entry.name ?: return@forEach
            val relativePath = if (currentPath.isEmpty()) entryName else "$currentPath/$entryName"

            if (entry.isDirectory) {
                outArray.put(JSONObject().apply {
                    put("name", entryName)
                    put("relativePath", relativePath)
                    put("kind", "directory")
                })
                collectFileMetadataRecursively(entry, relativePath, outArray)
            } else if (entry.isFile && isSupportedPatternFile(entryName)) {
                val fileObj = JSONObject().apply {
                    put("name", entryName)
                    put("relativePath", relativePath)
                    put("uri", entry.uri.toString())
                }
                outArray.put(fileObj)
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        // Toolbar Open Folder: import the chosen directory without changing the saved Explorer root.
        fun openFolder() {
            runOnUiThread {
                if (!hasStorageReadPermission()) requestStoragePermissionForBrowser("openFolder")
                else showNativeStorageBrowser(getInitialBrowserDirectory(), "openFolder")
            }
        }

        // Protected Explorer root selection remains a separate operation.
        @JavascriptInterface
        fun setRootFolder() {
            runOnUiThread { showExplorerPopupChooser("folder") }
        }

        @JavascriptInterface
        fun showExplorerChooser(mode: String = "files") {
            runOnUiThread {
                showExplorerPopupChooser(if (mode == "folder") "folder" else "files")
            }
        }

        @JavascriptInterface
        fun refreshFolder() {
            runOnUiThread {
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_SMB_HOST, null) != null) {
                    loadSavedSmbShare()
                    return@runOnUiThread
                }
                val savedLocal = getSavedLocalFolder()
                if (savedLocal != null) {
                    loadLocalFolderToWebView(savedLocal, isRefresh = true)
                    return@runOnUiThread
                }

                val savedUri = getSavedTreeUri()
                if (savedUri != null) {
                    loadFolderTreeToWebView(savedUri, isRefresh = true)
                    return@runOnUiThread
                }

                val initialDir = getInitialBrowserDirectory()
                if (initialDir.exists() && initialDir.canRead()) {
                    loadLocalFolderToWebView(initialDir, isRefresh = true)
                } else {
                    showExplorerPopupChooser("folder")
                }
            }
        }

        @JavascriptInterface
        fun readFileBase64(uriString: String): String {
            return try {
                val bytes = if (uriString.startsWith("smbfile://")) {
                    val token = uriString.removePrefix("smbfile://")
                    val remote = smbFiles[token] ?: return ""
                    val context = smbContext ?: return ""
                    SmbFileInputStream(SmbFile(remote, context)).use { it.readBytes() }
                } else {
                    val uri = Uri.parse(uriString)
                    if (uri.scheme == "file" && uri.path != null) {
                        File(uri.path!!).readBytes()
                    } else {
                        contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return ""
                    }
                }
                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun readFileText(uriString: String): String {
            return try {
                if (uriString.startsWith("smbfile://")) {
                    val token = uriString.removePrefix("smbfile://")
                    val remote = smbFiles[token] ?: return ""
                    val context = smbContext ?: return ""
                    return SmbFileInputStream(SmbFile(remote, context)).bufferedReader().use { it.readText() }
                }
                val uri = Uri.parse(uriString)
                if (uri.scheme == "file" && uri.path != null) {
                    File(uri.path!!).readText()
                } else {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        stream.bufferedReader().use { it.readText() }
                    } ?: ""
                }
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun hasSavedFolder(): Boolean = getSavedLocalFolder() != null || getSavedTreeUri() != null ||
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SMB_HOST, null) != null

        @JavascriptInterface
        fun hasFolderPicker(): Boolean = true
    }

    private fun createWebPrintJob(view: WebView) {
        val printManager = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        val jobName = "${getString(R.string.app_name)} Document"
        val printAdapter = view.createPrintDocumentAdapter(jobName)
        printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
    }

    private fun handleBackOrCloseRequest() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            showExitConfirmationDialog()
        }
    }

    private fun showExitConfirmationDialog() {
        if (isExitDialogShowing || isFinishing) return
        isExitDialogShowing = true

        AlertDialog.Builder(this)
            .setTitle("Close App?")
            .setMessage("Are you sure you want to close the app?")
            .setPositiveButton("Close") { _, _ ->
                isExitDialogShowing = false
                finish()
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                isExitDialogShowing = false
                dialog.dismiss()
                hideSystemBars()
            }
            .setOnCancelListener {
                isExitDialogShowing = false
                hideSystemBars()
            }
            .setCancelable(true)
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBackOrCloseRequest()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
