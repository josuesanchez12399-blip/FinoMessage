package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.theme.FinoMessageTheme
import com.example.ui.theme.PureBlack
import org.json.JSONObject
import java.io.ByteArrayInputStream

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
    )
    setContent {
      FinoMessageTheme {
        FinoMessageHost()
      }
    }
  }
}

private const val FINO_ORIGIN_HOST = "finomessage.local"
private const val FINO_ENTRY_URL = "https://$FINO_ORIGIN_HOST/index.html"

private class OfflineBridgeJs(
  private val manager: OfflineMeshManager,
  private val activityBridge: ActivityBridgeManager,
  private val onSaveImage: (dataUrl: String, fileName: String) -> Unit,
  private val onOpenUrl: (url: String) -> Unit,
  private val onLaunchPackage: (pkg: String) -> Boolean,
) {
  @JavascriptInterface fun getCapabilities(): String = manager.getCapabilitiesJson()

  @JavascriptInterface fun requestPermissions(scope: String) = manager.requestPermissionsForScope(scope)

  @JavascriptInterface fun startBluetooth(room: String, user: String) = manager.startBluetoothNode(room, user)

  @JavascriptInterface fun scanBluetooth() = manager.scanBluetoothDevices()

  @JavascriptInterface fun connectBluetooth(address: String) = manager.connectBluetoothDevice(address)

  @JavascriptInterface fun makeDiscoverable() = manager.makeBluetoothDiscoverable()

  @JavascriptInterface fun startWifiLan(room: String, user: String) = manager.startWifiLanNode(room, user)

  @JavascriptInterface fun startHotspot() = manager.startLocalHotspot()

  @JavascriptInterface fun stopHotspot() = manager.stopLocalHotspot()

  @JavascriptInterface fun discoverWifiDirect() = manager.discoverWifiDirectPeers()

  @JavascriptInterface fun connectWifiDirect(address: String) = manager.connectWifiDirectPeer(address)

  @JavascriptInterface fun sendFrame(jsonLine: String) = manager.sendFrame(jsonLine)

  @JavascriptInterface fun stopAll() = manager.stopAll()

  @JavascriptInterface
  fun saveImageToGallery(dataUrl: String, fileName: String) = onSaveImage(dataUrl, fileName)

  @JavascriptInterface
  fun openExternalUrl(url: String) {
    onOpenUrl(url)
  }

  @JavascriptInterface
  fun getMediaActivityState(): String = activityBridge.refreshAndGetJson()

  @JavascriptInterface
  fun openLarkPlayer(): Boolean = activityBridge.openLarkPlayer()

  @JavascriptInterface
  fun openNotificationAccessSettings() = activityBridge.openNotificationAccessSettings()

  @JavascriptInterface
  fun getInstalledGames(): String = activityBridge.getInstalledGamesJson()

  @JavascriptInterface
  fun launchPackage(pkg: String): Boolean = onLaunchPackage(pkg)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FinoMessageHost() {
  val context = LocalContext.current
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
  var pendingPermissionRequest by remember { mutableStateOf<PermissionRequest?>(null) }
  var pendingOfflineScope by remember { mutableStateOf<String?>(null) }
  var pendingSaveBytes by remember { mutableStateOf<ByteArray?>(null) }

  fun emitSaveImageResult(ok: Boolean, message: String) {
    val payload =
      JSONObject()
        .put("type", "image_saved")
        .put("ok", ok)
        .put("message", message)
        .toString()
    webViewRef?.post {
      webViewRef?.evaluateJavascript(
        "window.onOfflineBridgeEvent && window.onOfflineBridgeEvent(${JSONObject.quote(payload)})",
        null,
      )
    }
  }

  val saveDocumentLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
      val bytes = pendingSaveBytes
      pendingSaveBytes = null
      if (uri != null && bytes != null) {
        Thread {
          try {
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            emitSaveImageResult(true, "Sticker guardado en el dispositivo")
          } catch (_: Exception) {
            emitSaveImageResult(false, "No se pudo guardar el sticker")
          }
        }.start()
      }
    }

  val pickImageLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      pendingFileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
      pendingFileCallback = null
    }

  val pickAudioLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      pendingFileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
      pendingFileCallback = null
    }

  val discoverableLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ -> }

  val mediaPermissionsLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
      val request = pendingPermissionRequest
      pendingPermissionRequest = null
      if (request != null) {
        val grantedResources =
          request.resources.filter { resource ->
            when (resource) {
              PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                results[Manifest.permission.CAMERA] == true ||
                  ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
              PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                results[Manifest.permission.RECORD_AUDIO] == true ||
                  ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
              else -> false
            }
          }
        if (grantedResources.isNotEmpty()) {
          request.grant(grantedResources.toTypedArray())
        } else {
          request.deny()
        }
      }
    }

  val offlinePermissionsLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
      val scope = pendingOfflineScope ?: "bluetooth"
      pendingOfflineScope = null
      val granted = results.values.any { it }
      val payload =
        JSONObject()
          .put("type", "permissions")
          .put("scope", scope)
          .put("granted", granted)
          .toString()
      webViewRef?.evaluateJavascript(
        "window.onOfflineBridgeEvent && window.onOfflineBridgeEvent(${JSONObject.quote(payload)})",
        null,
      )
    }

  val offlineManager =
    remember {
      OfflineMeshManager(
        context = context,
        onEventToWeb = { obj ->
          val quoted = JSONObject.quote(obj.toString())
          webViewRef?.evaluateJavascript(
            "window.onOfflineBridgeEvent && window.onOfflineBridgeEvent($quoted)",
            null,
          )
        },
        onRequestPermissions = { scope, permissions ->
          pendingOfflineScope = scope
          offlinePermissionsLauncher.launch(permissions)
        },
        onLaunchDiscoverable = { intent ->
          discoverableLauncher.launch(intent)
        },
      )
    }

  val activityBridge =
    remember {
      ActivityBridgeManager(context = context) { obj ->
        val quoted = JSONObject.quote(obj.toString())
        webViewRef?.post {
          webViewRef?.evaluateJavascript(
            "window.onOfflineBridgeEvent && window.onOfflineBridgeEvent($quoted)",
            null,
          )
        }
      }
    }

  BackHandler {
    val wv = webViewRef
    if (wv != null) {
      wv.evaluateJavascript("window.handleAndroidBack && window.handleAndroidBack()") { result ->
        if (result != "true") {
          (context as? Activity)?.finish()
        }
      }
    } else {
      (context as? Activity)?.finish()
    }
  }

  val lifecycleOwner = LocalLifecycleOwner.current

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> {
          webViewRef?.onResume()
          val updated = JSONObject.quote(activityBridge.refreshAndGetJson())
          webViewRef?.evaluateJavascript(
            "window.onOfflineBridgeEvent && window.onOfflineBridgeEvent($updated); window.onAndroidLifecycleResume && window.onAndroidLifecycleResume();",
            null,
          )
        }
        Lifecycle.Event.ON_PAUSE -> {
          webViewRef?.evaluateJavascript(
            "window.onAndroidLifecyclePause && window.onAndroidLifecyclePause();",
            null,
          )
          webViewRef?.onPause()
        }
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
      activityBridge.destroy()
      offlineManager.destroy()
      pendingFileCallback?.onReceiveValue(null)
      pendingFileCallback = null
      pendingPermissionRequest?.deny()
      pendingPermissionRequest = null
      webViewRef?.destroy()
      webViewRef = null
    }
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(PureBlack)
        .windowInsetsPadding(WindowInsets.safeDrawing)
        .imePadding()
  ) {
    AndroidView(
      modifier = Modifier.fillMaxSize().testTag("finomessage_webview"),
      factory = { ctx ->
        WebView(ctx).apply {
          layoutParams =
            ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
          setBackgroundColor(AndroidColor.parseColor("#050505"))

          settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setGeolocationEnabled(false)
          }

          addJavascriptInterface(
            OfflineBridgeJs(
              offlineManager,
              activityBridge,
              onSaveImage = { dataUrl, fileName ->
                try {
                  val base64Part = dataUrl.substringAfter("base64,", "")
                  if (base64Part.isEmpty()) {
                    emitSaveImageResult(false, "Formato de imagen inválido")
                    return@OfflineBridgeJs
                  }
                  val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                  val safeName =
                    if (fileName.isNotBlank()) fileName else "FinoMessage_Sticker_${System.currentTimeMillis()}.png"
                  val mime = if (dataUrl.contains("image/webp")) "image/webp" else "image/png"
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Thread {
                      try {
                        val values =
                          ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                            put(MediaStore.Images.Media.MIME_TYPE, mime)
                            put(
                              MediaStore.Images.Media.RELATIVE_PATH,
                              "${Environment.DIRECTORY_PICTURES}/FinoMessage",
                            )
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                          }
                        val uri =
                          context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("MediaStore insert failed")
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        context.contentResolver.update(uri, values, null, null)
                        emitSaveImageResult(true, "Sticker guardado en Galería (FinoMessage)")
                      } catch (_: Exception) {
                        emitSaveImageResult(false, "No se pudo guardar en Galería")
                      }
                    }.start()
                  } else {
                    pendingSaveBytes = bytes
                    post { saveDocumentLauncher.launch(safeName) }
                  }
                } catch (_: Exception) {
                  emitSaveImageResult(false, "Error al procesar el sticker")
                }
              },
              onOpenUrl = { url ->
                post {
                  try {
                    val uri = Uri.parse(url)
                    if (uri.scheme == "https" || uri.scheme == "http") {
                      ctx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                  } catch (_: Exception) {}
                }
              },
              onLaunchPackage = { pkg ->
                try {
                  val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
                  if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launch)
                    true
                  } else {
                    false
                  }
                } catch (_: Exception) {
                  false
                }
              },
            ),
            "AndroidOffline",
          )

          webViewClient =
            object : WebViewClient() {
              override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
              ): Boolean {
                val uri = request?.url ?: return false
                if (uri.host == FINO_ORIGIN_HOST) return false
                if (uri.scheme == "https" || uri.scheme == "http") {
                  try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                  } catch (_: Exception) {}
                  return true
                }
                return false
              }
              override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
              ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.scheme == "https" && uri.host == FINO_ORIGIN_HOST) {
                  val headers = mapOf("Access-Control-Allow-Origin" to "*")
                  return try {
                    when (uri.path) {
                      "/index.html", "/" ->
                        WebResourceResponse(
                          "text/html",
                          "UTF-8",
                          200,
                          "OK",
                          headers,
                          ctx.assets.open("finomessage.html"),
                        )
                      "/pou_idle.png" ->
                        WebResourceResponse(
                          "image/png",
                          null,
                          200,
                          "OK",
                          headers,
                          ctx.assets.open("pou_idle.png"),
                        )
                      "/pou_talk.png" ->
                        WebResourceResponse(
                          "image/png",
                          null,
                          200,
                          "OK",
                          headers,
                          ctx.assets.open("pou_talk.png"),
                        )
                      else ->
                        WebResourceResponse(
                          "text/plain",
                          "UTF-8",
                          404,
                          "Not Found",
                          headers,
                          ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                  } catch (_: Exception) {
                    WebResourceResponse(
                      "text/plain",
                      "UTF-8",
                      500,
                      "Error",
                      headers,
                      ByteArrayInputStream(ByteArray(0)),
                    )
                  }
                }
                return null
              }
            }

          webChromeClient =
            object : WebChromeClient() {
              override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
              ): Boolean {
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                val accept = fileChooserParams?.acceptTypes?.joinToString(",")?.lowercase().orEmpty()
                if (accept.contains("audio")) {
                  pickAudioLauncher.launch(arrayOf("audio/*"))
                  return true
                }
                val mediaType =
                  when {
                    accept.contains("video") && accept.contains("image") ->
                      ActivityResultContracts.PickVisualMedia.ImageAndVideo
                    accept.contains("video") ->
                      ActivityResultContracts.PickVisualMedia.VideoOnly
                    else -> ActivityResultContracts.PickVisualMedia.ImageOnly
                  }
                pickImageLauncher.launch(PickVisualMediaRequest(mediaType))
                return true
              }

              override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                post {
                  val needed = mutableListOf<String>()
                  for (res in request.resources) {
                    when (res) {
                      PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                        if (
                          ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                          needed.add(Manifest.permission.CAMERA)
                        }
                      }
                      PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                        if (
                          ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                          needed.add(Manifest.permission.RECORD_AUDIO)
                        }
                      }
                    }
                  }
                  if (needed.isEmpty()) {
                    request.grant(request.resources)
                  } else {
                    pendingPermissionRequest?.deny()
                    pendingPermissionRequest = request
                    mediaPermissionsLauncher.launch(needed.toTypedArray())
                  }
                }
              }
            }

          loadUrl(FINO_ENTRY_URL)
          webViewRef = this
        }
      },
    )
  }
}
