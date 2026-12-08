package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.model.ContentScriptRule
import com.example.model.DnrQueryRedirectRule
import com.example.model.InstalledExtension
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Full manual Chrome Extension Host & Registry (MV2/MV3 .zip / .crx) supporting:
 * - Safe unzip into filesDir/extensions/<extId> with canonicalPath validation and storage_local.json preservation
 * - Automatic initial storage seeding from background.defaults or headless chrome.runtime.onInstalled
 * - Virtual HTTPS server at https://ext-assets.local/<extId>/<path> with CORS/CORP & MIME types
 * - Cached document_start script generation enforcing matches, exclude_matches, all_frames, run_at,
 *   CSS injection, lazy-loading (> 24 KB scripts), DNR queryTransform hooks, and chrome.* shims
 */
class ExtensionManager(private val context: Context) {

  private val baseDir = File(context.filesDir, "extensions").apply { mkdirs() }
  private val registryFile = File(baseDir, "registry.json")
  private val mainHandler = Handler(Looper.getMainLooper())

  private val _extensions = MutableStateFlow<List<InstalledExtension>>(emptyList())
  val extensions: StateFlow<List<InstalledExtension>> = _extensions.asStateFlow()

  private val _revision = MutableStateFlow(1L)
  val revision: StateFlow<Long> = _revision.asStateFlow()

  private val localStoreLocks = ConcurrentHashMap<String, Any>()
  private val cachedDocumentStartScripts = ConcurrentHashMap<Pair<Long, Int>, String>()

  var onExtensionLog: ((tabIndex: Int, message: String) -> Unit)? = null

  init {
    loadRegistry()
  }

  fun findExtension(extId: String): InstalledExtension? =
    _extensions.value.firstOrNull { it.id.equals(extId, ignoreCase = true) }

  private fun lockFor(extId: String): Any = localStoreLocks.getOrPut(extId) { Any() }

