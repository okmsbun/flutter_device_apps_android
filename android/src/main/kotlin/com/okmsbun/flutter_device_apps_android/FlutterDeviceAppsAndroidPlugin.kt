package com.okmsbun.flutter_device_apps_android

import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.NonNull
import androidx.annotation.RequiresApi
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

open class FlutterDeviceAppsAndroidPlugin : FlutterPlugin, MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

  private lateinit var methodChannel: MethodChannel
  private lateinit var eventChannel: EventChannel
  protected lateinit var appContext: Context
  protected lateinit var pm: PackageManager

  private val mainHandler = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private var receiverRegistered = false
  private var eventSink: EventChannel.EventSink? = null

  // Archived apps and apps removed with their data kept come back through an update sequence.
  private val removedPackages = mutableSetOf<String>()
  private val receiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      val pkg = intent?.data?.schemeSpecificPart ?: return
      // Android reports an update as REMOVED, ADDED, and REPLACED. Only REPLACED is forwarded.
      // Archiving also sets EXTRA_REPLACING on REMOVED, but no ADDED or REPLACED follows it.
      val isUpdateStep = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false) &&
        !intent.getBooleanExtra(Intent.EXTRA_ARCHIVAL, false)
      val type = when (intent.action) {
        Intent.ACTION_PACKAGE_ADDED -> {
          if (isUpdateStep) return
          removedPackages.remove(pkg)
          "installed"
        }
        Intent.ACTION_PACKAGE_REMOVED -> {
          if (isUpdateStep) return
          removedPackages.add(pkg)
          "removed"
        }
        Intent.ACTION_PACKAGE_REPLACED -> if (removedPackages.remove(pkg)) "installed" else "updated"
        Intent.ACTION_PACKAGE_CHANGED -> {
          // The system applies theme overlays after installs and theme changes.
          if (intent.getStringExtra(EXTRA_REASON) == REASON_OVERLAY_CHANGED) return
          "updated"
        }
        else -> return
      }
      val map = mapOf(
        "packageName" to pkg,
        "type" to type,
        "isReplacing" to (type == "updated" && intent.action == Intent.ACTION_PACKAGE_REPLACED)
      )
      mainHandler.post { eventSink?.success(map) }
    }
  }

  override fun onAttachedToEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
    appContext = binding.applicationContext
    pm = appContext.packageManager
    methodChannel = MethodChannel(binding.binaryMessenger, "flutter_device_apps/methods")
    methodChannel.setMethodCallHandler(this)
    eventChannel = EventChannel(binding.binaryMessenger, "flutter_device_apps/app_changes")
    eventChannel.setStreamHandler(this)
  }

  override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
    methodChannel.setMethodCallHandler(null)
    eventChannel.setStreamHandler(null)
    unregisterReceiverIfNeeded()
    scope.cancel()
  }

  // ---- MethodChannel ----
  override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
    when (call.method) {
      "listApps" -> {
        val includeSystem = call.argument<Boolean>("includeSystem") ?: false
        val onlyLaunchable = call.argument<Boolean>("onlyLaunchable") ?: true
        val includeIcons = call.argument<Boolean>("includeIcons") ?: false
        val unmaskedIcons = call.argument<Boolean>("unmaskedIcons") ?: false
        val packageNamePrefix = call.argument<String>("packageNamePrefix")
        val packageNameContains = call.argument<String>("packageNameContains")
        scope.launch {
          try {
            val apps = listAppsInternal(includeSystem, onlyLaunchable, includeIcons, unmaskedIcons, packageNamePrefix, packageNameContains)
            mainHandler.post { result.success(apps) }
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_LIST", e.message, null) }
          }
        }
      }
      "getApp" -> {
        val pkg = call.argument<String>("packageName")
        val includeIcon = call.argument<Boolean>("includeIcon") ?: false
        val unmaskedIcon = call.argument<Boolean>("unmaskedIcon") ?: false
        if (pkg == null) return result.error("ARG", "packageName required", null)
        scope.launch {
          try {
            val m = getAppMap(pkg, includeIcon, unmaskedIcon)
            mainHandler.post { result.success(m) }
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_GET", e.message, null) }
          }
        }
      }
      "getApps" -> {
        val packageNames = (call.arguments as? Map<*, *>)?.get("packageNames") as? List<*>
        if (packageNames == null || packageNames.any { it !is String }) {
          return result.error("ARG", "packageNames must be a list of strings", null)
        }
        val includeIcons = call.argument<Boolean>("includeIcons") ?: false
        val unmaskedIcons = call.argument<Boolean>("unmaskedIcons") ?: false
        scope.launch {
          try {
            val apps = packageNames.asSequence()
              .filterIsInstance<String>()
              .filter { it.isNotBlank() }
              .distinct()
              .mapNotNull { getAppMap(it, includeIcons, unmaskedIcons) }
              .toList()
            mainHandler.post { result.success(apps) }
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_GET_APPS", e.message, null) }
          }
        }
      }
      "detectAppFrameworks", "detectAppTechnologies" -> {
        val pkg = (call.arguments as? Map<*, *>)?.get("packageName") as? String
        if (pkg.isNullOrBlank()) return result.error("ARG", "packageName required", null)
        scope.launch {
          try {
            val app = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
              @Suppress("DEPRECATION")
              pm.getApplicationInfo(pkg, 0)
            }
            val basePath = app.sourceDir
            if (basePath.isNullOrBlank()) throw IOException("Base APK path is unavailable")
            val apkPaths = listOf(basePath) + app.splitSourceDirs.orEmpty()
            val technologies = if (call.method == "detectAppTechnologies") {
              AppFrameworkDetector.detectTechnologies(apkPaths)
            } else {
              AppFrameworkDetector.detect(apkPaths)
            }
            mainHandler.post { result.success(technologies) }
          } catch (_: PackageManager.NameNotFoundException) {
            mainHandler.post { result.error("APP_NOT_FOUND", "Package not found or not visible", null) }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_FRAMEWORK_SCAN", e.message, null) }
          }
        }
      }
      "getAppIcon" -> {
        val pkg = call.argument<String>("packageName")
        val unmasked = call.argument<Boolean>("unmasked") ?: false
        if (pkg.isNullOrBlank()) return result.error("ARG", "packageName required", null)
        scope.launch {
          try {
            val bytes = drawableToBytes(pm.getApplicationIcon(pkg), unmasked)
            mainHandler.post { result.success(bytes) }
          } catch (_: PackageManager.NameNotFoundException) {
            mainHandler.post { result.success(null) }
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_ICON", e.message, null) }
          }
        }
      }
      "isAppInstalled", "isSystemApp", "isAppEnabled" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg.isNullOrBlank()) return result.error("ARG", "packageName required", null)
        try {
          val aInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
          } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
          }
          result.success(
            when (call.method) {
              "isAppInstalled" -> true
              "isSystemApp" -> (aInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
              else -> aInfo.enabled
            }
          )
        } catch (_: PackageManager.NameNotFoundException) {
          result.success(if (call.method == "isAppInstalled") false else null)
        } catch (e: Exception) {
          result.error("ERR_QUERY", e.message, null)
        }
      }
      "isAppLaunchable" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg.isNullOrBlank()) return result.error("ARG", "packageName required", null)
        try {
          result.success(pm.getLaunchIntentForPackage(pkg) != null)
        } catch (e: Exception) {
          result.error("ERR_QUERY", e.message, null)
        }
      }
      "getRequestedPermissions" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg == null) {
          result.error("ARG", "packageName required", null)
          return
        }
        scope.launch {
          try {
            val pInfo: PackageInfo = try {
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                  pkg,
                  PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                )
              } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
              }
            } catch (_: Exception) {
              mainHandler.post { result.success(null) }
              return@launch
            }
            val requested = pInfo.requestedPermissions?.toList()
            mainHandler.post { result.success(requested) }
          } catch (e: Exception) {
            mainHandler.post { result.error("ERR_PERMS", e.message, null) }
          }
        }
      }
      "openApp" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg == null) return result.error("ARG", "packageName required", null)
        try {
          val intent = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          if (intent != null) {
            appContext.startActivity(intent)
            result.success(true)
          } else {
            result.success(false)
          }
        } catch (e: Exception) {
          result.error("ERR_OPEN", e.message, null)
        }
      }
      "startAppChangeStream" -> {
        registerReceiverIfNeeded()
        result.success(null)
      }
      "stopAppChangeStream" -> {
        unregisterReceiverIfNeeded()
        result.success(null)
      }
      "openAppSettings" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg == null) {
          result.error("ARG", "packageName required", null)
          return
        }
        try {
          val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.fromParts("package", pkg, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          appContext.startActivity(intent)
          result.success(true)
        } catch (e: Exception) {
          try {
            val fallback = Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS).apply {
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(fallback)
            result.success(true)
          } catch (e2: Exception) {
            result.error("ERR_OPEN_SETTINGS", e2.message, null)
          }
        }
      }
      "uninstallApp" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg == null) {
          result.error("ARG", "packageName required", null)
          return
        }
        try {
          val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE).apply {
            data = android.net.Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          appContext.startActivity(intent)
          result.success(true)
        } catch (e: Exception) {
          try {
            val alt = Intent(Intent.ACTION_DELETE).apply {
              data = android.net.Uri.parse("package:$pkg")
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(alt)
            result.success(true)
          } catch (e2: Exception) {
            result.error("ERR_UNINSTALL", e2.message, null)
          }
        }
      }
      "getInstallSourceInfo" -> {
        val pkg = call.argument<String>("packageName")
        if (pkg.isNullOrBlank()) return result.error("ARG", "packageName required", null)
        try {
          val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = pm.getInstallSourceInfo(pkg)
            mapOf(
              "installingPackageName" to info.installingPackageName,
              "initiatingPackageName" to info.initiatingPackageName,
              "originatingPackageName" to info.originatingPackageName,
              "packageSource" to if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                info.packageSource
              } else null,
              "updateOwnerPackageName" to if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                info.updateOwnerPackageName
              } else null
            )
          } else {
            try {
              @Suppress("DEPRECATION")
              val installer = pm.getInstallerPackageName(pkg)
              mapOf("installingPackageName" to installer)
            } catch (_: IllegalArgumentException) {
              null
            }
          }
          result.success(source)
        } catch (_: PackageManager.NameNotFoundException) {
          result.success(null)
        } catch (e: Exception) {
          result.error("ERR_INSTALL_SOURCE", e.message, null)
        }
      }
      else -> result.notImplemented()
    }
  }

  // ---- EventChannel ----
  override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
    eventSink = events
    registerReceiverIfNeeded()
  }

  override fun onCancel(arguments: Any?) {
    eventSink = null
    unregisterReceiverIfNeeded()
  }

  private fun registerReceiverIfNeeded() {
    if (receiverRegistered) return
    val f = IntentFilter().apply {
      addAction(Intent.ACTION_PACKAGE_ADDED)
      addAction(Intent.ACTION_PACKAGE_REMOVED)
      addAction(Intent.ACTION_PACKAGE_CHANGED)
      addAction(Intent.ACTION_PACKAGE_REPLACED)
      addDataScheme("package")
    }
    appContext.registerReceiver(receiver, f)
    receiverRegistered = true
  }

  private fun unregisterReceiverIfNeeded() {
    if (!receiverRegistered) return
    try { appContext.unregisterReceiver(receiver) } catch (_: Exception) {}
    receiverRegistered = false
    removedPackages.clear()
  }

  // ---- Helpers ----
  private fun listAppsInternal(
    includeSystem: Boolean,
    onlyLaunchable: Boolean,
    includeIcons: Boolean,
    unmaskedIcons: Boolean,
    packageNamePrefix: String?,
    packageNameContains: String?
  ): List<Map<String, Any?>> {
    val packageNames: Set<String> = if (onlyLaunchable) {
      val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
      pm.queryIntentActivities(intent, 0).map { it.activityInfo.packageName }.toSet()
    } else {
      pm.getInstalledApplications(0).map { it.packageName }.toSet()
    }
    return packageNames.mapNotNull { pkg ->
      if (!packageNamePrefix.isNullOrEmpty() && !pkg.startsWith(packageNamePrefix)) return@mapNotNull null
      if (!packageNameContains.isNullOrEmpty() && !pkg.contains(packageNameContains)) return@mapNotNull null
      try {
        getAppMap(pkg, includeIcons, unmaskedIcons, includeSystem)
      } catch (_: Exception) { null }
    }
  }

  private fun getAppMap(
    packageName: String,
    includeIcon: Boolean,
    unmaskedIcon: Boolean = false,
    includeSystem: Boolean = true
  ): Map<String, Any?>? {
    val pInfo: PackageInfo = try {
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(
          packageName,
          PackageManager.PackageInfoFlags.of(0)
        )
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(packageName, 0)
      }
    } catch (_: Exception) {
      return null
    }
  
    val aInfo: ApplicationInfo = pInfo.applicationInfo ?: return null

    val isSystem = (aInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    // Skip filtered system apps before loading their labels, sizes, and icons.
    if (!includeSystem && isSystem) return null

    val category: Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) aInfo.category else null

    val isOnExternalStorage = (aInfo.flags and ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0
    val apkPaths = mutableListOf<String>().apply {
      aInfo.sourceDir?.let { add(it) }
      aInfo.splitSourceDirs?.forEach { splitPath ->
        if (splitPath != null) add(splitPath)
      }
    }
    val apkSizeBytes: Long? = if (apkPaths.isEmpty()) {
      null
    } else {
      apkPaths.asSequence().map { path ->
        runCatching {
          val file = File(path)
          if (file.exists()) file.length() else 0L
        }.getOrDefault(0L)
      }.sum()
    }
    val label = try {
      pm.getApplicationLabel(aInfo).toString()
    } catch (_: Exception) {
      packageName
    }
  
    val iconBytes: ByteArray? = if (includeIcon) {
      try {
        val drawable = pm.getApplicationIcon(aInfo)
        drawableToBytes(drawable, unmaskedIcon)
      } catch (_: Exception) {
        null
      }
    } else null
  
    val versionCode: Long = try {
      val m = pInfo.javaClass.getMethod("getLongVersionCode")
      (m.invoke(pInfo) as Long)
    } catch (_: Exception) {
      @Suppress("DEPRECATION")
      pInfo.versionCode.toLong()
    }
  
    return mapOf(
      "packageName" to packageName,
      "appName" to label,
      "versionName" to pInfo.versionName,
      "versionCode" to versionCode,
      "uid" to aInfo.uid,
      "apkPath" to aInfo.sourceDir,
      "apkSizeBytes" to apkSizeBytes,
      "dataPath" to aInfo.dataDir,
      "isOnExternalStorage" to isOnExternalStorage,
      "firstInstallTime" to pInfo.firstInstallTime,
      "lastUpdateTime"  to pInfo.lastUpdateTime,
      "isSystem" to isSystem,
      "iconBytes" to iconBytes,
      "category" to category,
      "targetSdkVersion" to aInfo.targetSdkVersion,
      "minSdkVersion" to aInfo.minSdkVersion,
      "enabled" to aInfo.enabled,
      "processName" to aInfo.processName,
      "installLocation" to pInfo.installLocation
    )
  }
  

  private fun drawableToBytes(drawable: Drawable, unmasked: Boolean = false): ByteArray {
    val bmp = when {
      unmasked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable ->
        renderUnmasked(drawable)
      drawable is BitmapDrawable -> drawable.bitmap
      else -> {
        val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 96
        val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 96
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        drawable.setBounds(0, 0, c.width, c.height)
        drawable.draw(c)
        b
      }
    }
    val baos = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
    return baos.toByteArray()
  }

  // Draws the layers without the launcher mask. They extend 25% past the drawable bounds,
  // so the bitmap keeps the full square that the mask would cut.
  @RequiresApi(Build.VERSION_CODES.O)
  private fun renderUnmasked(drawable: AdaptiveIconDrawable): Bitmap {
    val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 96
    val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 96
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val dx = w / 4
    val dy = h / 4
    listOfNotNull(drawable.background, drawable.foreground).forEach { layer ->
      layer.setBounds(-dx, -dy, w + dx, h + dy)
      layer.draw(c)
    }
    return b
  }

  private companion object {
    // Not part of the public SDK. Versions that omit the extra keep forwarding these changes.
    const val EXTRA_REASON = "android.intent.extra.REASON"
    const val REASON_OVERLAY_CHANGED = "android.intent.action.OVERLAY_CHANGED"
  }
}
