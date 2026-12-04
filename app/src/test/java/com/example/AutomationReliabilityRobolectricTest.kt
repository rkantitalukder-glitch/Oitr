package com.example

import android.content.Context
import android.os.Looper
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.example.auth.AuthenticatedUser
import com.example.automation.AutomationFlowState
import com.example.automation.BrowserProfileCatalog
import com.example.automation.DeviceProfileCatalog
import com.example.automation.MailProxyPool
import com.example.automation.TabThreadPool
import com.example.automation.TempMailClient
import com.example.automation.ViewportConfig
import com.example.automation.WebViewLifecycleManager
import com.example.automation.WebViewHealthState
import com.example.automation.WebViewStateDetector
import com.example.data.CloudActivationResult
import com.example.data.CloudLicenseState
import com.example.data.LicenseRepository
import com.example.data.LocalAccountStore
import com.example.data.TelegramConfigRepository
import com.example.extensions.ExtensionManager
import com.example.license.LicenseDuration
import com.example.model.Country2Fa
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutomationReliabilityRobolectricTest {

    private class FakeLicenseRepository : LicenseRepository(db = null) {
        val statusFlow = MutableSharedFlow<CloudLicenseState>(replay = 1)
        var nextActivationResult: CloudActivationResult = CloudActivationResult.CloudUnavailable("offline")

        override fun observeLicenseStatus(
            keyCode: String,
            deviceId: String,
            uid: String
        ): Flow<CloudLicenseState> = statusFlow

        override suspend fun activateCloudLicense(
            normalizedKey: String,
            deviceId: String,
            uid: String,
            email: String,
            duration: LicenseDuration,
            nowMs: Long
        ): CloudActivationResult = nextActivationResult
    }

    @Test
    fun `realtime admin delete and revoke immediately stop running tabs and clear license`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fakeRepo = FakeLicenseRepository()
        val adminUser = AuthenticatedUser(
            uid = "admin-rt-001",
            email = "rkantitalukder@gmail.com",
            emailVerified = true,
            displayName = "Admin RT"
        )
        val vm = MainViewModel(
            deviceId = "DEV-RT-DELETE",
            telegramConfigRepository = TelegramConfigRepository(context),
            localAccountStore = LocalAccountStore(context),
            extensionManager = ExtensionManager.getInstance(context),
            currentUser = adminUser,
            licenseRepository = fakeRepo
        )
        val webViews = List(4) { WebView(context) }
        try {
            webViews.forEachIndexed { idx, wv ->
                WebViewLifecycleManager.configureWebView(wv, blockHeavyMedia = false, useHardwareLayer = true)
                vm.attachWebView(idx, wv)
            }

            val key = vm.generateLicenseKey(LicenseDuration.DAYS_7)
            assertTrue(vm.activateLicenseKey(key))
            assertTrue(vm.currentLicenseStatus().isValid)

            vm.startAllTabs("MetaPass123", Country2Fa.BD)
            repeat(20) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (vm.tabStates.value.all { it.isRunning }) return@repeat
                delay(100L)
            }
            assertTrue("All 4 tabs should be running before key deletion", vm.tabStates.value.all { it.isRunning })

            // Admin deletes the key in Firestore -> user must auto-stop immediately
            fakeRepo.statusFlow.emit(CloudLicenseState.Deleted)
            repeat(30) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (!vm.anyTabRunning.value &&
                    !vm.currentLicenseStatus().isValid &&
                    vm.licenseNotice.value?.second == true
                ) {
                    return@repeat
                }
                delay(60L)
            }

            assertFalse("Tabs must stop when admin deletes license key", vm.anyTabRunning.value)
            assertTrue("Every tab must be stopped", vm.tabStates.value.none { it.isRunning })
            assertFalse("Local license record must be cleared", vm.currentLicenseStatus().isValid)
            assertEquals(true, vm.licenseNotice.value?.second)

            // Re-activating a deleted key (NotFoundInCloud) must reject and keep license invalid
            val deletedKey = vm.generateLicenseKey(LicenseDuration.DAYS_15)
            fakeRepo.nextActivationResult = CloudActivationResult.NotFoundInCloud
            vm.activateLicenseKey(deletedKey)
            repeat(20) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (!vm.currentLicenseStatus().isValid && vm.licenseNotice.value?.second == true) return@repeat
                delay(50L)
            }
            assertFalse("Deleted cloud key must not stay active", vm.currentLicenseStatus().isValid)
            assertEquals(true, vm.licenseNotice.value?.second)
        } finally {
            vm.stopAllTabs()
            webViews.forEachIndexed { idx, wv ->
                vm.detachWebView(idx, wv)
                WebViewLifecycleManager.destroyWebView(wv, rendererAlreadyGone = true)
            }
        }
    }

    @Test
    fun `temp_tf client strictly isolates Muse AI OTP from Meta AI OTP in shared inbox`() = runBlocking {
        var pollStep = 0
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                val json = when {
                    url.startsWith(TempMailClient.TEMPTF_CHECK_URL) -> {
                        pollStep++
                        val arr = JSONArray()
                        // Always include Meta's email so a naive poll would return 111222
                        arr.put(JSONObject().apply {
                            put("id", "202")
                            put("from", "Meta AI <noreply@accountscenter.meta.com>")
                            put("subject", "111222 is your Meta confirmation code")
                            put("body", "Enter this code on Meta AI: 111222")
                        })
                        if (pollStep >= 2) {
                            arr.put(JSONObject().apply {
                                put("id", "203")
                                put("from", "Muse AI <noreply@muse.ai>")
                                put("subject", "Your Muse verification code")
                                put("body", "<html><body style='color:#123456'>Sign in to Muse AI with passcode: 889977</body></html>")
                            })
                        }
                        JSONObject().put("data", arr).toString()
                    }
                    else -> "{}"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = TempMailClient(mockClient)
        assertFalse("Fake llsz.xyz must be rejected", client.isTempMailDomain("user@llsz.xyz"))
        assertFalse("Legacy mailto.plus must be rejected", client.isTempMailDomain("user@mailto.plus"))
        assertFalse("Removed grabmail.io must be rejected", client.isTempMailDomain("user@grabmail.io"))
        assertFalse("Removed mixozia.com must be rejected", client.isTempMailDomain("user@mixozia.com"))
        assertTrue(client.isTempMailDomain("user@high.edu.pl"))
        assertTrue(client.isTempMailDomain("user@priyo.email"))
        assertFalse(client.isTempMailDomain("user@hotmail.com"))
        assertFalse(client.isTempMailDomain("+14165550100"))

        // Even though mail 202 (Meta) is present on poll #1, MUSE_ONLY must wait for mail 203 (Muse) and return 889977
        val museOtp = client.waitForCode(
            email = "testuser@high.edu.pl",
            token = "",
            timeoutMs = 5_000L,
            excludeIds = emptySet(),
            serviceFilter = TempMailClient.MailServiceFilter.MUSE_ONLY
        )
        assertEquals("889977", museOtp)

        // META_ONLY must return Meta's 111222 even when both Meta and Muse exist in the same inbox
        val metaOtp = client.waitForCode(
            email = "testuser@high.edu.pl",
            token = "",
            timeoutMs = 5_000L,
            excludeIds = emptySet(),
            serviceFilter = TempMailClient.MailServiceFilter.META_ONLY
        )
        assertEquals("111222", metaOtp)

        // Contextual passcode in HTML body wins over hex colors & plain numbers in subject
        val htmlMail = JSONObject().apply {
            put("subject", "Order 999888 Muse login notice")
            put("html", "<div style='background:#654321'>Confirmation code <span style='letter-spacing:2px;'>445566</span></div>")
        }
        assertEquals("445566", client.extractSixDigitCode(htmlMail))

        // Strict filter unit checks
        val metaMail = JSONObject().apply {
            put("from", "Meta <security@facebookmail.com>")
            put("subject", "Confirm your code 111222")
        }
        assertFalse(client.matchesServiceFilter(metaMail, TempMailClient.MailServiceFilter.MUSE_ONLY))
        assertTrue(client.matchesServiceFilter(metaMail, TempMailClient.MailServiceFilter.META_ONLY))
    }

    @Test
    fun `browser pools, viewport settings, and state detector classify Muse OTP and Tab 1-4 cleanly`() {
        val forbiddenLegacyTokens = listOf("Whale/", "DuckDuckGo/", "Ecosia", "OPX/")
        for (tabIdx in 0..3) {
            val seenIds = mutableSetOf<String>()
            for (rot in 0..2) {
                val bundle = DeviceProfileCatalog.allocateFreshFingerprint(tabIdx, rot)
                val browser = BrowserProfileCatalog.browserFor(tabIdx, rot)
                seenIds.add(browser.id)
                val ua = bundle.deviceProfile.buildUserAgent("134.0.6998.135", browser)
                forbiddenLegacyTokens.forEach { bad ->
                    assertFalse("Tab ${tabIdx + 1} UA must not use $bad", ua.contains(bad))
                }
                assertTrue("Tab ${tabIdx + 1} UA must include Mobile Safari/537.36", ua.contains("Mobile Safari/537.36"))
            }
            assertEquals("Tab ${tabIdx + 1} must have 3 distinct browsers", 3, seenIds.size)
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val wv = WebView(context)
        try {
            WebViewLifecycleManager.configureWebView(wv, blockHeavyMedia = false, useHardwareLayer = true)
            assertFalse("loadWithOverviewMode must be disabled to prevent zoom jumps", wv.settings.loadWithOverviewMode)
            assertTrue("useWideViewPort must be enabled", wv.settings.useWideViewPort)
            WebViewLifecycleManager.applyViewportReset(wv)
            assertFalse(wv.settings.loadWithOverviewMode)
        } finally {
            WebViewLifecycleManager.destroyWebView(wv, rendererAlreadyGone = true)
        }

        assertTrue(ViewportConfig.VIEWPORT_LOCK_DOCUMENT_START_JS.contains("overflow-x: clip !important"))
        assertTrue(ViewportConfig.VIEWPORT_LOCK_DOCUMENT_START_JS.contains("max-width: 100vw !important"))
        assertEquals(180L, TabThreadPool.STAGGERED_TAB_LAUNCH_DELAY_MS)
        assertEquals(2_200L, WebViewStateDetector.DEFAULT_POLL_INTERVAL_MS)

        assertEquals(
            AutomationFlowState.MUSE_AI_OTP_REQUIRED,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://muse.ai/login",
                lowerBody = "we emailed you a 6-digit passcode",
                hasOtpInput = false
            )
        )
        assertEquals(
            AutomationFlowState.HUMAN_VERIFICATION_CAPTCHA,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://auth.meta.com/checkpoint",
                lowerBody = "verify you are not a robot",
                hasCaptchaChallenge = true
            )
        )
        assertEquals(
            AutomationFlowState.META_OTP_REQUIRED,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://auth.meta.com/",
                lowerBody = "edit mobile number or email",
                hasOtpInput = true
            )
        )
    }

    @Test
    fun `priyo mail Livewire session fails over cleanly with Temp_tf, rotates on 429, and supports proxy ON OFF toggle`() = runBlocking {
        var priyoRandomized = false
        var fetchCalls = 0
        var injected429 = false

        fun escapeHtmlAttr(raw: String): String =
            raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("'", "&#039;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")

        fun buildPriyoHtml(assignedEmail: String): String {
            val randomSnap = JSONObject().apply {
                put("data", JSONObject())
                put("memo", JSONObject().put("id", "rnd1").put("name", "random-account"))
            }.toString()
            val inboxSnap = JSONObject().apply {
                put("data", JSONObject().put("email", assignedEmail).put("messages", JSONArray()))
                put("memo", JSONObject().put("id", "inb1").put("name", "inbox-message"))
            }.toString()
            return """
                <html>
                  <head><meta name="csrf-token" content="csrf_tok_123"></head>
                  <body>
                    <div wire:snapshot="${escapeHtmlAttr(randomSnap)}" csrf="csrf_tok_123"></div>
                    <div wire:snapshot="${escapeHtmlAttr(inboxSnap)}"></div>
                  </body>
                </html>
            """.trimIndent()
        }

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()

                // Force Temp.tf /api/account to fail with HTTP 400 so failover to Priyo Mail triggers on attempt 0
                if (url.startsWith(TempMailClient.TEMPTF_CREATE_URL)) {
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Temp.tf Unavailable")
                        .body("{\"error\":\"unavailable\"}".toResponseBody("application/json".toMediaType()))
                        .build()
                }

                if (url == "${TempMailClient.PRIYO_BASE_URL}/") {
                    val assigned = if (priyoRandomized) {
                        "loganfoster91@usm.ovh"
                    } else {
                        "pending@priyo.email"
                    }
                    val html = buildPriyoHtml(assigned)
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Set-Cookie", "priyo_session=sess1; Path=/")
                        .body(html.toResponseBody("text/html".toMediaType()))
                        .build()
                }

                if (url == TempMailClient.PRIYO_UPDATE_URL) {
                    val reqBody = okio.Buffer().apply { req.body?.writeTo(this) }.readUtf8()
                    if (reqBody.contains("\"method\":\"random\"")) {
                        priyoRandomized = true
                        val respJson = JSONObject().put(
                            "components",
                            JSONArray().put(
                                JSONObject().put(
                                    "snapshot",
                                    JSONObject().apply {
                                        put("data", JSONObject().put("email", "loganfoster91@usm.ovh"))
                                        put("memo", JSONObject().put("id", "rnd1").put("name", "random-account"))
                                    }.toString()
                                )
                            )
                        ).toString()
                        return@Interceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(respJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    if (reqBody.contains("fetchMessages")) {
                        fetchCalls++
                        if (fetchCalls == 1 && !injected429) {
                            injected429 = true
                            return@Interceptor Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(429)
                                .message("Too Many Requests")
                                .body("{\"error\":\"rate limit\"}".toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        val signupTuple = JSONArray().put(
                            JSONObject().apply {
                                put("id", 101)
                                put("sender_email", "notification@email.meta.com")
                                put("sender_name", "Meta")
                                put("subject", "Confirm your email address for your new Meta account")
                                put("content", "Confirmation code 877102")
                            }
                        ).put(JSONObject().put("s", "arr"))
                        val museTuple = JSONArray().put(
                            JSONObject().apply {
                                put("id", 102)
                                put("sender_email", "noreply@muse.ai")
                                put("sender_name", "Muse AI")
                                put("subject", "Your Muse verification code")
                                put("content", "<p>Sign in to Muse AI using passcode: 320684</p>")
                            }
                        ).put(JSONObject().put("s", "arr"))
                        val updatedInboxSnap = JSONObject().apply {
                            put("data", JSONObject().put("email", "loganfoster91@usm.ovh").put("messages", JSONArray().put(museTuple).put(signupTuple)))
                            put("memo", JSONObject().put("id", "inb1").put("name", "inbox-message"))
                        }.toString()
                        val respJson = JSONObject().put(
                            "components",
                            JSONArray().put(JSONObject().put("snapshot", updatedInboxSnap))
                        ).toString()
                        return@Interceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(respJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = TempMailClient(mockClient)
        assertEquals(26, client.proxyCount())
        assertFalse(client.isProxyEnabled())
        assertEquals("Direct", client.proxyPool.activeDeviceProxyLabelFlow.value)
        client.setProxyEnabled(true)
        assertTrue(client.isProxyEnabled())

        // 1. Attempt 0 tries Temp.tf -> fails over automatically to Priyo Mail Livewire flow
        val session = client.generateRealTempMailForAttempt(attempt = 0)
        assertEquals("loganfoster91@usm.ovh", session.email)
        assertTrue(client.isTempMailDomain(session.email))
        assertEquals(TempMailClient.TempMailProvider.PRIYO, client.getProviderForEmail(session.email))

        // 2. Sticky proxy binds cleanly for this Priyo mailbox while Proxy is ON
        val stickyBefore429 = client.proxyPool.currentStickyProxy(session.email)
        assertNotNull(stickyBefore429)
        val (proxiedOkHttp, boundEntry) = client.proxyPool.clientForRequest(mockClient, session.email)
        assertEquals(stickyBefore429, boundEntry)
        assertNotNull(proxiedOkHttp.proxy)

        // 3. Polling encounters HTTP 429 -> rotates proxy and extracts Muse OTP 320684 from Livewire tuple snapshot
        val otp = client.waitForCode(
            email = session.email,
            token = session.token,
            timeoutMs = 8_000L,
            serviceFilter = TempMailClient.MailServiceFilter.MUSE_ONLY
        )
        assertEquals("320684", otp)
        assertTrue("Expected 429 to be encountered and retried", injected429)
        val stickyAfter429 = client.proxyPool.currentStickyProxy(session.email)
        assertNotNull(stickyAfter429)
        assertTrue(
            "Sticky proxy must auto-rotate after 429 rate limit",
            stickyBefore429 != stickyAfter429
        )

        // 4. Toggling Proxy OFF switches mail client to direct connection (no proxy)
        client.setProxyEnabled(false)
        assertFalse(client.isProxyEnabled())
        assertNull(client.proxyPool.currentStickyProxy(session.email))
        val (directClient, directEntry) = client.proxyPool.clientForRequest(mockClient, session.email)
        assertNull(directEntry)
        assertNull(directClient.proxy)

        // 5. Toggling Proxy ON restores proxy routing
        client.setProxyEnabled(true)
        assertTrue(client.isProxyEnabled())
        assertNotNull(client.proxyPool.currentStickyProxy(session.email))
    }

    @Test
    fun `per-tab and device proxy pool starts OFF by default, rotates cleanly across tabs, matches auth host, and respects ON OFF toggle`() {
        val pool = MailProxyPool()
        assertEquals(26, pool.proxyCount)
        assertFalse(pool.isEnabled)
        assertNull(pool.currentDeviceProxy())
        assertNull(pool.currentTabProxy(0))
        assertEquals("Direct", pool.activeDeviceProxyLabelFlow.value)

        pool.isEnabled = true
        val initialTab1 = pool.currentTabProxy(0)
        val initialTab2 = pool.currentTabProxy(1)
        assertNotNull(initialTab1)
        assertNotNull(initialTab2)
        assertTrue("Tab 1 and Tab 2 initial proxies should differ", initialTab1 != initialTab2)

        val rotatedTab1 = pool.rotateTabProxy(0, cooldownMs = 90_000L)
        assertNotNull(rotatedTab1)
        assertTrue("Rotated Tab 1 proxy must differ from initial", rotatedTab1 != initialTab1)
        assertTrue("Rotated Tab 1 proxy should avoid colliding with Tab 2", rotatedTab1 != initialTab2)
        assertEquals(rotatedTab1!!.label, pool.activeDeviceProxyLabelFlow.value)

        val rotated = pool.rotateDeviceProxy(cooldownMs = 90_000L)
        assertNotNull(rotated)
        assertEquals(rotated!!.label, pool.activeDeviceProxyLabelFlow.value)

        val authEntry = pool.findProxyForAuthHost(rotated.host)
        assertNotNull(authEntry)
        assertEquals(rotated.username, authEntry!!.username)
        assertEquals(rotated.password, authEntry.password)

        val proxyConfig = pool.buildWebViewProxyConfig(rotated)
        assertTrue(proxyConfig.proxyRules.any { it.url == "${rotated.host}:${rotated.port}" })
        assertTrue(proxyConfig.bypassRules.contains("localhost"))
        assertTrue(proxyConfig.bypassRules.contains("127.0.0.1"))

        pool.isEnabled = false
        assertNull(pool.currentDeviceProxy())
        assertNull(pool.currentTabProxy(0))
        assertNull(pool.findProxyForAuthHost(rotated.host))
        assertEquals("Direct", pool.activeDeviceProxyLabelFlow.value)

        pool.isEnabled = true
        assertNotNull(pool.currentDeviceProxy())
        assertNotNull(pool.currentTabProxy(0))
        assertTrue(pool.activeDeviceProxyLabelFlow.value.contains(":"))
    }

    @Test
    fun `temp_tf rotates on 403, parses all HTML OTP patterns, extracts tag-split OTP, and preserves Muse emails with Meta footer`() = runBlocking {
        var injected403 = false
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                if (url.startsWith(TempMailClient.TEMPTF_CHECK_URL) && !injected403) {
                    injected403 = true
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body("{\"error\":\"cf_403\"}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                val json = when {
                    url.startsWith(TempMailClient.TEMPTF_CREATE_URL) -> JSONObject().apply {
                        put("email", "sarahdavis@high.edu.pl")
                    }.toString()
                    url.startsWith(TempMailClient.TEMPTF_CHECK_URL) -> JSONObject().apply {
                        put("data", JSONArray().put(JSONObject().apply {
                            put("id", "tf_split")
                            put("from", "Muse AI <noreply@muse.ai>")
                            put("subject", "Sign in to Muse")
                            put(
                                "body",
                                "<div style='color:#654321'>Your verification code is <span>7</span><span>4</span><span>1</span><span>8</span><span>5</span><span>2</span><p>Meta Platforms Inc.</p></div>"
                            )
                        }))
                    }.toString()
                    else -> "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = TempMailClient(mockClient)
        client.setProxyEnabled(true)
        val created = client.generateRealTempMailForAttempt(attempt = 0)
        assertEquals("sarahdavis@high.edu.pl", created.email)

        val initialProxy = client.proxyPool.currentStickyProxy("sarahdavis@high.edu.pl")
        assertNotNull(initialProxy)
        val code = client.waitForCode(
            email = "sarahdavis@high.edu.pl",
            timeoutMs = 8_000L,
            serviceFilter = TempMailClient.MailServiceFilter.MUSE_ONLY
        )
        assertTrue("Expected HTTP 403 to trigger retry & proxy rotation", injected403)
        assertEquals("741852", code)
        val rotatedProxy = client.proxyPool.currentStickyProxy("sarahdavis@high.edu.pl")
        assertNotNull(rotatedProxy)
        assertTrue(initialProxy != rotatedProxy)
    }

    @Test
    fun `temp mail polls rapidly at 250ms for Muse OTP while still isolating Meta confirmation mails`() = runBlocking {
        assertTrue(
            "Default OTP poll interval should be <= 300ms for instant Muse OTP pickup",
            TempMailClient.DEFAULT_POLL_INTERVAL_MS <= 300L
        )
        var polls = 0
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                val json = if (url.startsWith(TempMailClient.TEMPTF_CHECK_URL)) {
                    polls++
                    val arr = JSONArray()
                    arr.put(JSONObject().apply {
                        put("id", "meta_signup_1")
                        put("from", "Meta <notification@email.meta.com>")
                        put("subject", "Confirm your email address")
                        put("body", "Your code is 877102")
                    })
                    if (polls >= 2) {
                        arr.put(JSONObject().apply {
                            put("id", "muse_otp_1")
                            put("from", "Muse AI <noreply@muse.ai>")
                            put("subject", "Muse login code")
                            put("body", "Your verification code is 556677")
                        })
                    }
                    JSONObject().put("data", arr).toString()
                } else {
                    "{}"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = TempMailClient(mockClient)
        val startMs = System.currentTimeMillis()
        val otp = client.waitForCode(
            email = "fastuser@high.edu.pl",
            timeoutMs = 2_000L,
            excludeIds = emptySet(),
            serviceFilter = TempMailClient.MailServiceFilter.MUSE_ONLY
        )
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals("556677", otp)
        assertTrue("Expected fast pickup under 1.2s, took ${elapsedMs}ms", elapsedMs < 1_200L)
    }

    @Test
    fun `step 1-3 Muse AI session lock blocks Meta AI return, extends timeouts, and strengthens Captcha extension`() {
        // Step 1: Once Muse OTP is confirmed, Meta AI destinations & OAuth redirect URL are blocked while Muse & Accounts Center remain allowed
        assertFalse(com.example.automation.WebViewAutomationEngine.shouldBlockReturnToMetaAi(false))
        assertTrue(com.example.automation.WebViewAutomationEngine.shouldBlockReturnToMetaAi(true))
        assertTrue(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://www.meta.ai/"))
        assertTrue(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://meta.ai/login"))
        assertTrue(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://auth.meta.ai/"))
        assertTrue(
            com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl(
                com.example.automation.WebViewAutomationEngine.META_CHOOSER_AUTH_REDIRECT_URL
            )
        )
        assertFalse(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://muse.ai/"))
        assertFalse(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://muse.ai/access"))
        assertFalse(com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl("https://muse.ai/verify"))
        assertFalse(
            com.example.automation.WebViewAutomationEngine.isMetaAiDestinationUrl(
                "https://accountscenter.meta.com/password_and_security/two_factor"
            )
        )
        assertEquals(
            AutomationFlowState.JOIN_WAITLIST,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://muse.ai/access",
                lowerBody = "join the waitlist for muse muse isn't available in your country or region yet"
            )
        )

        // Step 2: Muse AI state detector avoids premature BlackScreen/TimedOut across Captcha & photo upload transitions
        assertEquals(480_000L, WebViewStateDetector.MUSE_WATCHDOG_TIMEOUT_MS)
        assertEquals(25_000L, WebViewStateDetector.MUSE_HYDRATION_GRACE_MS)
        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("queryDeep"))
        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("upload photo"))

        val now = 1_000_000L
        val nullProbeOnMuse = WebViewStateDetector.interpretProbe(
            rawProbeJson = null,
            fallbackUrl = "https://muse.ai/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 30_000L,
            nowMs = now
        )
        assertTrue("Muse null probe at 30s must stay Loading, got $nullProbeOnMuse", nullProbeOnMuse is WebViewHealthState.Loading)

        val hydratingMuseJson = JSONObject().apply {
            put("url", "https://muse.ai/")
            put("isMuseHost", true)
            put("readyState", "complete")
            put("textLen", 0)
            put("lowerBodySample", "")
            put("spinner", false)
            put("hasCheckpointInteractive", false)
            put("hasHumanCheck", false)
            put("hasSelfiePrompt", false)
            put("interactiveCount", 0)
            put("mediaCount", 0)
            put("rootHeight", 0)
        }.toString()
        val hydratingMuse = WebViewStateDetector.interpretProbe(
            rawProbeJson = hydratingMuseJson,
            fallbackUrl = "https://muse.ai/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 18_000L,
            nowMs = now
        )
        assertTrue("Muse SPA transition at 18s must stay Loading (25s grace), got $hydratingMuse", hydratingMuse is WebViewHealthState.Loading)

        assertEquals(
            AutomationFlowState.VERIFICATION_SELFIE,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://muse.ai/",
                lowerBody = "upload your photo to verify your identity"
            )
        )
        assertEquals(
            AutomationFlowState.HUMAN_VERIFICATION_CAPTCHA,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://muse.ai/",
                lowerBody = "human verification confirm you are human"
            )
        )

        // Step 3: ExtensionManager retries about:blank frames, clears per-tab KV state safely, and seeds updated Halper scripts
        val context = ApplicationProvider.getApplicationContext<Context>()
        val extManager = ExtensionManager.getInstance(context)
        runBlocking { extManager.ensureDefaultExtensionsSeeded() }
        val script = extManager.buildDocumentStartScript()
        assertTrue("Bootstrap should retry dynamic about:blank iframes", script.contains("attemptSchedule"))

        val halperExt = extManager.extensions.value.firstOrNull { ext ->
            ext.contentScripts.any { it.js.any { f -> f.contains("recaptcha-visibility.js") } }
        }
        assertNotNull("Default Captcha Solver extension (Halper.zip) must be seeded", halperExt)
        val extId = halperExt!!.id

        val visJs = extManager.readTextFile(extId, "recaptcha-visibility.js").orEmpty()
        assertTrue("recaptcha-visibility.js should support Shadow DOM queryDeep", visJs.contains("queryDeep"))
        assertTrue("recaptcha-visibility.js should track per-frame ownership before writing false", visJs.contains("wasImageOwned"))
        assertNotNull("Halper dist/ort-wasm-simd.wasm runtime must be present", extManager.readAssetBytes(extId, "dist/ort-wasm-simd.wasm"))
        assertNotNull("Halper fire_hydrant.ort model must be present", extManager.readAssetBytes(extId, "models/fire_hydrant.ort"))

        val recaptchaScript = extManager.buildRecaptchaDocumentStartScript()
        assertTrue("reCAPTCHA origin script must inline recaptcha.js", recaptchaScript.contains("recaptcha_auto_solve"))
        assertTrue("reCAPTCHA origin script must declare lazyJs: [] to bypass CSP unsafe-eval", recaptchaScript.contains("lazyJs: []"))
        assertTrue(
            "Missing extension assets (e.g. unsupported boats.ort) must reject fetch so Halper clicks reload",
            recaptchaScript.contains("Promise.reject(new TypeError('Failed to fetch extension asset:")
        )

        extManager.handleRuntimeMessage(
            tabIndex = 0,
            extId = extId,
            msgJson = JSONObject().apply {
                put("type", "KV_SET")
                put("label", JSONObject().put("key", "recaptcha_image_visible").put("tab_specific", true).put("value", true))
            }.toString()
        )
        extManager.handleRuntimeMessage(
            tabIndex = 1,
            extId = extId,
            msgJson = JSONObject().apply {
                put("type", "KV_SET")
                put("label", JSONObject().put("key", "recaptcha_image_visible").put("tab_specific", true).put("value", true))
            }.toString()
        )
        extManager.clearTabKvState(0)

        val tab0After = JSONObject(
            extManager.handleRuntimeMessage(
                tabIndex = 0,
                extId = extId,
                msgJson = JSONObject().apply {
                    put("type", "KV_GET")
                    put("label", JSONObject().put("key", "recaptcha_image_visible").put("tab_specific", true))
                }.toString()
            )
        )
        val tab1After = JSONObject(
            extManager.handleRuntimeMessage(
                tabIndex = 1,
                extId = extId,
                msgJson = JSONObject().apply {
                    put("type", "KV_GET")
                    put("label", JSONObject().put("key", "recaptcha_image_visible").put("tab_specific", true))
                }.toString()
            )
        )
        assertFalse("Tab 0 KV state must be cleared", tab0After.has("value"))
        assertTrue("Tab 1 KV state must remain intact", tab1After.optBoolean("value"))
        extManager.clearTabKvState(1)
    }

    @Test
    fun `4-tab thread pool isolates worker threads, scales dynamically by RAM tier, and cleans up destroyed WebViews`() {
        val pool = TabThreadPool(TabThreadPool.DEFAULT_POOL_SIZE)
        try {
            assertTrue(pool.isActive())
            val latch = java.util.concurrent.CountDownLatch(4)
            val threadNames = java.util.concurrent.ConcurrentHashMap<Int, String>()
            for (tabIdx in 0 until 4) {
                pool.executeForTab(tabIdx) {
                    threadNames[tabIdx] = Thread.currentThread().name
                    latch.countDown()
                }
            }
            assertTrue("All 4 tab tasks must finish promptly", latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(4, threadNames.values.toSet().size)
            for (tabIdx in 0 until 4) {
                val expectedPrefix = "AutoTask-TabPool-${tabIdx + 1}-"
                assertTrue(
                    "Tab $tabIdx thread name '${threadNames[tabIdx]}' should start with $expectedPrefix",
                    threadNames[tabIdx].orEmpty().startsWith(expectedPrefix)
                )
                assertEquals(threadNames[tabIdx], pool.threadNameForTab(tabIdx))
            }
        } finally {
            pool.shutdown()
            assertFalse(pool.isActive())
        }

        val lowRam = TabThreadPool.classifyRamProfile(totalRamBytes = 3_000_000_000L, isLowMemoryPressure = true)
        val midRam = TabThreadPool.classifyRamProfile(totalRamBytes = 4_500_000_000L)
        val highRam = TabThreadPool.classifyRamProfile(totalRamBytes = 8_000_000_000L)
        assertEquals(com.example.automation.RamTier.LOW_RAM, lowRam.tier)
        assertEquals(com.example.automation.RamTier.MID_RAM, midRam.tier)
        assertEquals(com.example.automation.RamTier.HIGH_RAM, highRam.tier)
        assertTrue(lowRam.staggerLaunchMs > highRam.staggerLaunchMs)
        assertTrue(lowRam.shimmerWaitMs > highRam.shimmerWaitMs)

        val singleHighDelay = TabThreadPool.computeDynamicDelay(500L, highRam, activeTabCount = 1, lastNavMs = 800L)
        val quadLowDelay = TabThreadPool.computeDynamicDelay(500L, lowRam, activeTabCount = 4, lastNavMs = 6_500L)
        assertTrue("Quad-tab LOW_RAM slow-network delay ($quadLowDelay) must scale above single-tab HIGH_RAM ($singleHighDelay)", quadLowDelay > singleHighDelay)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val detectedProfile = TabThreadPool.readDeviceRamProfile(context)
        assertNotNull(detectedProfile)

        val wv = WebView(context)
        WebViewLifecycleManager.configureWebView(wv, blockHeavyMedia = false, useHardwareLayer = true)
        assertFalse(WebViewLifecycleManager.isDestroyed(wv))
        WebViewLifecycleManager.destroyWebView(wv, rendererAlreadyGone = false)
        assertTrue(WebViewLifecycleManager.isDestroyed(wv))
    }

    @Test
    fun `state detector classifies Meta Account, Login and security, shimmer loading, and RAM-aware grace cleanly`() {
        assertEquals(
            AutomationFlowState.ACCOUNTS_CENTER_META_ACCOUNT,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://accountscenter.meta.com/",
                lowerBody = "meta account control how your account works across meta apps and devices login and security manage account"
            )
        )
        assertEquals(
            AutomationFlowState.ACCOUNTS_CENTER_LOGIN_SECURITY,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://accountscenter.meta.com/password_and_security",
                lowerBody = "login and security change password two-factor authentication saved login"
            )
        )
        assertEquals(
            AutomationFlowState.ACCOUNTS_CENTER_2FA,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://accountscenter.meta.com/password_and_security/two_factor",
                lowerBody = "two-factor authentication authentication app sms or whatsapp"
            )
        )
        assertEquals(
            AutomationFlowState.ACCOUNTS_CENTER_CONTACT,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://accountscenter.meta.com/personal_info/contact_points",
                lowerBody = "contact information add new contact delete email"
            )
        )
        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("isShimmerLoading"))
        assertTrue(com.example.automation.SmartDomEngine.buildClickElementJs(listOf("General")).contains("isClickReady"))
        assertTrue(com.example.automation.SmartDomEngine.buildClickElementJs(listOf("General")).contains("occluded: true"))

        val now = 2_000_000L
        val lowRam = TabThreadPool.classifyRamProfile(totalRamBytes = 2_500_000_000L, isLowMemoryPressure = true)
        val probeDuringLowRamHydration = WebViewStateDetector.interpretProbe(
            rawProbeJson = null,
            fallbackUrl = "https://accountscenter.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 16_000L,
            nowMs = now,
            ramProfile = lowRam
        )
        assertTrue("LOW_RAM Accounts Center hydration at 16s must stay Loading, got $probeDuringLowRamHydration", probeDuringLowRamHydration is WebViewHealthState.Loading)
    }

    @Test
    fun `vault store persists complete account credentials including 2FA secret and cookies`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storeScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
        val testDataStore = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            scope = storeScope,
            produceFile = { java.io.File(context.filesDir, "vault_test_${System.nanoTime()}.preferences_pb") }
        )
        val store = LocalAccountStore(context, dataStore = testDataStore)
        try {
            store.clearSavedAccounts()

            val saved = com.example.model.SavedAccountRecord(
                phone = "+8801712345678",
                password = "MetaPass#2026",
                username = "test.user.vault",
                email = "temp123@high.edu.pl",
                country = "BD",
                dob = "06/15/1999",
                twoFactorKey = "JBSWY3DPEHPK3PXP",
                cookies = "c_user=10001; xs=secret_session_cookie; datr=abc123",
                createdAtIso = "2026-12-04T10:30:00Z"
            )
            store.upsertSavedAccount(saved)

            val storedList = store.savedAccounts.first()
            assertEquals(1, storedList.size)
            val loaded = storedList.first()
            assertEquals(saved.phone, loaded.phone)
            assertEquals(saved.password, loaded.password)
            assertEquals(saved.email, loaded.email)
            assertEquals(saved.twoFactorKey, loaded.twoFactorKey)
            assertEquals(saved.cookies, loaded.cookies)
            store.clearSavedAccounts()
        } finally {
            (storeScope.coroutineContext[kotlinx.coroutines.Job] as? kotlinx.coroutines.Job)?.cancel()
        }
    }

    @Test
    fun `waitlist detector classifies Join the waitlist for Muse and country unavailable text immediately`() {
        val waitlistBody = "join the waitlist for muse muse isn't available in your country or region yet. we'll let you know when it's available to you. join waitlist"
        assertEquals(
            AutomationFlowState.JOIN_WAITLIST,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://muse.ai/access",
                lowerBody = waitlistBody
            )
        )
        assertTrue(com.example.automation.WebViewAutomationEngine.isJoinWaitlistText(waitlistBody))
        assertTrue(
            com.example.automation.WebViewAutomationEngine.isJoinWaitlistText(
                "muse not available in your country yet join waitlist"
            )
        )
        assertFalse(
            com.example.automation.WebViewAutomationEngine.isJoinWaitlistText(
                "muse studio dashboard create project"
            )
        )

        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("isJoinWaitlist"))
        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("isPageTransitioning"))
        assertTrue(WebViewStateDetector.DOM_PROBE_JS.contains("hasActionButton"))
    }

    @Test
    fun `smart dom click script enforces visibility and occlusion checks and tab pool survives per-tab exceptions`() {
        val clickJs = com.example.automation.SmartDomEngine.buildClickElementJs(listOf("Login and security", "Two-factor authentication"))
        assertTrue("Click JS must verify readiness via isClickReady", clickJs.contains("isClickReady"))
        assertTrue("Click JS must reject occluded targets", clickJs.contains("occluded: true"))
        assertTrue("Click JS must scroll into safe viewport first", clickJs.contains("scrollIntoSafeZone"))

        val pool = TabThreadPool(4)
        try {
            val recoveryLatch = java.util.concurrent.CountDownLatch(2)
            val tab1StillWorks = java.util.concurrent.atomic.AtomicBoolean(false)
            val tab2StillWorks = java.util.concurrent.atomic.AtomicBoolean(false)

            pool.executeForTab(0) {
                throw IllegalStateException("Simulated uncaught tab 1 failure")
            }
            pool.executeForTab(0) {
                tab1StillWorks.set(Thread.currentThread().name.startsWith("AutoTask-TabPool-1-"))
                recoveryLatch.countDown()
            }
            pool.executeForTab(1) {
                tab2StillWorks.set(Thread.currentThread().name.startsWith("AutoTask-TabPool-2-"))
                recoveryLatch.countDown()
            }

            assertTrue(recoveryLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Tab 1 worker must recover after uncaught exception", tab1StillWorks.get())
            assertTrue("Tab 2 worker must run independently without blocking", tab2StillWorks.get())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `waitlist 1s hop URLs, Rs ojantha connect device name, and contact points state match specification`() {
        assertEquals(
            "https://accountscenter.meta.com/",
            com.example.automation.WebViewAutomationEngine.ACCOUNTS_CENTER_HOME_URL
        )
        assertEquals(
            "https://accountscenter.meta.com/password_and_security",
            com.example.automation.WebViewAutomationEngine.ACCOUNTS_CENTER_PASSWORD_SECURITY_URL
        )
        assertEquals(
            "https://accountscenter.meta.com/password_and_security/two_factor",
            com.example.automation.WebViewAutomationEngine.ACCOUNTS_CENTER_TWO_FACTOR_URL
        )
        assertEquals(
            "https://accountscenter.meta.com/youraccount/contact_points/",
            com.example.automation.WebViewAutomationEngine.ACCOUNTS_CENTER_CONTACT_POINTS_URL
        )
        assertEquals(
            "Rs ojantha",
            com.example.automation.WebViewAutomationEngine.CONNECT_DEVICE_NAME
        )
        assertEquals(
            1_000L,
            com.example.automation.WebViewAutomationEngine.FAST_HOP_DELAY_MS
        )
        assertEquals(
            AutomationFlowState.ACCOUNTS_CENTER_CONTACT,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://accountscenter.meta.com/youraccount/contact_points/",
                lowerBody = "contact information add new contact delete email"
            )
        )
    }

    @Test
    fun `auth waterfall blocking, Meta Confirm account detection, and Muse OTP expired error detection work accurately`() {
        val waterfallUrl = "https://auth.meta.com/?waterfall_id=12345abc&app_id=999"
        val waitlistRedirectUrl = com.example.automation.WebViewAutomationEngine.META_CHOOSER_AUTH_REDIRECT_URL

        assertTrue(com.example.automation.WebViewAutomationEngine.isBlockedAuthWaterfallUrl(waterfallUrl))
        assertTrue(com.example.automation.WebViewAutomationEngine.isBlockedAuthWaterfallUrl(waitlistRedirectUrl))
        assertFalse(com.example.automation.WebViewAutomationEngine.isBlockedAuthWaterfallUrl("https://accountscenter.meta.com/"))

        assertFalse(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waterfallUrl,
                step = com.example.model.AutomationStep.OPEN_META,
                museOtpCompleted = false,
                waitlistHandled = false,
                inMuseOrLater = false
            )
        )
        assertFalse(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waitlistRedirectUrl,
                step = com.example.model.AutomationStep.CLICK_LOGIN,
                museOtpCompleted = false,
                waitlistHandled = false,
                inMuseOrLater = false
            )
        )
        assertFalse(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waitlistRedirectUrl,
                step = com.example.model.AutomationStep.MANUAL_CAPTCHA,
                museOtpCompleted = false,
                waitlistHandled = false,
                inMuseOrLater = false
            )
        )
        assertTrue(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waitlistRedirectUrl,
                step = com.example.model.AutomationStep.MUSE_OTP_REDIRECT,
                museOtpCompleted = false,
                waitlistHandled = false,
                inMuseOrLater = true
            )
        )
        assertTrue(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waterfallUrl,
                step = com.example.model.AutomationStep.MANUAL_CAPTCHA,
                museOtpCompleted = false,
                waitlistHandled = false,
                inMuseOrLater = true
            )
        )
        assertTrue(
            com.example.automation.WebViewAutomationEngine.shouldBlockAuthWaterfallNavigation(
                url = waterfallUrl,
                step = com.example.model.AutomationStep.JOIN_WAITLIST_CHECK,
                museOtpCompleted = false,
                waitlistHandled = true,
                inMuseOrLater = true
            )
        )

        assertEquals(
            AutomationFlowState.META_CONFIRM_ACCOUNT,
            WebViewStateDetector.classifyAutomationFlowState(
                url = "https://auth.meta.com/",
                lowerBody = "username wren_alligator_8956 name (optional) by tapping confirm, you'll create a meta account and agree to these terms and policies. confirm"
            )
        )

        assertTrue(com.example.automation.WebViewAutomationEngine.isMuseOtpExpiredOrRedErrorText("OTP expired. Please try again."))
        assertTrue(com.example.automation.WebViewAutomationEngine.isMuseOtpExpiredOrRedErrorText("Your code has expired"))
        assertTrue(com.example.automation.WebViewAutomationEngine.isMuseOtpExpiredOrRedErrorText("Invalid code entered"))
        assertFalse(com.example.automation.WebViewAutomationEngine.isMuseOtpExpiredOrRedErrorText("Muse, AI that books reservations Sign up with your Meta Account Use another account"))
    }
}