  private fun loadRegistry() {
    if (!registryFile.exists()) return
    runCatching {
      val arr = JSONArray(registryFile.readText(Charsets.UTF_8))
      val list = mutableListOf<InstalledExtension>()
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val dirPath = obj.optString("directoryPath")
        if (dirPath.isBlank() || !File(dirPath).exists()) continue
        val rootDir = File(dirPath)
        val manifestObj =
          File(rootDir, "manifest.json").takeIf { it.exists() }?.let {
            runCatching { JSONObject(it.readText(Charsets.UTF_8)) }.getOrNull()
          }
        val dnrRules =
          if (obj.has("dnrRedirectRules")) {
            parseDnrRules(obj.optJSONArray("dnrRedirectRules"))
          } else if (manifestObj != null) {
            parseDnrRulesFromManifest(rootDir, manifestObj)
          } else {
            emptyList()
          }
        list.add(
          InstalledExtension(
            id = obj.optString("id"),
            name = obj.optString("name", "Extension"),
            version = obj.optString("version", "1.0.0"),
            description = obj.optString("description", ""),
            enabled = obj.optBoolean("enabled", true),
            directoryPath = dirPath,
            popupPath = obj.optString("popupPath").takeIf { it.isNotBlank() },
            backgroundScripts = jsonToList(obj.optJSONArray("backgroundScripts")),
            contentScripts = parseRules(obj.optJSONArray("contentScripts")),
            iconPath = obj.optString("iconPath").takeIf { it.isNotBlank() },
            optionsPath = obj.optString("optionsPath").takeIf { it.isNotBlank() },
            fileCount = obj.optInt("fileCount", computeDirStats(rootDir).first),
            totalSizeBytes = obj.optLong("totalSizeBytes", computeDirStats(rootDir).second),
            backgroundModule = obj.optBoolean("backgroundModule", false),
            backgroundPage = obj.optString("backgroundPage").takeIf { it.isNotBlank() },
            dnrRedirectRules = dnrRules,
            permissions = jsonToList(obj.optJSONArray("permissions")),
            defaultLocale = obj.optString("defaultLocale").takeIf { it.isNotBlank() },
            backgroundDefaultsJson = obj.optString("backgroundDefaultsJson").takeIf { it.isNotBlank() },
          )
        )
      }
      _extensions.value = list
    }
  }

  private fun saveRegistry(list: List<InstalledExtension>) {
    val arr = JSONArray()
    for (ext in list) {
      arr.put(
        JSONObject().apply {
          put("id", ext.id)
          put("name", ext.name)
          put("version", ext.version)
          put("description", ext.description)
          put("enabled", ext.enabled)
          put("directoryPath", ext.directoryPath)
          put("popupPath", ext.popupPath.orEmpty())
          put("iconPath", ext.iconPath.orEmpty())
          put("optionsPath", ext.optionsPath.orEmpty())
          put("fileCount", ext.fileCount)
          put("totalSizeBytes", ext.totalSizeBytes)
          put("backgroundModule", ext.backgroundModule)
          put("backgroundPage", ext.backgroundPage.orEmpty())
          put("backgroundScripts", JSONArray(ext.backgroundScripts))
          put("permissions", JSONArray(ext.permissions))
          put("defaultLocale", ext.defaultLocale.orEmpty())
          put("backgroundDefaultsJson", ext.backgroundDefaultsJson.orEmpty())
          val csArr = JSONArray()
          for (cs in ext.contentScripts) {
            csArr.put(
              JSONObject().apply {
                put("matches", JSONArray(cs.matches))
                put("excludeMatches", JSONArray(cs.excludeMatches))
                put("jsFiles", JSONArray(cs.jsFiles))
                put("cssFiles", JSONArray(cs.cssFiles))
                put("runAt", cs.runAt)
                put("allFrames", cs.allFrames)
              }
            )
          }
          put("contentScripts", csArr)
          val dnrArr = JSONArray()
          for (dnr in ext.dnrRedirectRules) {
            dnrArr.put(
              JSONObject().apply {
                put("regexFilter", dnr.regexFilter)
                put("resourceTypes", JSONArray(dnr.resourceTypes))
                put("queryParams", JSONObject(dnr.queryParams))
              }
            )
          }
          put("dnrRedirectRules", dnrArr)
        }
      )
    }
    registryFile.writeText(arr.toString(), Charsets.UTF_8)
  }

  private fun bumpRevision() {
    cachedDocumentStartScripts.clear()
    _revision.value = _revision.value + 1L
  }

  suspend fun installFromUri(uri: Uri): Result<InstalledExtension> =
    withContext(Dispatchers.IO) {
      runCatching {
        val rawBytes =
          context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Unable to read selected extension archive")
        installFromBytes(rawBytes).getOrThrow()
      }
    }

  fun installFromBytes(rawBytes: ByteArray): Result<InstalledExtension> = runCatching {
    val zipOffset = findZipOffset(rawBytes)
    val tempExtractDir = File(baseDir, ".tmp_${UUID.randomUUID()}").apply { mkdirs() }

    try {
      ZipInputStream(ByteArrayInputStream(rawBytes, zipOffset, rawBytes.size - zipOffset)).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
          val cleanName = entry.name.replace('\\', '/').trimStart('/')
          if (cleanName.isNotEmpty()) {
            val outFile = File(tempExtractDir, cleanName)
            val canonicalTemp = tempExtractDir.canonicalPath + File.separator
            val canonicalOut = outFile.canonicalPath
            if (!canonicalOut.startsWith(canonicalTemp) && canonicalOut != tempExtractDir.canonicalPath) {
              error("Unsafe path inside extension archive: $cleanName")
            }
            if (entry.isDirectory) {
              outFile.mkdirs()
            } else {
              outFile.parentFile?.mkdirs()
              outFile.outputStream().use { zis.copyTo(it) }
            }
          }
          zis.closeEntry()
          entry = zis.nextEntry
        }
      }

      val manifestFile = findManifestFile(tempExtractDir) ?: error("manifest.json not found in archive")
      val extractedRootDir = manifestFile.parentFile ?: tempExtractDir
      val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))

      val name = manifest.optString("name", "Custom Extension").ifBlank { "Custom Extension" }
      val version = manifest.optString("version", "1.0.0").ifBlank { "1.0.0" }
      val description = manifest.optString("description", "")
      val extId = deriveExtensionId(manifest, name, rawBytes)

      val targetDir = File(baseDir, extId)
      // Preserve existing storage_local.json (and sync/tab storage) on reinstall
      val preservedFiles = mutableMapOf<String, ByteArray>()
      if (targetDir.exists()) {
        targetDir
          .listFiles { f ->
            f.isFile &&
              (f.name == STORAGE_LOCAL_FILE ||
                f.name == STORAGE_SYNC_FILE ||
                (f.name.startsWith("storage_tab_") && f.name.endsWith(".json")))
          }
          ?.forEach { preservedFiles[it.name] = it.readBytes() }
        targetDir.deleteRecursively()
      }
      targetDir.mkdirs()
      copyDirectoryContents(extractedRootDir, targetDir)
      for ((fileName, data) in preservedFiles) {
        File(targetDir, fileName).writeBytes(data)
      }

      val popupPath =
        manifest.optJSONObject("action")?.optString("default_popup")?.takeIf { it.isNotBlank() }
          ?: manifest
            .optJSONObject("browser_action")
            ?.optString("default_popup")
            ?.takeIf { it.isNotBlank() }

      val optionsPath =
        manifest.optJSONObject("options_ui")?.optString("page")?.takeIf { it.isNotBlank() }
          ?: manifest.optString("options_page").takeIf { it.isNotBlank() }

      val iconsObj = manifest.optJSONObject("icons")
      val iconPath =
        if (iconsObj != null) {
          iconsObj
            .keys()
            .asSequence()
            .mapNotNull { key ->
              val path = iconsObj.optString(key)
              if (path.isNotBlank()) (key.toIntOrNull() ?: 0) to path else null
            }
            .maxByOrNull { it.first }
            ?.second
        } else {
          null
        }

      val bgScripts = mutableListOf<String>()
      var bgModule = false
      var bgPage: String? = null
      var bgDefaultsJson: String? = null
      val bgObj = manifest.optJSONObject("background")
      if (bgObj != null) {
        val sw = bgObj.optString("service_worker")
        if (sw.isNotBlank()) bgScripts.add(cleanRelPath(sw))
        bgModule = bgObj.optString("type").equals("module", ignoreCase = true)
        bgPage = bgObj.optString("page").takeIf { it.isNotBlank() }?.let(::cleanRelPath)
        val scriptsArr = bgObj.optJSONArray("scripts")
        if (scriptsArr != null) {
          for (i in 0 until scriptsArr.length()) {
            val s = scriptsArr.optString(i)
            if (s.isNotBlank()) bgScripts.add(cleanRelPath(s))
          }
        }
        val defaultsObj = bgObj.optJSONObject("defaults")
        if (defaultsObj != null && defaultsObj.length() > 0) {
          bgDefaultsJson = defaultsObj.toString()
        }
      } else {
        val bgPageStr = manifest.optString("background_page")
        if (bgPageStr.isNotBlank()) bgPage = cleanRelPath(bgPageStr)
      }

      val rules = mutableListOf<ContentScriptRule>()
      val csArray = manifest.optJSONArray("content_scripts")
      if (csArray != null) {
        for (i in 0 until csArray.length()) {
          val cs = csArray.optJSONObject(i) ?: continue
          rules.add(
            ContentScriptRule(
              matches = jsonToList(cs.optJSONArray("matches")),
              excludeMatches = jsonToList(cs.optJSONArray("exclude_matches")),
              jsFiles = jsonToList(cs.optJSONArray("js")).map(::cleanRelPath).filter { it.isNotBlank() },
              cssFiles = jsonToList(cs.optJSONArray("css")).map(::cleanRelPath).filter { it.isNotBlank() },
              runAt = cs.optString("run_at", "document_idle"),
              allFrames = cs.optBoolean("all_frames", false),
            )
          )
        }
      }

      val permissions =
        (jsonToList(manifest.optJSONArray("permissions")) +
          jsonToList(manifest.optJSONArray("host_permissions"))).distinct()
      val defaultLocale = manifest.optString("default_locale").takeIf { it.isNotBlank() }
      val dnrRules = parseDnrRulesFromManifest(targetDir, manifest)
      val (fileCount, totalSizeBytes) = computeDirStats(targetDir)

      val existingEnabled = _extensions.value.firstOrNull { it.id == extId }?.enabled ?: true
      val installed =
        InstalledExtension(
          id = extId,
          name = name,
          version = version,
          description = description,
          enabled = existingEnabled,
          directoryPath = targetDir.absolutePath,
          popupPath = (popupPath ?: optionsPath)?.let(::cleanRelPath)?.takeIf { it.isNotBlank() },
          backgroundScripts = bgScripts.distinct(),
          contentScripts = rules,
          iconPath = iconPath?.let(::cleanRelPath)?.takeIf { it.isNotBlank() },
          optionsPath = optionsPath?.let(::cleanRelPath)?.takeIf { it.isNotBlank() },
          fileCount = fileCount,
          totalSizeBytes = totalSizeBytes,
          backgroundModule = bgModule,
          backgroundPage = bgPage,
          dnrRedirectRules = dnrRules,
          permissions = permissions,
          defaultLocale = defaultLocale,
          backgroundDefaultsJson = bgDefaultsJson,
        )

      val updated = _extensions.value.filterNot { it.id == extId } + installed
      _extensions.value = updated
      saveRegistry(updated)

      seedInitialStorageIfEmpty(installed, bgDefaultsJson)
      bumpRevision()
      installed
    } finally {
      tempExtractDir.deleteRecursively()
    }
  }

  private fun seedInitialStorageIfEmpty(ext: InstalledExtension, bgDefaultsJson: String?) {
    val localFile = File(ext.directoryPath, STORAGE_LOCAL_FILE)
    val isEmpty =
      !localFile.exists() ||
        runCatching { JSONObject(localFile.readText(Charsets.UTF_8)).length() == 0 }.getOrDefault(true)
    if (!isEmpty) return

    if (!bgDefaultsJson.isNullOrBlank()) {
      storageSet(ext.id, bgDefaultsJson)
      return
    }

    if (ext.backgroundScripts.isNotEmpty() || !ext.backgroundPage.isNullOrBlank()) {
      seedStorageViaHeadlessOnInstalled(ext)
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun seedStorageViaHeadlessOnInstalled(ext: InstalledExtension) {
    mainHandler.post {
      runCatching {
        val seedWv = WebView(context)
        seedWv.settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          allowContentAccess = true
          allowFileAccess = true
          cacheMode = WebSettings.LOAD_NO_CACHE
        }
        seedWv.addJavascriptInterface(
          ExtensionJsBridge(-1, this, onExtensionLog),
          ExtensionJsBridge.JS_BRIDGE_NAME,
        )
        seedWv.webChromeClient =
          object : WebChromeClientWithNoOp() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
          }
        seedWv.webViewClient =
          object : WebViewClient() {
            override fun shouldInterceptRequest(
              view: WebView,
              request: WebResourceRequest,
            ): WebResourceResponse? = interceptRequest(request)

            override fun onPageFinished(view: WebView, url: String?) {
              view.evaluateJavascript(
                "window.__atFireOnInstalled && window.__atFireOnInstalled();",
                null,
              )
              mainHandler.postDelayed(
                {
                  runCatching {
                    seedWv.stopLoading()
                    seedWv.destroy()
                  }
                },
                1600L,
              )
            }
          }

        val shimJs = buildExtensionChromeShimJs(ext, isPopupOrBackground = true)
        val scriptsHtml = StringBuilder()
        if (!ext.backgroundPage.isNullOrBlank()) {
          val bgHtml = readExtensionFile(ext.id, ext.backgroundPage).orEmpty()
          val shimTag = "<script>$shimJs</script>"
          val fireTag =
            "<script>window.addEventListener('load',function(){window.__atFireOnInstalled&&window.__atFireOnInstalled();});</script>"
          val patched = "$shimTag$bgHtml$fireTag"
          seedWv.loadDataWithBaseURL(
            "https://$VIRTUAL_HOST/${ext.id}/${ext.backgroundPage}",
            patched,
            "text/html",
            "UTF-8",
            null,
          )
        } else {
          for (bgPath in ext.backgroundScripts) {
            val typeAttr = if (ext.backgroundModule || bgPath.endsWith(".mjs", true)) " type=\"module\"" else ""
            scriptsHtml.append("<script$typeAttr src=\"https://$VIRTUAL_HOST/${ext.id}/$bgPath\"></script>")
          }
          val html =
            """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <script>$shimJs</script>
            $scriptsHtml
            </head><body></body></html>
            """.trimIndent()
          seedWv.loadDataWithBaseURL(
            "https://$VIRTUAL_HOST/${ext.id}/_seed_on_installed.html",
            html,
            "text/html",
            "UTF-8",
            null,
          )
        }
      }
    }
  }

  private open class WebChromeClientWithNoOp : android.webkit.WebChromeClient()

  fun toggleExtension(extId: String, enabled: Boolean) {
    val updated =
      _extensions.value.map { if (it.id == extId) it.copy(enabled = enabled) else it }
    _extensions.value = updated
    saveRegistry(updated)
    bumpRevision()
  }

  fun toggleExtension(extId: String) {
    val current = findExtension(extId) ?: return
    toggleExtension(extId, !current.enabled)
  }

  fun removeExtension(extId: String) {
    val target = findExtension(extId)
    val updated = _extensions.value.filterNot { it.id == extId }
    _extensions.value = updated
    saveRegistry(updated)
    if (target != null) {
      runCatching { File(target.directoryPath).deleteRecursively() }
    }
    localStoreLocks.remove(extId)
    bumpRevision()
  }

  fun listExtensionFiles(ext: InstalledExtension): List<Pair<String, Long>> {
    val root = File(ext.directoryPath)
    if (!root.exists()) return emptyList()
    val prefix = root.absolutePath.trimEnd(File.separatorChar) + File.separator
    return root
      .walkTopDown()
      .filter { it.isFile && !isInternalStorageFile(it.name) }
      .map { f -> f.absolutePath.removePrefix(prefix).replace('\\', '/') to f.length() }
      .sortedBy { it.first }
      .toList()
  }

  fun readExtensionFile(extId: String, relativePath: String): String? =
    readExtensionBytes(extId, relativePath)?.toString(Charsets.UTF_8)

  fun readExtensionFile(ext: InstalledExtension, relativePath: String): String? =
    readExtensionBytes(ext, relativePath)?.toString(Charsets.UTF_8)

  fun readExtensionBytes(extId: String, relativePath: String): ByteArray? {
    val ext = findExtension(extId) ?: return null
    return readExtensionBytes(ext, relativePath)
  }

  fun readExtensionBytes(ext: InstalledExtension, relativePath: String): ByteArray? {
    val decoded = Uri.decode(relativePath.substringBefore('?').substringBefore('#'))
    val clean = cleanRelPath(decoded)
    if (clean.isBlank()) return null
    val root = File(ext.directoryPath)
    val file = File(root, clean)
    if (!file.exists() || !file.isFile) return null
    val canonicalRoot = root.canonicalPath + File.separator
    if (!file.canonicalPath.startsWith(canonicalRoot)) return null
    return runCatching { file.readBytes() }.getOrNull()
  }

  /**
   * Virtual HTTPS asset server for https://ext-assets.local/<extId>/<path>
   * serving extension JS, CSS, HTML, WASM, ONNX, ORT, TFLite, images, and fonts with CORS/CORP headers.
   */
  fun interceptRequest(request: WebResourceRequest): WebResourceResponse? {
    val uri = request.url ?: return null
    val host = uri.host?.lowercase(Locale.US) ?: return null
    if (host != VIRTUAL_HOST) return null

    val corsHeaders =
      mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
        "Access-Control-Allow-Headers" to "*",
        "Cross-Origin-Resource-Policy" to "cross-origin",
        "Cache-Control" to "no-store",
      )
    if (request.method.equals("OPTIONS", ignoreCase = true)) {
      return WebResourceResponse("text/plain", "utf-8", 204, "No Content", corsHeaders, ByteArrayInputStream(ByteArray(0)))
    }

    val rawPath = uri.path?.trimStart('/').orEmpty()
    val slashIdx = rawPath.indexOf('/')
    if (slashIdx <= 0) return null
    val extId = rawPath.substring(0, slashIdx)
    val relPath = rawPath.substring(slashIdx + 1)
    if (relPath.isBlank()) return null

    val ext = findExtension(extId) ?: return null
    val bytes = readExtensionBytes(ext, relPath) ?: return null
    val mime = guessMimeType(relPath)
    val encoding =
      if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") {
        "UTF-8"
      } else {
        null
      }
    return WebResourceResponse(mime, encoding, 200, "OK", corsHeaders, ByteArrayInputStream(bytes))
  }

  private fun storageFileFor(extId: String, tabIndex: Int? = null): File {
    val extDir = findExtension(extId)?.let { File(it.directoryPath) } ?: File(baseDir, extId)
    extDir.mkdirs()
    val name =
      if (tabIndex != null && tabIndex >= 0) "storage_tab_${tabIndex}.json" else STORAGE_LOCAL_FILE
    return File(extDir, name)
  }

  private fun readStorageObject(extId: String, tabIndex: Int? = null): JSONObject {
    val f = storageFileFor(extId, tabIndex)
    if (!f.exists()) return JSONObject()
    return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
  }

  private fun writeStorageObject(extId: String, obj: JSONObject, tabIndex: Int? = null) {
    storageFileFor(extId, tabIndex).writeText(obj.toString(), Charsets.UTF_8)
  }

  fun storageGet(extId: String, keysJson: String, tabIndex: Int? = null): String {
    synchronized(lockFor(extId)) {
      val store = readStorageObject(extId, tabIndex)
      val out = JSONObject()
      val trimmed = keysJson.trim()
      if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") {
        return store.toString()
      }
      if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return "{}"
        for (i in 0 until arr.length()) {
          val k = arr.optString(i)
          if (k.isNotEmpty() && store.has(k)) {
            out.put(k, store.get(k))
          }
        }
      } else if (trimmed.startsWith("{")) {
        val defaults = runCatching { JSONObject(trimmed) }.getOrNull() ?: return "{}"
        val it = defaults.keys()
        while (it.hasNext()) {
          val k = it.next()
          out.put(k, if (store.has(k)) store.get(k) else defaults.get(k))
        }
      } else {
        val singleKey = trimmed.trim('"')
        if (singleKey.isNotEmpty() && store.has(singleKey)) {
          out.put(singleKey, store.get(singleKey))
        }
      }
      return out.toString()
    }
  }

  fun storageSet(extId: String, objJson: String, tabIndex: Int? = null) {
    val incoming = runCatching { JSONObject(objJson) }.getOrNull() ?: return
    synchronized(lockFor(extId)) {
      val store = readStorageObject(extId, tabIndex)
      val it = incoming.keys()
      while (it.hasNext()) {
        val k = it.next()
        store.put(k, incoming.get(k))
      }
      writeStorageObject(extId, store, tabIndex)
    }
  }

  fun storageRemove(extId: String, keysJson: String, tabIndex: Int? = null) {
    synchronized(lockFor(extId)) {
      val store = readStorageObject(extId, tabIndex)
      val trimmed = keysJson.trim()
      if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull()
        if (arr != null) {
          for (i in 0 until arr.length()) {
            store.remove(arr.optString(i))
          }
        }
      } else {
        val key = trimmed.trim('"')
        if (key.isNotEmpty()) store.remove(key)
      }
      writeStorageObject(extId, store, tabIndex)
    }
  }

  fun storageClear(extId: String, tabIndex: Int? = null) {
    synchronized(lockFor(extId)) {
      writeStorageObject(extId, JSONObject(), tabIndex)
    }
  }

  fun handleRuntimeMessage(extId: String, tabIndex: Int, msgJson: String): String {
    val msg = runCatching { JSONObject(msgJson) }.getOrNull() ?: return JSONObject().put("ok", false).toString()
    val msgType = msg.optString("type", msg.optString("action")).uppercase(Locale.US)
    val tabSpecific = msg.optBoolean("tab_specific", msg.optBoolean("tabSpecific", false))
    val scopedTab = if (tabSpecific && tabIndex >= 0) tabIndex else null

    return when (msgType) {
      "KV_SET" -> {
        val dataObj = msg.optJSONObject("data") ?: msg.optJSONObject("items")
        if (dataObj != null) {
          storageSet(extId, dataObj.toString(), scopedTab)
        } else {
          val k = msg.optString("key")
          if (k.isNotBlank()) {
            val single = JSONObject().put(k, msg.opt("value") ?: JSONObject.NULL)
            storageSet(extId, single.toString(), scopedTab)
          }
        }
        JSONObject().put("ok", true).put("tabSpecific", tabSpecific).toString()
      }
      "KV_GET" -> {
        val key = msg.optString("key")
        val keysArr = msg.optJSONArray("keys")
        val queryJson =
          when {
            keysArr != null -> keysArr.toString()
            key.isNotBlank() -> JSONArray().put(key).toString()
            else -> "null"
          }
        val data = JSONObject(storageGet(extId, queryJson, scopedTab))
        JSONObject().apply {
          put("ok", true)
          put("tabSpecific", tabSpecific)
          put("data", data)
          if (key.isNotBlank()) {
            put("value", if (data.has(key)) data.get(key) else JSONObject.NULL)
          }
        }.toString()
      }
      else -> {
        JSONObject().put("ok", true).put("handled", false).toString()
      }
    }
  }

  /**
   * Builds and caches a document_start script for WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*")).
   * Includes:
   * - DNR queryTransform hooks (HTMLIFrameElement.prototype.src, setAttribute, and sub-frame location rewrite)
   * - Shared window.fetch fallback reading chunks from __AT_EXT_BRIDGE__
   * - Per-extension rule evaluation (matches, exclude_matches, all_frames, run_at)
   * - CSS injection + small inline / large (>24 KB) bridge lazy-loaded script execution
   */
  fun buildDocumentStartScript(tabIndex: Int): String {
    val rev = _revision.value
    return cachedDocumentStartScripts.getOrPut(rev to tabIndex) {
      generateDocumentStartScript(tabIndex)
    }
  }

  private fun generateDocumentStartScript(tabIndex: Int): String {
    val active = _extensions.value.filter { it.enabled }
    if (active.isEmpty()) {
      return "/* MetaAutoPro ExtensionHost rev=${_revision.value} (no active extensions) */"
    }

    val dnrRulesJson = JSONArray()
    for (ext in active) {
      for (dnr in ext.dnrRedirectRules) {
        if (dnr.queryParams.isEmpty()) continue
        dnrRulesJson.put(
          JSONObject().apply {
            put("regexFilter", dnr.regexFilter)
            put("resourceTypes", JSONArray(dnr.resourceTypes))
            put("queryParams", JSONObject(dnr.queryParams))
          }
        )
      }
    }

    val sb = StringBuilder()
    sb.append(
      """
      (function(){
        var B = window.${ExtensionJsBridge.JS_BRIDGE_NAME};
        var TAB_IDX = $tabIndex;
        var DNR_RULES = $dnrRulesJson;

        function rewriteUrlForDnr(rawUrl, resourceType) {
          if (!rawUrl || typeof rawUrl !== 'string') return rawUrl;
          if (rawUrl.indexOf('http://') !== 0 && rawUrl.indexOf('https://') !== 0) return rawUrl;
          var cur = rawUrl;
          for (var i = 0; i < DNR_RULES.length; i++) {
            var r = DNR_RULES[i];
            if (r.resourceTypes && r.resourceTypes.length > 0 && r.resourceTypes.indexOf(resourceType) === -1) continue;
            try {
              var re = new RegExp(r.regexFilter, 'i');
              if (!re.test(cur)) continue;
              var u = new URL(cur);
              var qp = r.queryParams || {};
              var changed = false;
              for (var k in qp) {
                if (Object.prototype.hasOwnProperty.call(qp, k)) {
                  if (u.searchParams.get(k) !== String(qp[k])) {
                    u.searchParams.set(k, String(qp[k]));
                    changed = true;
                  }
                }
              }
              if (changed) cur = u.toString();
            } catch(_) {}
          }
          return cur;
        }

        if (!window.__atExtDnrInstalled && DNR_RULES.length > 0) {
          window.__atExtDnrInstalled = true;
          try {
            if (window !== window.top) {
              var rewrittenSelf = rewriteUrlForDnr(location.href, 'sub_frame');
              if (rewrittenSelf && rewrittenSelf !== location.href) {
                location.replace(rewrittenSelf);
                return;
              }
            }
          } catch(_) {}
          try {
            var srcDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'src');
            if (srcDesc && srcDesc.set) {
              Object.defineProperty(HTMLIFrameElement.prototype, 'src', {
                configurable: true,
                enumerable: srcDesc.enumerable,
                get: srcDesc.get,
                set: function(val) {
                  var next = rewriteUrlForDnr(val, 'sub_frame');
                  return srcDesc.set.call(this, next);
                }
              });
            }
            var origSetAttr = Element.prototype.setAttribute;
            Element.prototype.setAttribute = function(name, value) {
              if (this && this.tagName === 'IFRAME' && String(name).toLowerCase() === 'src') {
                value = rewriteUrlForDnr(value, 'sub_frame');
              }
              return origSetAttr.call(this, name, value);
            };
          } catch(_) {}
        }

        function b64ToBytes(b64) {
          var bin = atob(b64);
          var bytes = new Uint8Array(bin.length);
          for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
          return bytes;
        }

        function readBridgeAssetBytes(extId, relPath) {
          if (!B || typeof B.readAssetMeta !== 'function') return null;
          var meta = JSON.parse(B.readAssetMeta(extId, relPath) || '{}');
          if (!meta.exists) return null;
          var out = new Uint8Array(meta.size || 0);
          var offset = 0;
          var chunkSize = meta.chunkSize || 65536;
          while (offset < (meta.size || 0)) {
            var b64 = B.readAssetChunk(extId, relPath, offset, chunkSize);
            if (!b64) break;
            var chunk = b64ToBytes(b64);
            out.set(chunk, offset);
            offset += chunk.length;
            if (chunk.length === 0) break;
          }
          return { bytes: out, mimeType: meta.mimeType || 'application/octet-stream' };
        }

        if (!window.__atExtFetchPatched && typeof window.fetch === 'function') {
          window.__atExtFetchPatched = true;
          var origFetch = window.fetch.bind(window);
          window.fetch = function(input, init) {
            var urlStr = (typeof input === 'string') ? input : (input && input.url ? String(input.url) : '');
            var prefix = 'https://$VIRTUAL_HOST/';
            if (urlStr.indexOf(prefix) === 0 && B) {
              var rest = urlStr.slice(prefix.length);
              var sIdx = rest.indexOf('/');
              if (sIdx > 0) {
                var eId = rest.slice(0, sIdx);
                var rPath = rest.slice(sIdx + 1).split('?')[0].split('#')[0];
                return origFetch(input, init).catch(function() {
                  var asset = readBridgeAssetBytes(eId, rPath);
                  if (!asset) return new Response('', { status: 404, statusText: 'Not Found' });
                  return new Response(asset.bytes, {
                    status: 200,
                    statusText: 'OK',
                    headers: { 'Content-Type': asset.mimeType }
                  });
                });
              }
            }
            return origFetch(input, init);
          };
        }

        function matchPattern(pattern, url) {
          if (!pattern) return false;
          var p = String(pattern).trim();
          if (p === '<all_urls>' || p === '*') return true;
          var idx = p.indexOf('://');
          if (idx <= 0) return false;
          var scheme = p.slice(0, idx);
          var rest = p.slice(idx + 3);
          var sl = rest.indexOf('/');
          var host = sl >= 0 ? rest.slice(0, sl) : rest;
          var path = sl >= 0 ? rest.slice(sl) : '/*';
          var esc = function(s) { return s.replace(/[.+?^{'$'}()|[\]\\]/g, '\\$&'); };
          var sRe = scheme === '*' ? 'https?' : esc(scheme);
          var hRe = host === '*' ? '[^/]+' : (host.indexOf('*.') === 0 ? '(?:[^/]+\\.)?' + esc(host.slice(2)) : esc(host));
          var pRe = path.split('*').map(esc).join('.*');
          try {
            return new RegExp('^' + sRe + '://' + hRe + pRe + '$', 'i').test(url);
          } catch(_) { return false; }
        }

        function matchesRule(rule, url) {
          var isTop = (window === window.top);
          if (!isTop && !rule.allFrames) return false;
          var inc = false;
          for (var i = 0; i < rule.matches.length; i++) {
            var m = rule.matches[i];
            if (matchPattern(m, url) || (m.indexOf('/recaptcha/api2') !== -1 && matchPattern(m.replace('/recaptcha/api2', '/recaptcha/enterprise'), url))) {
              inc = true;
              break;
            }
          }
          if (!inc) return false;
          for (var j = 0; j < rule.excludeMatches.length; j++) {
            if (matchPattern(rule.excludeMatches[j], url)) return false;
          }
          return true;
        }
      """.trimIndent()
    )

    for (ext in active) {
      if (ext.contentScripts.isEmpty()) continue
      val rulesJson = JSONArray()
      for (rule in ext.contentScripts) {
        rulesJson.put(
          JSONObject().apply {
            put("matches", JSONArray(rule.matches))
            put("excludeMatches", JSONArray(rule.excludeMatches))
            put("runAt", rule.runAt)
            put("allFrames", rule.allFrames)
            val jsEntries = JSONArray()
            for (jsPath in rule.jsFiles) {
              val bytes = readExtensionBytes(ext, jsPath) ?: continue
              val inlineCode = if (bytes.size <= LAZY_SCRIPT_THRESHOLD_BYTES) bytes.toString(Charsets.UTF_8) else ""
              jsEntries.put(
                JSONObject().apply {
                  put("path", jsPath)
                  put("lazy", bytes.size > LAZY_SCRIPT_THRESHOLD_BYTES)
                  put("code", inlineCode)
                }
              )
            }
            put("jsEntries", jsEntries)
            val cssArr = JSONArray()
            for (cssPath in rule.cssFiles) {
              val cssText = readExtensionFile(ext, cssPath) ?: continue
              cssArr.put(
                JSONObject().apply {
                  put("path", cssPath)
                  put("code", cssText)
                }
              )
            }
            put("cssEntries", cssArr)
          }
        )
      }

      sb.append("\n(function(){\n")
      sb.append(buildExtensionChromeShimJs(ext, isPopupOrBackground = false))
      sb.append(
        """
        var RULES = $rulesJson;
        var curUrl = String(location.href || '');
        if (curUrl.indexOf('http://') !== 0 && curUrl.indexOf('https://') !== 0) return;

        function injectCssEntry(cssObj) {
          var id = '__at_ext_css_${ext.id}_' + cssObj.path.replace(/[^a-zA-Z0-9_]/g, '_');
          var apply = function() {
            if (document.getElementById(id)) return true;
            var target = document.head || document.documentElement;
            if (!target) return false;
            var st = document.createElement('style');
            st.id = id;
            st.textContent = cssObj.code;
            target.appendChild(st);
            return true;
          };
          if (!apply()) document.addEventListener('DOMContentLoaded', apply, { once: true });
        }

        function runJsEntry(jsObj) {
          var ranKey = '__atExtRan_${ext.id}_' + jsObj.path;
          if (window[ranKey]) return;
          window[ranKey] = true;
          var code = jsObj.code;
          if (jsObj.lazy && (!code || !code.length) && B) {
            code = B.readTextAsset(${JSONObject.quote(ext.id)}, jsObj.path);
            if ((!code || !code.length) && typeof TextDecoder === 'function') {
              var asset = readBridgeAssetBytes(${JSONObject.quote(ext.id)}, jsObj.path);
              if (asset) code = new TextDecoder().decode(asset.bytes);
            }
          }
          if (!code) return;
          try {
            var fn = new Function('chrome', 'browser', code);
            fn(extChrome, extChrome);
          } catch(e) {
            try {
              if (e && (e.name === 'EvalError' || String(e).indexOf('CSP') !== -1 || String(e).indexOf('unsafe-eval') !== -1)) {
                window.chrome = extChrome;
                window.browser = extChrome;
                var sc = document.createElement('script');
                sc.src = 'https://$VIRTUAL_HOST/${ext.id}/' + jsObj.path;
                (document.head || document.documentElement).appendChild(sc);
              } else if (B) {
                B.logEvent(${JSONObject.quote(ext.id)}, 'error', jsObj.path + ': ' + (e && e.message || e));
              }
            } catch(_) {}
          }
        }

        for (var rIdx = 0; rIdx < RULES.length; rIdx++) {
          var rule = RULES[rIdx];
          if (!matchesRule(rule, curUrl)) continue;
          for (var c = 0; c < rule.cssEntries.length; c++) {
            injectCssEntry(rule.cssEntries[c]);
          }
          (function(capturedRule){
            var execAll = function() {
              for (var k = 0; k < capturedRule.jsEntries.length; k++) {
                runJsEntry(capturedRule.jsEntries[k]);
              }
            };
            if (capturedRule.runAt === 'document_start' || document.readyState !== 'loading') {
              execAll();
            } else {
              document.addEventListener('DOMContentLoaded', execAll, { once: true });
            }
          })(rule);
        }
      })();
      """.trimIndent()
      )
    }

    sb.append("\n})();")
    return sb.toString()
  }

  fun buildPopupDocumentStartScript(ext: InstalledExtension): String {
    return """
      (function(){
        var B = window.${ExtensionJsBridge.JS_BRIDGE_NAME};
        var TAB_IDX = -1;
        ${buildExtensionChromeShimJs(ext, isPopupOrBackground = true)}
        window.chrome = extChrome;
        window.browser = extChrome;
      })();
    """.trimIndent()
  }

  private fun buildExtensionChromeShimJs(
    ext: InstalledExtension,
    isPopupOrBackground: Boolean,
  ): String {
    val manifestJson =
      JSONObject().apply {
        put("manifest_version", 3)
        put("name", ext.name)
        put("version", ext.version)
        put("description", ext.description)
        put("permissions", JSONArray(ext.permissions))
        if (!ext.defaultLocale.isNullOrBlank()) put("default_locale", ext.defaultLocale)
      }
    val i18nMap = loadDefaultMessagesMap(ext)

    return """
      var __extId = ${JSONObject.quote(ext.id)};
      var __manifest = $manifestJson;
      var __i18n = $i18nMap;
      var __msgListeners = [];
      var __installedListeners = [];
      var __storageListeners = [];

      function notifyStorageChanged(changes, area) {
        for (var i = 0; i < __storageListeners.length; i++) {
          try { __storageListeners[i](changes, area); } catch(_) {}
        }
      }

      function makeStorageArea(areaName) {
        return {
          get: function(keys, cb) {
            var q = (keys === undefined || keys === null) ? 'null' : JSON.stringify(keys);
            var raw = B ? B.storageGet(__extId, q) : '{}';
            var parsed = {};
            try { parsed = JSON.parse(raw || '{}'); } catch(_) {}
            if (typeof cb === 'function') { try { cb(parsed); } catch(_) {} }
            return Promise.resolve(parsed);
          },
          set: function(items, cb) {
            var payload = items || {};
            if (B) B.storageSet(__extId, JSON.stringify(payload));
            var changes = {};
            for (var k in payload) {
              if (Object.prototype.hasOwnProperty.call(payload, k)) {
                changes[k] = { newValue: payload[k] };
              }
            }
            notifyStorageChanged(changes, areaName);
            if (typeof cb === 'function') { try { cb(); } catch(_) {} }
            return Promise.resolve();
          },
          remove: function(keys, cb) {
            var q = typeof keys === 'string' ? JSON.stringify([keys]) : JSON.stringify(keys || []);
            if (B) B.storageRemove(__extId, q);
            if (typeof cb === 'function') { try { cb(); } catch(_) {} }
            return Promise.resolve();
          },
          clear: function(cb) {
            if (B) B.storageClear(__extId);
            if (typeof cb === 'function') { try { cb(); } catch(_) {} }
            return Promise.resolve();
          },
          onChanged: {
            addListener: function(fn) { if (typeof fn === 'function') __storageListeners.push(fn); },
            removeListener: function(fn) { __storageListeners = __storageListeners.filter(function(f){ return f !== fn; }); }
          }
        };
      }

      var extChrome = {
        runtime: {
          id: __extId,
          lastError: null,
          getManifest: function() { return __manifest; },
          getURL: function(p) {
            var clean = String(p || '').replace(/^\/+/, '').replace(/^\.\//, '');
            return 'https://$VIRTUAL_HOST/' + __extId + '/' + clean;
          },
          sendMessage: function(msgOrId, optMsg, optCb) {
            var msg = (typeof msgOrId === 'string' && optMsg !== undefined) ? optMsg : msgOrId;
            var cb = (typeof optMsg === 'function') ? optMsg : optCb;
            var res = {};
            try {
              var raw = B ? B.sendRuntimeMessage(__extId, JSON.stringify(msg || {})) : '{}';
              res = JSON.parse(raw || '{}');
            } catch(_) {}
            if (res && res.handled === false && __msgListeners.length > 0) {
              return new Promise(function(resolve) {
                var replied = false;
                var sendReply = function(r) {
                  if (replied) return;
                  replied = true;
                  if (typeof cb === 'function') { try { cb(r); } catch(_) {} }
                  resolve(r);
                };
                for (var i = 0; i < __msgListeners.length; i++) {
                  try {
                    var keepOpen = __msgListeners[i](msg, { id: __extId, tab: { id: TAB_IDX } }, sendReply);
                    if (keepOpen !== true && !replied) sendReply(res);
                  } catch(_) {}
                }
              });
            }
            if (typeof cb === 'function') { try { cb(res); } catch(_) {} }
            return Promise.resolve(res);
          },
          onMessage: {
            addListener: function(fn) { if (typeof fn === 'function') __msgListeners.push(fn); },
            removeListener: function(fn) { __msgListeners = __msgListeners.filter(function(f){ return f !== fn; }); },
            hasListener: function(fn) { return __msgListeners.indexOf(fn) !== -1; }
          },
          onInstalled: {
            addListener: function(fn) { if (typeof fn === 'function') __installedListeners.push(fn); },
            removeListener: function(fn) { __installedListeners = __installedListeners.filter(function(f){ return f !== fn; }); }
          }
        },
        storage: {
          local: makeStorageArea('local'),
          sync: makeStorageArea('sync'),
          onChanged: {
            addListener: function(fn) { if (typeof fn === 'function') __storageListeners.push(fn); },
            removeListener: function(fn) { __storageListeners = __storageListeners.filter(function(f){ return f !== fn; }); }
          }
        },
        permissions: {
          contains: function(perms, cb) {
            if (typeof cb === 'function') cb(true);
            return Promise.resolve(true);
          },
          request: function(perms, cb) {
            if (typeof cb === 'function') cb(true);
            return Promise.resolve(true);
          },
          getAll: function(cb) {
            var all = { permissions: __manifest.permissions || [], origins: ['<all_urls>'] };
            if (typeof cb === 'function') cb(all);
            return Promise.resolve(all);
          },
          remove: function(perms, cb) {
            if (typeof cb === 'function') cb(true);
            return Promise.resolve(true);
          }
        },
        i18n: {
          getUILanguage: function() { return 'en'; },
          getMessage: function(key, subs) {
            var entry = __i18n[key];
            if (!entry) return '';
            var msg = typeof entry === 'string' ? entry : (entry.message || '');
            if (Array.isArray(subs)) {
              for (var i = 0; i < subs.length; i++) {
                msg = msg.replace('$' + (i + 1), String(subs[i]));
              }
            } else if (subs !== undefined && subs !== null) {
              msg = msg.replace('${'$'}1', String(subs));
            }
            return msg;
          }
        }
      };
      ${if (isPopupOrBackground) {
      """
      window.__atFireOnInstalled = function() {
        if (window.__atOnInstalledFired) return;
        window.__atOnInstalledFired = true;
        for (var i = 0; i < __installedListeners.length; i++) {
          try { __installedListeners[i]({ reason: 'install' }); } catch(_) {}
        }
      };
      """.trimIndent()
    } else ""}
    """.trimIndent()
  }

  private fun loadDefaultMessagesMap(ext: InstalledExtension): JSONObject {
    val candidates = listOfNotNull(ext.defaultLocale, "en", "en_US").distinct()
    for (loc in candidates) {
      val raw = readExtensionFile(ext, "_locales/$loc/messages.json") ?: continue
      val parsed = runCatching { JSONObject(raw) }.getOrNull()
      if (parsed != null) return parsed
    }
    return JSONObject()
  }

  companion object {
    const val VIRTUAL_HOST = "ext-assets.local"
    const val LAZY_SCRIPT_THRESHOLD_BYTES = 24 * 1024
    private const val STORAGE_LOCAL_FILE = "storage_local.json"
    private const val STORAGE_SYNC_FILE = "storage_sync.json"

    fun guessMimeType(path: String): String {
      val clean = path.substringBefore('?').substringBefore('#').lowercase(Locale.US)
      return when {
        clean.endsWith(".js") || clean.endsWith(".mjs") -> "application/javascript"
        clean.endsWith(".css") -> "text/css"
        clean.endsWith(".html") || clean.endsWith(".htm") -> "text/html"
        clean.endsWith(".json") -> "application/json"
        clean.endsWith(".wasm") -> "application/wasm"
        clean.endsWith(".onnx") || clean.endsWith(".ort") || clean.endsWith(".tflite") -> "application/octet-stream"
        clean.endsWith(".png") -> "image/png"
        clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
        clean.endsWith(".gif") -> "image/gif"
        clean.endsWith(".svg") -> "image/svg+xml"
        clean.endsWith(".webp") -> "image/webp"
        clean.endsWith(".woff2") -> "font/woff2"
        clean.endsWith(".woff") -> "font/woff"
        clean.endsWith(".ttf") -> "font/ttf"
        clean.endsWith(".txt") -> "text/plain"
        else -> "application/octet-stream"
      }
    }

    fun findZipOffset(bytes: ByteArray): Int {
      require(bytes.size >= 4) { "File too small to be a valid .zip or .crx extension" }
      if (
        bytes[0] == 0x50.toByte() &&
          bytes[1] == 0x4B.toByte() &&
          bytes[2] == 0x03.toByte() &&
          bytes[3] == 0x04.toByte()
      ) {
        return 0
      }

      if (
        bytes[0] == 0x43.toByte() &&
          bytes[1] == 0x72.toByte() &&
          bytes[2] == 0x32.toByte() &&
          bytes[3] == 0x34.toByte() &&
          bytes.size >= 16
      ) {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(4)
        val candidate =
          when (version) {
            3 -> 12 + bb.getInt(8)
            2 -> 16 + bb.getInt(8) + bb.getInt(12)
            else -> -1
          }
        if (
          candidate in 12..(bytes.size - 4) &&
            bytes[candidate] == 0x50.toByte() &&
            bytes[candidate + 1] == 0x4B.toByte() &&
            bytes[candidate + 2] == 0x03.toByte() &&
            bytes[candidate + 3] == 0x04.toByte()
        ) {
          return candidate
        }
      }

      val limit = minOf(bytes.size - 4, 262_144)
      for (i in 0..limit) {
        if (
          bytes[i] == 0x50.toByte() &&
            bytes[i + 1] == 0x4B.toByte() &&
            bytes[i + 2] == 0x03.toByte() &&
            bytes[i + 3] == 0x04.toByte()
        ) {
          return i
        }
      }
      error("Unsupported file format: expected .zip or .crx extension")
    }

    private fun cleanRelPath(path: String): String =
      path.trim().replace('\\', '/').trimStart('/').removePrefix("./")

    private fun isInternalStorageFile(fileName: String): Boolean =
      fileName == STORAGE_LOCAL_FILE ||
        fileName == STORAGE_SYNC_FILE ||
        (fileName.startsWith("storage_tab_") && fileName.endsWith(".json"))

    private fun deriveExtensionId(manifest: JSONObject, name: String, rawBytes: ByteArray): String {
      val key = manifest.optString("key").trim()
      val seed = if (key.isNotEmpty()) key else name.trim().lowercase(Locale.US).ifEmpty { rawBytes.size.toString() }
      val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
      val hex = digest.take(4).joinToString("") { "%02x".format(it) }
      val slug = name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_').take(20)
      return if (slug.isNotEmpty()) "${slug}_$hex" else "ext_$hex"
    }

    private fun copyDirectoryContents(srcDir: File, dstDir: File) {
      srcDir.listFiles()?.forEach { child ->
        val dest = File(dstDir, child.name)
        if (child.isDirectory) {
          dest.mkdirs()
          copyDirectoryContents(child, dest)
        } else {
          child.copyTo(dest, overwrite = true)
        }
      }
    }
  }

  private fun findManifestFile(dir: File): File? {
    val direct = File(dir, "manifest.json")
    if (direct.exists()) return direct
    return dir.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.name == "manifest.json" }
  }

  private fun computeDirStats(dir: File): Pair<Int, Long> {
    if (!dir.exists()) return 0 to 0L
    var count = 0
    var bytes = 0L
    dir.walkTopDown().filter { it.isFile && !isInternalStorageFile(it.name) }.forEach {
      count++
      bytes += it.length()
    }
    return count to bytes
  }

  private fun jsonToList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) {
      val s = arr.optString(i)
      if (s.isNotBlank()) out.add(s)
    }
    return out
  }

  private fun parseRules(arr: JSONArray?): List<ContentScriptRule> {
    if (arr == null) return emptyList()
    val out = mutableListOf<ContentScriptRule>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      out.add(
        ContentScriptRule(
          matches = jsonToList(obj.optJSONArray("matches")),
          excludeMatches = jsonToList(obj.optJSONArray("excludeMatches")),
          jsFiles = jsonToList(obj.optJSONArray("jsFiles")),
          cssFiles = jsonToList(obj.optJSONArray("cssFiles")),
          runAt = obj.optString("runAt", "document_idle"),
          allFrames = obj.optBoolean("allFrames", false),
        )
      )
    }
    return out
  }

  private fun parseDnrRulesFromManifest(rootDir: File, manifest: JSONObject): List<DnrQueryRedirectRule> {
    val dnrObj = manifest.optJSONObject("declarative_net_request") ?: return emptyList()
    val resources = dnrObj.optJSONArray("rule_resources") ?: return emptyList()
    val out = mutableListOf<DnrQueryRedirectRule>()
    val canonicalRoot = rootDir.canonicalPath + File.separator
    for (i in 0 until resources.length()) {
      val resObj = resources.optJSONObject(i) ?: continue
      if (!resObj.optBoolean("enabled", true)) continue
      val relPath = cleanRelPath(resObj.optString("path"))
      if (relPath.isBlank()) continue
      val rulesFile = File(rootDir, relPath)
      if (!rulesFile.exists() || !rulesFile.isFile) continue
      if (!rulesFile.canonicalPath.startsWith(canonicalRoot)) continue
      val rulesArr = runCatching { JSONArray(rulesFile.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
      for (j in 0 until rulesArr.length()) {
        val rule = rulesArr.optJSONObject(j) ?: continue
        val action = rule.optJSONObject("action") ?: continue
        if (!action.optString("type").equals("redirect", ignoreCase = true)) continue
        val paramsArr =
          action.optJSONObject("redirect")
            ?.optJSONObject("transform")
            ?.optJSONObject("queryTransform")
            ?.optJSONArray("addOrReplaceParams")
            ?: continue
        val qParams = LinkedHashMap<String, String>()
        for (k in 0 until paramsArr.length()) {
          val pObj = paramsArr.optJSONObject(k) ?: continue
          val pKey = pObj.optString("key")
          val pVal = pObj.optString("value")
          if (pKey.isNotBlank()) qParams[pKey] = pVal
        }
        if (qParams.isEmpty()) continue
        val cond = rule.optJSONObject("condition") ?: continue
        val regexFilter = cond.optString("regexFilter")
        if (regexFilter.isBlank()) continue
        val resourceTypes = jsonToList(cond.optJSONArray("resourceTypes"))
        out.add(DnrQueryRedirectRule(regexFilter, resourceTypes, qParams))
      }
    }
    return out
  }

  private fun parseDnrRules(arr: JSONArray?): List<DnrQueryRedirectRule> {
    if (arr == null) return emptyList()
    val out = mutableListOf<DnrQueryRedirectRule>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val regexFilter = obj.optString("regexFilter")
      if (regexFilter.isBlank()) continue
      val resourceTypes = jsonToList(obj.optJSONArray("resourceTypes"))
      val qpObj = obj.optJSONObject("queryParams")
      val qParams = LinkedHashMap<String, String>()
      if (qpObj != null) {
        val keys = qpObj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          qParams[k] = qpObj.optString(k)
        }
      }
      if (qParams.isNotEmpty()) {
        out.add(DnrQueryRedirectRule(regexFilter, resourceTypes, qParams))
      }
    }
    return out
  }
}
