package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.engine.ExtensionInjectionHelper
import com.example.engine.ExtensionJsBridge
import com.example.engine.ExtensionManager
import com.example.engine.TabRuntimeBridge
import com.example.model.CountryOption
import com.example.model.VaultAccount
import com.example.storage.ExtensionRepository
import com.example.storage.TotpCodeGenerator
import com.example.storage.VaultRepository
import com.example.storage.VaultXlsxGenerator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MetaAutoProTest {

  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `twenty consecutive automation cycles keep 4 tabs isolated and vault xlsx valid`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val vaultRepo = VaultRepository(context)
    vaultRepo.clearVault()
    vaultRepo.setPassword("MetaPass#2026")
    vaultRepo.setCountry(CountryOption.BD)

    for (cycle in 1..20) {
      val slot = (cycle - 1) % 4
      val slotStateJson =
        JSONObject()
          .apply {
            put("currentStep", "save_credentials")
            put("tempEmail", "cycle${cycle}_slot$slot@tempmail.plus")
            put("taskCount", cycle)
          }
          .toString()
      vaultRepo.storageSet(slot, slotStateJson)

      // Verify other slots do not get overwritten by slot-specific state
      val otherSlot = (slot + 1) % 4
      val ownRead = JSONObject(vaultRepo.storageGet(slot, "[\"tempEmail\",\"accountPassword\",\"selectedCountry\"]"))
      val otherRead = JSONObject(vaultRepo.storageGet(otherSlot, "[\"tempEmail\",\"accountPassword\"]"))
      assertEquals("cycle${cycle}_slot$slot@tempmail.plus", ownRead.getString("tempEmail"))
      assertEquals("MetaPass#2026", ownRead.getString("accountPassword"))
      assertEquals("BD", ownRead.getString("selectedCountry"))
      assertFalse(otherRead.optString("tempEmail") == "cycle${cycle}_slot$slot@tempmail.plus")

      // Save account into shared savedAccounts just like background.js saveCredentials()
      val existingRaw = JSONObject(vaultRepo.storageGet(slot, "[\"savedAccounts\"]"))
      val existingArr = existingRaw.optJSONArray("savedAccounts") ?: JSONArray()
      existingArr.put(
        JSONObject().apply {
          put("phone", "+1555000${cycle.toString().padStart(4, '0')}")
          put("password", "MetaPass#2026")
          put("twoFaKey", "JBSWY3DPEHPK3PXP${(cycle + 64).toChar()}AAA")
          put("initialGmail", "user$cycle@gmail.com")
          put("email", "cycle${cycle}_slot$slot@tempmail.plus")
          put("username", "metauser$cycle")
          put("country", "BD")
          put("createdAt", "2026-12-07T13:00:${cycle.toString().padStart(2, '0')}Z")
        }
      )
      vaultRepo.storageSet(slot, JSONObject().put("savedAccounts", existingArr).toString())

      // Simulate clearing per-tab session keys after save without touching Vault
      vaultRepo.storageRemove(slot, "[\"tempEmail\",\"currentStep\"]")
      assertEquals(cycle, vaultRepo.accounts.value.size)
    }

    // Generate & inspect XLSX output for all 20 accounts
    val xlsxBytes = VaultXlsxGenerator.buildAccountsXlsxBytes(vaultRepo.accounts.value)
    val entryNames = mutableListOf<String>()
    var sheetXml = ""
    ZipInputStream(ByteArrayInputStream(xlsxBytes)).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        entryNames.add(entry.name)
        if (entry.name == "xl/worksheets/sheet1.xml") {
          sheetXml = zis.readBytes().toString(Charsets.UTF_8)
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
    assertTrue(entryNames.contains("[Content_Types].xml"))
    assertTrue(entryNames.contains("xl/workbook.xml"))
    assertTrue(entryNames.contains("xl/worksheets/sheet1.xml"))
    assertTrue(sheetXml.contains("+15550000001"))
    assertTrue(sheetXml.contains("+15550000020"))
    assertTrue(vaultRepo.getShareableXlsxUri().isSuccess)
  }

  @Test
  fun `totp generator produces valid 6 digit codes`() {
    val rfc6238Code = TotpCodeGenerator.generateCode("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", timestampMs = 59_000L)
    assertEquals("287082", rfc6238Code)
    val customCode = TotpCodeGenerator.generateCode("JBSWY3DPEHPK3PXP", timestampMs = 59_000L)
    assertEquals(6, customCode.length)
    assertTrue(customCode.all { it.isDigit() })
    assertEquals("------", TotpCodeGenerator.generateCode("BAD"))
  }

  @Test
  fun `extension repository installs zip and crx3 captcha solver and rejects zip slip`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = ExtensionRepository(context)

    val manifest =
      """
      {
        "manifest_version": 3,
        "name": "Captcha Solver Pro",
        "version": "2.1.0",
        "description": "Auto solves reCAPTCHA and hCaptcha",
        "icons": { "48": "icons/icon48.png", "128": "icons/icon128.png" },
        "action": { "default_popup": "popup.html" },
        "options_ui": { "page": "options.html" },
        "background": { "service_worker": "bg.js" },
        "content_scripts": [
          {
            "matches": ["*://*.google.com/recaptcha/*", "<all_urls>"],
            "js": ["solver.js"],
            "run_at": "document_idle",
            "all_frames": true
          }
        ]
      }
      """.trimIndent()

    val zipBytes =
      buildTestZip(
        mapOf(
          "manifest.json" to manifest.toByteArray(),
          "icons/icon48.png" to byteArrayOf(1, 2, 3, 4),
          "icons/icon128.png" to byteArrayOf(5, 6, 7, 8),
          "popup.html" to "<html><body>Captcha Settings</body></html>".toByteArray(),
          "options.html" to "<html><body>Options</body></html>".toByteArray(),
          "bg.js" to "console.log('bg');".toByteArray(),
          "solver.js" to "console.log('solving captcha');".toByteArray(),
          "model.wasm" to byteArrayOf(0x00, 0x61, 0x73, 0x6D),
        )
      )

    // Wrap in CRX3 header ("Cr24" + version 3 + header_size 8 + 8 dummy header bytes)
    val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
    header.put("Cr24".toByteArray())
    header.putInt(3)
    header.putInt(8)
    header.putLong(0x0102030405060708L)
    val crx3Bytes = header.array() + zipBytes

    val installed = repo.installFromBytes(crx3Bytes).getOrThrow()
    assertEquals("Captcha Solver Pro", installed.name)
    assertEquals("2.1.0", installed.version)
    assertEquals("popup.html", installed.popupPath)
    assertEquals("options.html", installed.optionsPath)
    assertEquals("icons/icon128.png", installed.iconPath)
    assertEquals(8, installed.fileCount)
    assertTrue(installed.totalSizeBytes > 0L)
    assertEquals(8, repo.listExtensionFiles(installed).size)
    assertTrue(installed.enabled)
    assertNotNull(repo.readExtensionFile(installed, "solver.js"))
    assertNotNull(repo.readExtensionBytes(installed, "model.wasm?v=1"))

    // Verify local extension resource server (ext-<id>.local) serves JS/WASM/PNG with CORS
    val helper = com.example.engine.ExtensionInjectionHelper(context, repo)
    val wasmReq =
      object : android.webkit.WebResourceRequest {
        override fun getUrl() = android.net.Uri.parse("https://ext-${installed.id}.local/model.wasm?t=1")
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
      }
    val wasmResp = helper.maybeInterceptExtensionResource(wasmReq)
    assertNotNull(wasmResp)
    assertEquals("application/wasm", wasmResp!!.mimeType)
    assertEquals("*", wasmResp.responseHeaders["Access-Control-Allow-Origin"])

    val iframeMatches =
      repo.matchingRulesForUrl(
        "https://www.google.com/recaptcha/api2/anchor",
        requireAllFrames = true,
      )
    assertTrue(iframeMatches.any { it.first.id == installed.id })

    val enterpriseAnchorMatches =
      repo.matchingRulesForUrl(
        "https://www.google.com/recaptcha/enterprise/anchor?ar=1&k=6Lc",
        requireAllFrames = true,
      )
    val enterpriseBframeMatches =
      repo.matchingRulesForUrl(
        "https://www.google.com/recaptcha/enterprise/bframe?hl=en&v=xyz",
        requireAllFrames = true,
      )
    assertTrue(enterpriseAnchorMatches.any { it.first.id == installed.id })
    assertTrue(enterpriseBframeMatches.any { it.first.id == installed.id })

    // Zip Slip attempt must fail
    val badZip = buildTestZip(mapOf("../escape.js" to "alert(1)".toByteArray()))
    assertTrue(repo.installFromBytes(badZip).isFailure)

    repo.removeExtension(installed.id)

    // Verify MV3 module background parsing
    val moduleManifest =
      """
      {
        "manifest_version": 3,
        "name": "Module Solver",
        "version": "1.0.0",
        "background": { "service_worker": "worker.mjs", "type": "module" }
      }
      """.trimIndent()
    val moduleZip =
      buildTestZip(
        mapOf(
          "manifest.json" to moduleManifest.toByteArray(),
          "worker.mjs" to "export const ready = true;".toByteArray(),
        )
      )
    val modInstalled = repo.installFromBytes(moduleZip).getOrThrow()
    assertTrue(modInstalled.backgroundModule)
    assertEquals(listOf("worker.mjs"), modInstalled.backgroundScripts)
    repo.removeExtension(modInstalled.id)

    // Verify declarative_net_request rules.json queryTransform parsing + CORP header + /payload pass-through
    val dnrManifest =
      """
      {
        "manifest_version": 3,
        "name": "Captcha GoG GOG",
        "version": "1.0.0",
        "declarative_net_request": {
          "rule_resources": [
            { "id": "ruleset_1", "enabled": true, "path": "rules.json" }
          ]
        },
        "content_scripts": [
          {
            "matches": ["*://*.google.com/recaptcha/enterprise/*", "*://*.recaptcha.net/recaptcha/enterprise/*"],
            "js": ["recaptcha.js"],
            "run_at": "document_end",
            "all_frames": true
          },
          {
            "matches": ["<all_urls>"],
            "js": ["recaptcha-visibility.js"],
            "run_at": "document_end",
            "all_frames": true
          }
        ]
      }
      """.trimIndent()
    val rulesJson =
      """
      [
        {
          "id": 1,
          "priority": 1,
          "action": {
            "type": "redirect",
            "redirect": {
              "transform": {
                "queryTransform": {
                  "addOrReplaceParams": [{ "key": "hl", "value": "en-US" }]
                }
              }
            }
          },
          "condition": {
            "regexFilter": "^https://[^\\.]*\\.(google\\.com|recaptcha\\.net)/recaptcha",
            "resourceTypes": ["sub_frame"]
          }
        }
      ]
      """.trimIndent()
    val dnrZip =
      buildTestZip(
        mapOf(
          "manifest.json" to dnrManifest.toByteArray(),
          "rules.json" to rulesJson.toByteArray(),
          "recaptcha.js" to "console.log('solver');".toByteArray(),
          "recaptcha-visibility.js" to "console.log('vis');".toByteArray(),
          "dist/ort-wasm-simd.wasm" to byteArrayOf(0x00, 0x61, 0x73, 0x6D),
        )
      )
    val dnrExt = repo.installFromBytes(dnrZip).getOrThrow()
    assertEquals(1, dnrExt.dnrRedirectRules.size)
    val rewritten =
      repo.rewriteUrlForDnr(
        "https://www.google.com/recaptcha/enterprise/anchor?k=abc&hl=bn&size=normal",
        "sub_frame",
      )
    assertTrue(rewritten.contains("hl=en-US"))
    assertFalse(rewritten.contains("hl=bn"))
    assertEquals(
      "https://auth.meta.com/verify",
      repo.rewriteUrlForDnr("https://auth.meta.com/verify", "sub_frame"),
    )

    val dnrWasmReq =
      object : android.webkit.WebResourceRequest {
        override fun getUrl() = android.net.Uri.parse("https://ext-${dnrExt.id}.local/dist/ort-wasm-simd.wasm")
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
      }
    val dnrWasmResp = helper.maybeInterceptExtensionResource(dnrWasmReq)
    assertNotNull(dnrWasmResp)
    assertEquals("cross-origin", dnrWasmResp!!.responseHeaders["Cross-Origin-Resource-Policy"])

    // Uppercase host matching in WebView must still resolve installed extension files cleanly
    val upperReq =
      object : android.webkit.WebResourceRequest {
        override fun getUrl() = android.net.Uri.parse("https://EXT-${dnrExt.id.uppercase()}.local/recaptcha.js")
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
      }
    assertNotNull(helper.maybeInterceptExtensionResource(upperReq))

    // Image payload, replaceimage, and log GETs inside recaptcha must not be intercepted/double-fetched
    val cm = android.webkit.CookieManager.getInstance()
    for (skipPath in listOf("payload?p=abc&k=xyz", "replaceimage?c=123", "log?k=xyz")) {
      val skipReq =
        object : android.webkit.WebResourceRequest {
          override fun getUrl() = android.net.Uri.parse("https://www.google.com/recaptcha/enterprise/$skipPath")
          override fun isForMainFrame() = false
          override fun isRedirect() = false
          override fun hasGesture() = false
          override fun getMethod() = "GET"
          override fun getRequestHeaders() = emptyMap<String, String>()
        }
      assertEquals(null, helper.maybeInterceptSubframeForExtensions(skipReq, cm, 0))
    }

    repo.removeExtension(dnrExt.id)
  }

  @Test
  fun `four webview tabs initialize with lamur settings per-tab listeners and iframe bridge`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val vaultRepo = VaultRepository(context)
    val extRepo = ExtensionRepository(context)
    val extHelper = ExtensionInjectionHelper(context, extRepo)
    val bridge = TabRuntimeBridge(context, vaultRepo, extHelper)

    try {
      for (slot in 0 until TabRuntimeBridge.TAB_COUNT) {
        bridge.ensureSlotInitialized(slot)
        val wv = bridge.getPageWebViewForTest(slot)
        assertNotNull("Slot $slot WebView should be initialized", wv)
        val settings = wv!!.settings
        assertTrue(settings.javaScriptEnabled)
        assertTrue(settings.domStorageEnabled)
        assertTrue(settings.databaseEnabled)
        assertTrue(settings.javaScriptCanOpenWindowsAutomatically)
        assertTrue(settings.supportMultipleWindows())

        // Per-tab page bridge must return its own slot index
        val pageBridge = extHelper.createPageBridge(slot)
        assertEquals(slot, pageBridge.getSlotIndex())

        // Document-start cross-origin iframe relay script must embed slot + bridge API
        val docStartJs = extHelper.createDocumentStartBridgeScript(slot)
        assertTrue(docStartJs.contains("window.__MetaTabSlot = $slot;"))
        assertTrue(docStartJs.contains("window.__MetaIframeBridge"))
        assertTrue(docStartJs.contains("__metaIframeCmd"))
      }

      // Verify per-tab listeners stay isolated across T1..T4
      val eventsByTab = Array(4) { mutableListOf<String>() }
      for (slot in 0 until 4) {
        extHelper.registerTabListener(
          slot,
          object : ExtensionInjectionHelper.TabExtensionListener {
            override fun onScriptsInjected(url: String, runAt: String, extensionNames: List<String>) {
              eventsByTab[slot].add("$runAt:${extensionNames.joinToString()}")
            }
          },
        )
      }

      val solverManifest =
        """
        {
          "manifest_version": 3,
          "name": "Tab Isolated Solver",
          "version": "1.0.0",
          "background": { "service_worker": "bg.js" },
          "content_scripts": [
            {
              "matches": ["<all_urls>"],
              "js": ["content.js"],
              "run_at": "document_end",
              "all_frames": true
            }
          ]
        }
        """.trimIndent()
      val solverZip =
        buildTestZip(
          mapOf(
            "manifest.json" to solverManifest.toByteArray(),
            "bg.js" to "chrome.runtime.onMessage.addListener(() => true);".toByteArray(),
            "content.js" to "window.__ranSolver = true;".toByteArray(),
            "wasm/core.bin" to byteArrayOf(0x11, 0x22, 0x33, 0x44),
          )
        )
      val ext = extRepo.installFromBytes(solverZip).getOrThrow()

      val slot2Wv = bridge.getPageWebViewForTest(2)!!
      extHelper.injectMatchingScripts(slot2Wv, "https://www.google.com/recaptcha/api2/bframe", "document_end", 2)

      assertEquals(listOf("document_end:Tab Isolated Solver"), eventsByTab[2])
      assertTrue(eventsByTab[0].isEmpty())
      assertTrue(eventsByTab[1].isEmpty())
      assertTrue(eventsByTab[3].isEmpty())

      // Verify per-tab page bridge asset reading & active tab focus tracking
      val pageBridgeTab2 = extHelper.createPageBridge(2)
      assertEquals("ESIzRA==", pageBridgeTab2.readAssetBase64(ext.id, "wasm/core.bin"))

      extHelper.setActiveSlot(2)
      extHelper.updatePageUrl(2, "https://auth.meta.com/challenge")
      val bgBridge = extHelper.UserExtBridge(ext.id)
      val queriedTabs = JSONArray(bgBridge.queryTabs())
      assertEquals(4, queriedTabs.length())
      assertFalse(queriedTabs.getJSONObject(0).getBoolean("active"))
      assertTrue(queriedTabs.getJSONObject(2).getBoolean("active"))
      assertEquals("https://auth.meta.com/challenge", queriedTabs.getJSONObject(2).getString("url"))

      // Verify port message isolation across slots
      bgBridge.postPortMessageToTab(2, "port_abc", "{\"solved\":true}")
      assertEquals("[\"{\\\"solved\\\":true}\"]", pageBridgeTab2.takePortMessages(2, "port_abc"))
      assertEquals("[]", extHelper.createPageBridge(0).takePortMessages(0, "port_abc"))

      extRepo.removeExtension(ext.id)
    } finally {
      bridge.destroyAll()
      extHelper.destroyAll()
    }
  }

  @Test
  fun `extension manager hosts crx2 crx3 zip preserves storage serves virtual assets and bridges tabs`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val vaultRepo = VaultRepository(context)
    val extRepo = ExtensionRepository(context)
    val extHelper = ExtensionInjectionHelper(context, extRepo)
    val extManager = ExtensionManager(context)
    val bridge = TabRuntimeBridge(context, vaultRepo, extHelper, extManager)

    try {
      val initialRev = extManager.revision.value
      val largeSolverScript = "// LARGE_SOLVER_START\n" + "var x = 1;\n".repeat(3000) + "// LARGE_SOLVER_END"
      assertTrue(largeSolverScript.toByteArray().size > ExtensionManager.LAZY_SCRIPT_THRESHOLD_BYTES)

      val manifest =
        """
        {
          "manifest_version": 3,
          "name": "Lemur Captcha Host",
          "version": "3.2.0",
          "description": "Full extension host test",
          "icons": { "128": "icons/logo.png" },
          "action": { "default_popup": "popup/index.html" },
          "background": {
            "service_worker": "bg.js",
            "defaults": { "apiKey": "initial-key", "autoSolve": true }
          },
          "declarative_net_request": {
            "rule_resources": [{ "id": "r1", "enabled": true, "path": "rules.json" }]
          },
          "content_scripts": [
            {
              "matches": ["*://*.google.com/recaptcha/*", "<all_urls>"],
              "exclude_matches": ["*://excluded.example/*"],
              "js": ["small.js", "large_solver.js"],
              "css": ["style.css"],
              "run_at": "document_start",
              "all_frames": true
            }
          ]
        }
        """.trimIndent()

      val dnrRules =
        """
        [
          {
            "id": 1,
            "action": {
              "type": "redirect",
              "redirect": {
                "transform": {
                  "queryTransform": {
                    "addOrReplaceParams": [{ "key": "hl", "value": "en" }]
                  }
                }
              }
            },
            "condition": {
              "regexFilter": "google\\.com/recaptcha",
              "resourceTypes": ["sub_frame"]
            }
          }
        ]
        """.trimIndent()

      val zipBytes =
        buildTestZip(
          mapOf(
            "manifest.json" to manifest.toByteArray(),
            "rules.json" to dnrRules.toByteArray(),
            "icons/logo.png" to byteArrayOf(1, 2, 3, 4),
            "popup/index.html" to "<html><body>Popup UI</body></html>".toByteArray(),
            "bg.js" to "chrome.runtime.onInstalled.addListener(() => {});".toByteArray(),
            "small.js" to "window.__smallLoaded = true;".toByteArray(),
            "large_solver.js" to largeSolverScript.toByteArray(),
            "style.css" to ".solver-badge{color:green;}".toByteArray(),
            "models/captcha.onnx" to byteArrayOf(0x08, 0x09, 0x0A, 0x0B, 0x0C),
            "models/ort-wasm.wasm" to byteArrayOf(0x00, 0x61, 0x73, 0x6D),
          )
        )

      // Test CRX2 header parsing
      val crx2Header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
      crx2Header.put("Cr24".toByteArray())
      crx2Header.putInt(2)
      crx2Header.putInt(4)
      crx2Header.putInt(4)
      crx2Header.putInt(0x01020304)
      crx2Header.putInt(0x05060708)
      val crx2Bytes = crx2Header.array() + zipBytes

      val installed = extManager.installFromBytes(crx2Bytes).getOrThrow()
      assertTrue(installed.directoryPath.contains("/extensions/${installed.id}"))
      assertEquals("popup/index.html", installed.popupPath)
      assertTrue(extManager.revision.value > initialRev)

      // Initial storage seeded from background.defaults into storage_local.json
      val seeded = JSONObject(extManager.storageGet(installed.id, "null"))
      assertEquals("initial-key", seeded.getString("apiKey"))
      assertEquals(true, seeded.getBoolean("autoSolve"))

      // Mutate storage and reinstall with new version -> storage_local.json MUST be preserved
      val bridgeTab0 = ExtensionJsBridge(0, extManager)
      val bridgeTab1 = ExtensionJsBridge(1, extManager)
      bridgeTab0.storageSet(installed.id, "{\"apiKey\":\"user-custom-key\",\"customCount\":42}")
      val updatedManifest = manifest.replace("3.2.0", "3.3.0")
      val updatedZip =
        buildTestZip(
          mapOf(
            "manifest.json" to updatedManifest.toByteArray(),
            "rules.json" to dnrRules.toByteArray(),
            "popup/index.html" to "<html><body>Popup v3.3</body></html>".toByteArray(),
            "bg.js" to "console.log('updated');".toByteArray(),
            "small.js" to "window.__smallLoaded = true;".toByteArray(),
            "large_solver.js" to largeSolverScript.toByteArray(),
            "style.css" to ".solver-badge{color:green;}".toByteArray(),
            "models/captcha.onnx" to byteArrayOf(0x08, 0x09, 0x0A, 0x0B, 0x0C),
            "models/ort-wasm.wasm" to byteArrayOf(0x00, 0x61, 0x73, 0x6D),
          )
        )
      val reinstalled = extManager.installFromBytes(updatedZip).getOrThrow()
      assertEquals(installed.id, reinstalled.id)
      assertEquals("3.3.0", reinstalled.version)
      val preserved = JSONObject(bridgeTab0.storageGet(installed.id, "[\"apiKey\",\"customCount\"]"))
      assertEquals("user-custom-key", preserved.getString("apiKey"))
      assertEquals(42, preserved.getInt("customCount"))

      // Verify KV_SET / KV_GET with tab_specific scoping across tab 0 and tab 1
      bridgeTab0.sendRuntimeMessage(
        installed.id,
        """{"type":"KV_SET","key":"token","value":"tab0_secret","tab_specific":true}""",
      )
      bridgeTab1.sendRuntimeMessage(
        installed.id,
        """{"type":"KV_SET","key":"token","value":"tab1_secret","tab_specific":true}""",
      )
      val tab0Res =
        JSONObject(
          bridgeTab0.sendRuntimeMessage(installed.id, """{"type":"KV_GET","key":"token","tab_specific":true}""")
        )
      val tab1Res =
        JSONObject(
          bridgeTab1.sendRuntimeMessage(installed.id, """{"type":"KV_GET","key":"token","tab_specific":true}""")
        )
      assertEquals("tab0_secret", tab0Res.getString("value"))
      assertEquals("tab1_secret", tab1Res.getString("value"))

      // Verify chunked binary/text reads on __AT_EXT_BRIDGE__
      val meta = JSONObject(bridgeTab0.readAssetMeta(installed.id, "models/captcha.onnx"))
      assertTrue(meta.getBoolean("exists"))
      assertEquals(5, meta.getInt("size"))
      assertEquals("application/octet-stream", meta.getString("mimeType"))
      val chunkB64 = bridgeTab0.readAssetChunk(installed.id, "models/captcha.onnx", 1, 3)
      assertEquals("CQoL", chunkB64)
      assertTrue(bridgeTab0.readTextAsset(installed.id, "large_solver.js").contains("LARGE_SOLVER_END"))

      // Verify virtual server https://ext-assets.local/<extId>/<path> with CORS/CORP & MIME types
      fun mockReq(url: String): android.webkit.WebResourceRequest =
        object : android.webkit.WebResourceRequest {
          override fun getUrl() = android.net.Uri.parse(url)
          override fun isForMainFrame() = false
          override fun isRedirect() = false
          override fun hasGesture() = false
          override fun getMethod() = "GET"
          override fun getRequestHeaders() = emptyMap<String, String>()
        }

      val wasmResp = extManager.interceptRequest(mockReq("https://ext-assets.local/${installed.id}/models/ort-wasm.wasm"))
      assertNotNull(wasmResp)
      assertEquals("application/wasm", wasmResp!!.mimeType)
      assertEquals("*", wasmResp.responseHeaders["Access-Control-Allow-Origin"])
      assertEquals("cross-origin", wasmResp.responseHeaders["Cross-Origin-Resource-Policy"])

      val onnxResp = extManager.interceptRequest(mockReq("https://ext-assets.local/${installed.id}/models/captcha.onnx"))
      assertEquals("application/octet-stream", onnxResp!!.mimeType)

      // Verify document_start script embeds small.js, lazy-loads >24KB large_solver.js, includes DNR + chrome.* shims
      val docScript = extManager.buildDocumentStartScript(0)
      assertTrue(docScript.contains("__smallLoaded"))
      assertFalse(docScript.contains("LARGE_SOLVER_END"))
      assertTrue(docScript.contains("large_solver.js"))
      assertTrue(docScript.contains("HTMLIFrameElement.prototype"))
      assertTrue(docScript.contains("window.__atExtFetchPatched"))

      // Verify toggleExtension & live refreshExtensionScripts across initialized tabs
      bridge.ensureSlotInitialized(0)
      bridge.ensureSlotInitialized(1)
      val revBeforeToggle = extManager.revision.value
      extManager.toggleExtension(installed.id, false)
      assertTrue(extManager.revision.value > revBeforeToggle)
      assertFalse(extManager.buildDocumentStartScript(0).contains("__smallLoaded"))
      bridge.refreshExtensionScripts()

      // Zip Slip rejection
      val traversalZip = buildTestZip(mapOf("../../escape.js" to "bad".toByteArray()))
      assertTrue(extManager.installFromBytes(traversalZip).isFailure)

      extManager.removeExtension(installed.id)
    } finally {
      bridge.destroyAll()
      extHelper.destroyAll()
    }
  }

  @Test
  fun `compose ui displays deep space 2x2 grid controls and extensions manager`() {
    composeRule.onNodeWithTag("app_brand_title").assertIsDisplayed()
    composeRule.onNodeWithTag("ready_status_badge").assertIsDisplayed()
    composeRule.onNodeWithTag("account_password_input").assertIsDisplayed()
    composeRule.onNodeWithTag("country_us").assertIsDisplayed()
    composeRule.onNodeWithTag("country_bd").assertIsDisplayed()
    composeRule.onNodeWithTag("country_ca").assertIsDisplayed()
    composeRule.onNodeWithTag("start_automation_button").assertIsDisplayed()

    for (i in 1..4) {
      composeRule.onNodeWithTag("tab_cell_t$i").assertIsDisplayed()
      composeRule.onNodeWithTag("tab_run_t$i").assertIsDisplayed()
      composeRule.onNodeWithTag("tab_wipe_t$i").assertIsDisplayed()
      composeRule.onNodeWithTag("tab_zoom_t$i").assertIsDisplayed()
    }

    composeRule.onNodeWithTag("account_password_input").performTextInput("StrongPass123")
    composeRule.onNodeWithTag("country_bd").performClick()

    // Navigate to Extensions manager tab and verify new Browser Extensions header & button
    composeRule.onNodeWithTag("nav_extensions").performClick()
    composeRule.onNodeWithText("Browser Extensions").assertIsDisplayed()
    composeRule.onNodeWithTag("extensions_active_badge").assertIsDisplayed()
    composeRule.onNodeWithTag("add_extension_button").assertIsDisplayed()
    composeRule.onNodeWithText("Add Extension (.zip / .crx)").assertIsDisplayed()

    // Navigate to Vault tab
    composeRule.onNodeWithTag("nav_vault").performClick()
    composeRule.onNodeWithTag("download_xlsx_button").assertIsDisplayed()

    // Return to 2x2 Browser Grid
    composeRule.onNodeWithTag("nav_browser").performClick()
    composeRule.onNodeWithTag("tab_cell_t1").assertIsDisplayed()
  }

  private fun buildTestZip(entries: Map<String, ByteArray>): ByteArray {
    val baos = ByteArrayOutputStream()
    ZipOutputStream(baos).use { zos ->
      for ((name, bytes) in entries) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
      }
    }
    return baos.toByteArray()
  }
}
