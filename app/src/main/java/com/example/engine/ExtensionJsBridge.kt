package com.example.engine

import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * Per-tab JavascriptInterface bridge (__AT_EXT_BRIDGE__) exposed to WebViews and iframes
 * for persistent extension storage, runtime KV messaging, chunked asset loading, and logging.
 */
class ExtensionJsBridge(
  private val tabIndex: Int,
  private val extensionManager: ExtensionManager,
  private val onLog: ((Int, String) -> Unit)? = null,
) {
  companion object {
    const val JS_BRIDGE_NAME = "__AT_EXT_BRIDGE__"
    private const val DEFAULT_CHUNK_SIZE = 65_536
  }

  @JavascriptInterface
  fun getTabIndex(): Int = tabIndex

  @JavascriptInterface
  fun storageGet(extId: String, keysJson: String): String =
    extensionManager.storageGet(extId, keysJson)

  @JavascriptInterface
  fun storageSet(extId: String, objJson: String) {
    extensionManager.storageSet(extId, objJson)
  }

  @JavascriptInterface
  fun storageRemove(extId: String, keysJson: String) {
    extensionManager.storageRemove(extId, keysJson)
  }

  @JavascriptInterface
  fun storageClear(extId: String) {
    extensionManager.storageClear(extId)
  }

  @JavascriptInterface
  fun sendRuntimeMessage(extId: String, msgJson: String): String =
    extensionManager.handleRuntimeMessage(extId, tabIndex, msgJson)

  @JavascriptInterface
  fun readTextAsset(extId: String, relPath: String): String =
    extensionManager.readExtensionFile(extId, relPath).orEmpty()

  @JavascriptInterface
  fun readAssetMeta(extId: String, relPath: String): String {
    val bytes = extensionManager.readExtensionBytes(extId, relPath)
    val obj = JSONObject()
    if (bytes == null) {
      obj.put("exists", false)
      obj.put("size", 0)
      obj.put("chunkSize", DEFAULT_CHUNK_SIZE)
      obj.put("chunkCount", 0)
      obj.put("mimeType", "application/octet-stream")
    } else {
      val size = bytes.size
      val chunks = if (size == 0) 0 else (size + DEFAULT_CHUNK_SIZE - 1) / DEFAULT_CHUNK_SIZE
      obj.put("exists", true)
      obj.put("size", size)
      obj.put("chunkSize", DEFAULT_CHUNK_SIZE)
      obj.put("chunkCount", chunks)
      obj.put("mimeType", ExtensionManager.guessMimeType(relPath))
    }
    return obj.toString()
  }

  @JavascriptInterface
  fun readAssetChunk(extId: String, relPath: String, offset: Int, length: Int): String {
    if (offset < 0 || length <= 0) return ""
    val bytes = extensionManager.readExtensionBytes(extId, relPath) ?: return ""
    if (offset >= bytes.size) return ""
    val end = minOf(bytes.size, offset + length)
    return Base64.encodeToString(bytes, offset, end - offset, Base64.NO_WRAP)
  }

  @JavascriptInterface
  fun logEvent(extId: String, level: String, message: String) {
    if (message.isBlank()) return
    val slot = if (tabIndex in 0..3) tabIndex else 0
    val extName = extensionManager.findExtension(extId)?.name ?: extId
    onLog?.invoke(slot, "[Ext:$extName/${level.ifBlank { "info" }}] $message")
  }
}
