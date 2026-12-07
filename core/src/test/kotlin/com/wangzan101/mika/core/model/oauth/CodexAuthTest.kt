package com.wangzan101.mika.core.model.oauth

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListFailure
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelCatalog
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.ResponsesModel
import com.wangzan101.mika.core.model.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CompletableFuture

class CodexAuthTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    private fun fakeJwt(payloadJson: String): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val header = b64.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val payload = b64.encodeToString(payloadJson.toByteArray())
        return "$header.$payload.sig"
    }

    private fun codexJwt(accountId: String = "acct_free_123", email: String = "free@example.com", plan: String = "free") =
        fakeJwt("""{"email":"$email","https://api.openai.com/auth":{"chatgpt_account_id":"$accountId","chatgpt_plan_type":"$plan"}}""")

    private fun auth(callbackPort: Int = 0) = CodexAuth(
        http = http,
        issuer = server.url("").toString().trimEnd('/'),
        issuerHosts = setOf("127.0.0.1", "localhost"),
        callbackPort = callbackPort,
    )

    private fun json(code: Int = 200, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test fun authorizeUrlMatchesPiAiCodexOAuthParams() {
        val a = CodexAuth(http)
        val attempt = a.newAttempt()
        val url = a.authorizeUrl(attempt).toHttpUrl()
        assertEquals("auth.openai.com", url.host)
        assertEquals("/oauth/authorize", url.encodedPath)
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals(CodexAuth.CLIENT_ID, url.queryParameter("client_id"))
        assertEquals(CodexAuth.REDIRECT_URI, url.queryParameter("redirect_uri"))
        assertEquals(CodexAuth.SCOPE, url.queryParameter("scope"))
        assertEquals(attempt.challenge, url.queryParameter("code_challenge"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(attempt.state, url.queryParameter("state"))
        assertEquals("true", url.queryParameter("id_token_add_organizations"))
        assertEquals("true", url.queryParameter("codex_cli_simplified_flow"))
        assertEquals("pi", url.queryParameter("originator"))
    }

    @Test fun parseAuthorizationInputHandlesUrlsPairsAndCodes() {
        val full = CodexAuth.parseAuthorizationInput("http://localhost:1455/auth/callback?code=ac_1&state=st_1")
        assertEquals("ac_1", full.code)
        assertEquals("st_1", full.state)

        val hash = CodexAuth.parseAuthorizationInput("ac_2#st_2")
        assertEquals("ac_2", hash.code)
        assertEquals("st_2", hash.state)

        val query = CodexAuth.parseAuthorizationInput("code=ac_3&state=st_3")
        assertEquals("ac_3", query.code)
        assertEquals("st_3", query.state)

        val raw = CodexAuth.parseAuthorizationInput("ac_4")
        assertEquals("ac_4", raw.code)
        assertEquals(null, raw.state)
    }

    @Test fun extractAccountIdAndFreePlanLabel() {
        val token = fakeJwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acct_1","chatgpt_plan_type":"free"}}""")
        assertEquals("acct_1", CodexAuth.extractAccountId(token))
        assertEquals("ChatGPT Free", CodexAuth.extractLabel(token))

        val emailToken = codexJwt(email = "user@test.dev", plan = "free")
        assertEquals("user@test.dev", CodexAuth.extractLabel(emailToken))
    }

    @Test fun signInViaManualPasteSucceedsEvenWhenPortIsBusy() = runBlocking {
        val occupied = LoopbackCallback.open(0)
        try {
            val access = codexJwt()
            server.enqueue(json(body = """{"access_token":"$access","refresh_token":"rt_1","expires_in":3600}"""))
            val opened = CompletableFuture<String>()
            val paste = CompletableDeferred<String>()
            val job = async(Dispatchers.IO) {
                auth(callbackPort = occupied.port).signIn(
                    openBrowser = { opened.complete(it) },
                    page = { "<p>ok</p>" },
                    manualInput = { paste.await() },
                    timeoutMs = 10_000,
                )
            }
            val authUrl = withContext(Dispatchers.IO) { opened.get() }.toHttpUrl()
            val state = authUrl.queryParameter("state")!!
            paste.complete("http://localhost:1455/auth/callback?code=manual_code&state=$state")
            val session = job.await()
            assertEquals(CodexAuth.PROVIDER, session.provider)
            assertEquals("acct_free_123", session.accountId)
            assertEquals("free@example.com", session.label)
            assertEquals(access, session.accessToken)
            assertEquals("rt_1", session.refreshToken)
            assertEquals(CodexAuth.API_BASE, session.apiBase)
        } finally {
            occupied.close()
        }
    }

    @Test fun signInViaDeviceCodePollsAndExchanges() = runBlocking {
        val access = codexJwt()
        server.enqueue(json(body = """{"device_auth_id":"dev_1","user_code":"ABCD-1234","interval":"1"}"""))
        server.enqueue(json(404, """{"error":{"code":"deviceauth_authorization_pending"}}"""))
        server.enqueue(json(body = """{"authorization_code":"auth_code_9","code_verifier":"ver_9"}"""))
        server.enqueue(json(body = """{"access_token":"$access","refresh_token":"rt_dev","expires_in":3600}"""))

        var shownChallenge: DeviceChallenge? = null
        var openedUrl: String? = null
        val session = auth().signInWithDeviceCode(
            openBrowser = { openedUrl = it },
            onChallenge = { shownChallenge = it },
            sleep = {},
        )
        assertEquals("ABCD-1234", shownChallenge?.userCode)
        assertTrue(openedUrl!!.endsWith("/codex/device"))
        assertEquals("acct_free_123", session.accountId)
        assertEquals("rt_dev", session.refreshToken)
    }

    @Test fun refreshHandlesRotationAndTerminalRejection() = runBlocking {
        val a = auth()
        val session = AccountSession(
            provider = CodexAuth.PROVIDER,
            accountId = "acct_free_123",
            accessToken = "old",
            refreshToken = "rt_old",
            issuer = server.url("").toString().trimEnd('/'),
            tokenUrl = server.url("/oauth/token").toString(),
        )
        val newJwt = codexJwt()
        server.enqueue(json(body = """{"access_token":"$newJwt","refresh_token":"rt_new","expires_in":7200}"""))
        val ok = a.refresh(session) as OauthTokenResult.Ok
        assertEquals(newJwt, ok.tokens.accessToken)
        assertEquals("rt_new", ok.tokens.refreshToken)

        server.enqueue(json(400, """{"error":"invalid_grant"}"""))
        val rejected = a.refresh(session) as OauthTokenResult.Rejected
        assertTrue(rejected.terminal)
        assertEquals("invalid_grant", rejected.code)
    }

    @Test fun modelCatalogCodexSendsHeadersAndFallsBackOnError() = runBlocking {
        server.enqueue(json(body = """{"models":[{"slug":"gpt-5.4","display_name":"GPT-5.4","visibility":"list","supported_in_api":true,"input_modalities":["text","image"],"context_window":272000}]}"""))
        val ok = ModelCatalog(http).openAiCodex(server.url("/backend-api/codex").toString(), "tok", "acct_1") as ModelListResult.Ok
        assertEquals(listOf("gpt-5.4"), ok.models.map { it.id })
        val req = server.takeRequest()
        assertEquals("Bearer tok", req.getHeader("Authorization"))
        assertEquals("acct_1", req.getHeader("chatgpt-account-id"))
        assertEquals("pi", req.getHeader("originator"))

        server.enqueue(json(401, """{"error":"unauthorized"}"""))
        val authFail = ModelCatalog(http).openAiCodex(server.url("/backend-api/codex").toString(), "tok", "acct_1") as ModelListResult.Failed
        assertEquals(ListFailure.Auth, authFail.reason)

        server.enqueue(json(404, """{"detail":"not found"}"""))
        val fallback = ModelCatalog(http).openAiCodex(server.url("/backend-api/codex").toString(), "tok", "acct_1") as ModelListResult.Ok
        assertTrue(fallback.models.isNotEmpty())
    }

    @Test fun responsesModelCodexSendsRequiredHeadersAndBody() = runBlocking {
        val access = codexJwt(accountId = "acct_free_999")
        val sse = """
            event: codex.rate_limits
            data:

            data: {"type":"response.output_text.delta","delta":"pong"}

            data: {"type":"response.done","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"pong"}]}]}}

        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))

        val model = ResponsesModel(
            baseUrl = server.url("/backend-api/codex").toString(),
            token = object : com.wangzan101.mika.core.model.BearerToken {
                override suspend fun get(fresh: Boolean) = access
            },
            model = "gpt-5.4",
            capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true),
            http = http,
            reasoningEffort = "medium",
            codexAccount = true,
        )
        val reply = model.complete("", listOf(Message(Role.User, listOf(Part.Text("ping")), Author.User)), emptyList())
        assertEquals(listOf(Part.Text("pong")), reply.parts)
        val req = server.takeRequest()
        assertEquals("/backend-api/codex/responses", req.path)
        assertEquals("Bearer $access", req.getHeader("Authorization"))
        assertEquals("acct_free_999", req.getHeader("chatgpt-account-id"))
        assertEquals("responses=experimental", req.getHeader("OpenAI-Beta"))
        assertEquals("pi", req.getHeader("originator"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertFalse(body["instructions"]!!.jsonPrimitive.content.isBlank())
        assertEquals("false", body["store"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("auto", body["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }
}
