package com.pdfsignverify.pdf_sign_verify

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.facebook.ads.AudienceNetworkAds
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.*

/**
 * MainActivity - Bridge between Flutter UI and native Kotlin verification engine.
 * Uses MethodChannel for communication.
 */
class MainActivity : FlutterActivity() {
    private val CHANNEL = "com.pdfsignverify/verification"
    private val UPDATE_CHANNEL = "com.pdfsignverify/update"
    private val REQUEST_CODE_APP_UPDATE = 1001
    private val TAG = "PdfSignVerify"
    private var verifier: PdfSignatureVerifier? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var appUpdateManager: AppUpdateManager
    private var updateChannel: MethodChannel? = null

    private val installStateUpdatedListener = InstallStateUpdatedListener { state ->
        if (state.installStatus() == InstallStatus.DOWNLOADED) {
            Log.d(TAG, "Play Store flexible update downloaded and ready to install")
            runOnUiThread {
                updateChannel?.invokeMethod("onUpdateDownloaded", null)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            AudienceNetworkAds.buildInitSettings(this)
                .withInitListener { result ->
                    Log.d(TAG, "Meta Audience Network initialized: isSuccess=${result.isSuccess}, message=${result.message}")
                }
                .initialize()
        } catch (e: Exception) {
            Log.e(TAG, "Meta Audience Network initialization error", e)
        }

        try {
            appUpdateManager = AppUpdateManagerFactory.create(this)
            appUpdateManager.registerListener(installStateUpdatedListener)
        } catch (e: Exception) {
            Log.e(TAG, "Play AppUpdateManager initialization error", e)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::appUpdateManager.isInitialized) return
        try {
            appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
                if (info.installStatus() == InstallStatus.DOWNLOADED) {
                    updateChannel?.invokeMethod("onUpdateDownloaded", null)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check downloaded update on resume", e)
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        updateChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, UPDATE_CHANNEL)
        updateChannel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "checkForUpdate" -> checkPlayStoreUpdate(result)
                "startUpdate" -> startPlayStoreUpdate(result)
                "completeUpdate" -> {
                    if (::appUpdateManager.isInitialized) {
                        appUpdateManager.completeUpdate()
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "openPlayStore" -> {
                    result.success(openPlayStorePage())
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "verifyPdfSignature" -> {
                    val uriString = call.argument<String>("uri")
                    val password = call.argument<String>("password")
                    if (uriString == null) {
                        result.error("INVALID_ARGUMENT", "URI is required", null)
                        return@setMethodCallHandler
                    }
                    
                    scope.launch {
                        try {
                            if (verifier == null) {
                                verifier = PdfSignatureVerifier(this@MainActivity)
                            }
                            val uri = Uri.parse(uriString)
                            val verificationResult = verifier!!.verifyPdf(uri, password)
                            result.success(verificationResult.toString())
                        } catch (e: Exception) {
                            Log.e(TAG, "Verification failed", e)
                            result.error("VERIFICATION_ERROR", e.message, e.stackTraceToString())
                        }
                    }
                }
                "getAppVersion" -> {
                    try {
                        val pInfo = packageManager.getPackageInfo(packageName, 0)
                        result.success(pInfo.versionName)
                    } catch (e: Exception) {
                        result.success("1.0.9")
                    }
                }
                "savePdfToDownloads" -> {
                    val sourcePath = call.argument<String>("sourcePath")
                    val fileName = call.argument<String>("fileName") ?: "verified_document.pdf"
                    if (sourcePath == null) {
                        result.error("INVALID_ARGUMENT", "sourcePath is required", null)
                        return@setMethodCallHandler
                    }

                    scope.launch(Dispatchers.IO) {
                        try {
                            val srcFile = java.io.File(sourcePath)
                            if (!srcFile.exists()) {
                                withContext(Dispatchers.Main) {
                                    result.error("FILE_NOT_FOUND", "Source file does not exist", null)
                                }
                                return@launch
                            }

                            var cleanName = fileName
                            if (!cleanName.lowercase().endsWith(".pdf")) {
                                cleanName = "$cleanName.pdf"
                            }

                            var savedPathOrUri: String? = null

                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                val contentValues = android.content.ContentValues().apply {
                                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
                                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                                }

                                val resolver = contentResolver
                                val collection = android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                                val itemUri = resolver.insert(collection, contentValues)

                                if (itemUri != null) {
                                    resolver.openOutputStream(itemUri)?.use { out ->
                                        srcFile.inputStream().use { input ->
                                            input.copyTo(out)
                                        }
                                    }

                                    contentValues.clear()
                                    contentValues.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                                    resolver.update(itemUri, contentValues, null, null)
                                    savedPathOrUri = itemUri.toString()
                                }
                            } else {
                                @Suppress("DEPRECATION")
                                val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                                if (!downloadsDir.exists()) {
                                    downloadsDir.mkdirs()
                                }
                                val destFile = java.io.File(downloadsDir, cleanName)
                                srcFile.copyTo(destFile, overwrite = true)
                                android.media.MediaScannerConnection.scanFile(
                                    this@MainActivity,
                                    arrayOf(destFile.absolutePath),
                                    arrayOf("application/pdf"),
                                    null
                                )
                                savedPathOrUri = destFile.absolutePath
                            }

                            withContext(Dispatchers.Main) {
                                if (savedPathOrUri != null) {
                                    result.success(savedPathOrUri)
                                } else {
                                    result.error("SAVE_FAILED", "Could not save to MediaStore", null)
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error saving PDF to public downloads", e)
                            withContext(Dispatchers.Main) {
                                result.error("SAVE_ERROR", e.message, e.stackTraceToString())
                            }
                        }
                    }
                }
                else -> {
                    result.notImplemented()
                }
            }
        }
    }

    private fun checkPlayStoreUpdate(result: MethodChannel.Result) {
        if (!::appUpdateManager.isInitialized) {
            result.success(
                mapOf(
                    "status" to "UNAVAILABLE",
                    "updateAvailable" to false,
                    "updateDownloaded" to false,
                    "message" to "AppUpdateManager not initialized"
                )
            )
            return
        }

        var replied = false
        try {
            appUpdateManager.appUpdateInfo
                .addOnSuccessListener { info ->
                    if (replied) return@addOnSuccessListener
                    replied = true

                    val isDownloaded = info.installStatus() == InstallStatus.DOWNLOADED
                    val isAvailable = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        (info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) ||
                            info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE))

                    val status = when {
                        isDownloaded -> "UPDATE_DOWNLOADED"
                        isAvailable -> "UPDATE_AVAILABLE"
                        info.updateAvailability() == UpdateAvailability.UPDATE_NOT_AVAILABLE -> "UP_TO_DATE"
                        else -> "UNAVAILABLE"
                    }

                    result.success(
                        mapOf(
                            "status" to status,
                            "updateAvailable" to (isAvailable || isDownloaded),
                            "updateDownloaded" to isDownloaded,
                            "availableVersionCode" to if (isAvailable || isDownloaded) info.availableVersionCode() else null,
                            "message" to null
                        )
                    )
                }
                .addOnFailureListener { e ->
                    if (replied) return@addOnFailureListener
                    replied = true
                    Log.w(TAG, "Play Store update check unavailable: ${e.message}")
                    result.success(
                        mapOf(
                            "status" to "UNAVAILABLE",
                            "updateAvailable" to false,
                            "updateDownloaded" to false,
                            "availableVersionCode" to null,
                            "message" to e.message
                        )
                    )
                }
        } catch (e: Exception) {
            if (!replied) {
                replied = true
                result.success(
                    mapOf(
                        "status" to "UNAVAILABLE",
                        "updateAvailable" to false,
                        "updateDownloaded" to false,
                        "availableVersionCode" to null,
                        "message" to e.message
                    )
                )
            }
        }
    }

    private fun startPlayStoreUpdate(result: MethodChannel.Result) {
        if (!::appUpdateManager.isInitialized) {
            result.success("FALLBACK_STORE")
            return
        }

        var replied = false
        try {
            appUpdateManager.appUpdateInfo
                .addOnSuccessListener { info ->
                    if (replied) return@addOnSuccessListener
                    replied = true

                    if (info.installStatus() == InstallStatus.DOWNLOADED) {
                        appUpdateManager.completeUpdate()
                        result.success("COMPLETING")
                        return@addOnSuccessListener
                    }

                    val updateType = when {
                        info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                            info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) -> AppUpdateType.FLEXIBLE
                        info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                            info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) -> AppUpdateType.IMMEDIATE
                        else -> null
                    }

                    if (updateType == null) {
                        result.success("FALLBACK_STORE")
                        return@addOnSuccessListener
                    }

                    try {
                        val started = appUpdateManager.startUpdateFlowForResult(
                            info,
                            this,
                            AppUpdateOptions.defaultOptions(updateType),
                            REQUEST_CODE_APP_UPDATE
                        )
                        result.success(if (started) "STARTED" else "FALLBACK_STORE")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to launch Play Store update flow", e)
                        result.success("FALLBACK_STORE")
                    }
                }
                .addOnFailureListener { e ->
                    if (replied) return@addOnFailureListener
                    replied = true
                    Log.w(TAG, "Failed to fetch update info before starting update: ${e.message}")
                    result.success("FALLBACK_STORE")
                }
        } catch (e: Exception) {
            if (!replied) {
                replied = true
                result.success("FALLBACK_STORE")
            }
        }
    }

    private fun openPlayStorePage(): Boolean {
        return try {
            val marketIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=$packageName")
            ).apply {
                setPackage("com.android.vending")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(marketIntent)
            true
        } catch (_: Exception) {
            try {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(webIntent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Could not open Play Store", e)
                false
            }
        }
    }

    override fun onDestroy() {
        if (::appUpdateManager.isInitialized) {
            try {
                appUpdateManager.unregisterListener(installStateUpdatedListener)
            } catch (_: Exception) {
            }
        }
        scope.cancel()
        super.onDestroy()
    }
}
