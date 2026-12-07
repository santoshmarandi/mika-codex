package com.wangzan101.mika.core.model.oauth

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

data class CodexAttempt(
    val state: String,
    val verifier: String,
    val redirectUri: String = CodexAuth.REDIRECT_URI,
) {
    val challenge: String get() = Pkce.challenge(verifier)
}

/**
 * OpenAI Codex (ChatGPT OAuth) authentication used by dsh-go / pi-ai.
 *
 * Uses the public Codex OAuth client (`app_EMoamEEZ73f0CkXaXp7hrann`) with PKCE S256
 * against `https://auth.openai.com/oauth/authorize` and `https://auth.openai.com/oauth/token`,
 * supporting Free, Go, Plus, and Pro ChatGPT plans via `https://chatgpt.com/backend-api/codex/responses`.
 *
 * Supports:
 * 1. Loopback browser callback on `http://localhost:1455/auth/callback`
 * 2. Manual paste of the redirect URL or authorization code if loopback cannot receive it
 * 3. Device code sign-in at `https://auth.openai.com/codex/device`
 */
class CodexAuth(
    private val http: OkHttpClient,
    private val issuer: String = ISSUER,
    private val clientId: String = CLIENT_ID,
    private val issuerHosts: Set<String> = setOf(HOST),
    private val callbackPort: Int = CALLBACK_PORT,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun newAttempt(redirectUri: String = REDIRECT_URI): CodexAttempt {
        val stateBytes = ByteArray(16).also(random::nextBytes)
        val state = stateBytes.joinToString("") { "%02x".format(it) }
        return CodexAttempt(state = state, verifier = Pkce.verifier(), redirectUri = redirectUri)
    }

    fun authorizeUrl(attempt: CodexAttempt): String {
        val base = issuer.trimEnd('/') + "/oauth/authorize"
        OauthUrls.check(base, issuerHosts)
        return base.toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", attempt.redirectUri)
            .addQueryParameter("scope", SCOPE)
            .addQueryParameter("code_challenge", attempt.challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", attempt.state)
            .addQueryParameter("id_token_add_organizations", "true")
            .addQueryParameter("codex_cli_simplified_flow", "true")
            .addQueryParameter("originator", ORIGINATOR)
            .build()
            .toString()
    }

    fun accepts(params: Map<String, String>, attempt: CodexAttempt): Boolean =
        params["state"] == attempt.state

    fun readCallback(params: Map<String, String>, attempt: CodexAttempt): String {
        if (params["state"] != attempt.state) {
            throw AccountSignInException(AccountSignInFailure.Rejected, "state_mismatch")
        }
        params["error"]?.takeIf { it.isNotBlank() }?.let { err ->
            val reason = if (err == "access_denied") AccountSignInFailure.Denied else AccountSignInFailure.Rejected
            throw AccountSignInException(reason, err.take(40))
        }
        return params["code"]?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "missing_code")
    }

    suspend fun signIn(
        openBrowser: (String) -> Unit,
        page: (AccountSignInException?) -> String,
        manualInput: (suspend () -> String)? = null,
        timeoutMs: Long = 5 * 60_000L,
        finishTimeoutMs: Long = 20_000L,
    ): AccountSession {
        val attempt = newAttempt(REDIRECT_URI)
        val cb = runCatching { LoopbackCallback.open(callbackPort) }.getOrNull()
        if (cb == null && manualInput == null) {
            throw AccountSignInException(AccountSignInFailure.Network, "port_$callbackPort")
        }
        return try {
            openBrowser(authorizeUrl(attempt))
            val session = coroutineScope {
                val callbackResult = CompletableDeferred<Result<AccountSession>>()
                val pasteResult = CompletableDeferred<String>()
                val cbJob = if (cb != null) {
                    launch {
                        val awaited = cb.await(timeoutMs, { accepts(it, attempt) }) { params ->
                            val r = finishExchange(finishTimeoutMs) {
                                val code = readCallback(params, attempt)
                                exchangeCode(code, attempt.verifier, attempt.redirectUri)
                            }
                            callbackResult.complete(r)
                            page(r.exceptionOrNull() as? AccountSignInException)
                        }
                        if (awaited == null && !callbackResult.isCompleted) {
                            callbackResult.complete(Result.failure(AccountSignInException(AccountSignInFailure.TimedOut)))
                        }
                    }
                } else null
                val pasteJob = if (manualInput != null) {
                    launch {
                        val raw = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { manualInput() }
                        if (raw != null) pasteResult.complete(raw)
                        else pasteResult.completeExceptionally(AccountSignInException(AccountSignInFailure.TimedOut))
                    }
                } else null

                try {
                    select<AccountSession> {
                        if (cbJob != null) {
                            callbackResult.onAwait { res -> res.getOrThrow() }
                        }
                        if (pasteJob != null) {
                            pasteResult.onAwait { raw ->
                                val parsed = parseAuthorizationInput(raw)
                                if (parsed.state != null && parsed.state != attempt.state) {
                                    throw AccountSignInException(AccountSignInFailure.Rejected, "state_mismatch")
                                }
                                val code = parsed.code?.takeIf { it.isNotBlank() }
                                    ?: throw AccountSignInException(AccountSignInFailure.Rejected, "missing_code")
                                exchangeCode(code, attempt.verifier, attempt.redirectUri)
                            }
                        }
                    }
                } finally {
                    cbJob?.cancel()
                    pasteJob?.cancel()
                }
            }
            session
        } finally {
            cb?.close()
        }
    }

    suspend fun signInWithDeviceCode(
        openBrowser: (String) -> Unit,
        onChallenge: (DeviceChallenge) -> Unit,
        sleep: suspend (Long) -> Unit = ::oauthSleep,
        clock: () -> Long = now,
    ): AccountSession {
        val userCodeUrl = OauthUrls.check(issuer.trimEnd('/') + "/api/accounts/deviceauth/usercode", issuerHosts)
        val deviceTokenUrl = OauthUrls.check(issuer.trimEnd('/') + "/api/accounts/deviceauth/token", issuerHosts)
        val startBody = buildJsonObject { put("client_id", clientId) }.toString().toRequestBody(JSON_TYPE)
        val startRaw = try {
            HttpSupport.execute(http, Request.Builder().url(userCodeUrl).header("Accept", "application/json").post(startBody).build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw AccountSignInException(AccountSignInFailure.Network, e.message?.take(40), e)
        }
        if (startRaw.status != 200) {
            throw AccountSignInException(
                if (startRaw.status in 500..599 || startRaw.status == 429) AccountSignInFailure.Network else AccountSignInFailure.Rejected,
                "http_${startRaw.status}",
            )
        }
        val startObj = jsonObject(startRaw.body) ?: throw AccountSignInException(AccountSignInFailure.Rejected, "bad_device_response")
        val deviceAuthId = startObj.str("device_auth_id")?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_device_auth_id")
        val userCode = startObj.str("user_code")?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_user_code")
        val intervalSec = ((startObj["interval"] as? JsonPrimitive)?.let {
            it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull()
        } ?: 5L).coerceAtLeast(1L)

        val verifyUrl = issuer.trimEnd('/') + "/codex/device"
        onChallenge(DeviceChallenge(userCode, verifyUrl, null, DEVICE_CODE_TIMEOUT_SEC, intervalSec))
        openBrowser(verifyUrl)

        val deadline = clock() + DEVICE_CODE_TIMEOUT_SEC * 1000L
        var intervalMs = intervalSec * 1000L
        var failures = 0
        while (clock() < deadline) {
            val pollBody = buildJsonObject {
                put("device_auth_id", deviceAuthId)
                put("user_code", userCode)
            }.toString().toRequestBody(JSON_TYPE)
            val pollRaw = try {
                HttpSupport.execute(http, Request.Builder().url(deviceTokenUrl).header("Accept", "application/json").post(pollBody).build())
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError) {
                if (++failures >= 3) throw AccountSignInException(AccountSignInFailure.Network, cause = e)
                sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                continue
            }
            failures = 0
            if (pollRaw.status == 200) {
                val ok = jsonObject(pollRaw.body) ?: throw AccountSignInException(AccountSignInFailure.Rejected, "bad_device_token")
                val authCode = ok.str("authorization_code")?.takeIf { it.isNotBlank() }
                    ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_authorization_code")
                val codeVerifier = ok.str("code_verifier")?.takeIf { it.isNotBlank() }
                    ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_code_verifier")
                return exchangeCode(authCode, codeVerifier, DEVICE_REDIRECT_URI)
            }
            if (pollRaw.status == 403 || pollRaw.status == 404) {
                sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                continue
            }
            val errObj = jsonObject(pollRaw.body)
            val errCode = (errObj?.get("error") as? JsonObject)?.str("code") ?: errObj?.str("error")
            when (errCode) {
                "deviceauth_authorization_pending", "authorization_pending" -> {
                    sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                }
                "slow_down" -> {
                    intervalMs += 5_000L
                    sleep(intervalMs.coerceAtMost((deadline - clock()).coerceAtLeast(0)))
                }
                "access_denied", "authorization_denied" -> throw AccountSignInException(AccountSignInFailure.Denied, errCode)
                "expired_token" -> throw AccountSignInException(AccountSignInFailure.Expired, errCode)
                else -> throw AccountSignInException(AccountSignInFailure.Rejected, errCode ?: "http_${pollRaw.status}")
            }
        }
        throw AccountSignInException(AccountSignInFailure.TimedOut, "expired")
    }

    suspend fun exchangeCode(code: String, verifier: String, redirectUri: String): AccountSession {
        val tokenEndpoint = issuer.trimEnd('/') + "/oauth/token"
        val url = OauthUrls.check(tokenEndpoint, issuerHosts)
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("code", code)
            .add("code_verifier", verifier)
            .add("redirect_uri", redirectUri)
            .build()
        val raw = try {
            HttpSupport.execute(
                http,
                Request.Builder().url(url).header("Accept", "application/json").post(form).build(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw AccountSignInException(AccountSignInFailure.Network, "http", e)
        }
        if (raw.status in 500..599) throw AccountSignInException(AccountSignInFailure.Network, "http_${raw.status}")
        val root = jsonObject(raw.body)
        if (raw.status != 200 || root == null) {
            val err = root?.let { (it["error"] as? JsonObject)?.str("code") ?: it.str("error") } ?: "http_${raw.status}"
            val reason = when (err) {
                "access_denied" -> AccountSignInFailure.Denied
                "invalid_grant" -> AccountSignInFailure.Expired
                else -> AccountSignInFailure.Rejected
            }
            throw AccountSignInException(reason, err)
        }
        val access = root.str("access_token")?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_access_token")
        val refresh = root.str("refresh_token").orEmpty()
        val idToken = root.str("id_token")
        val expiresIn = (root["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: 3600L
        val scopes = root.str("scope")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        val accountId = extractAccountId(access, idToken)
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_account_id")
        val label = extractLabel(access, idToken)
        return AccountSession(
            provider = PROVIDER,
            accountId = accountId,
            label = label,
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = now() + expiresIn * 1000L,
            scopes = scopes,
            apiBase = API_BASE,
            clientId = clientId,
            issuer = issuer.trimEnd('/'),
            tokenUrl = tokenEndpoint,
        )
    }

    suspend fun refresh(session: AccountSession): OauthTokenResult {
        if (session.refreshToken.isEmpty()) return OauthTokenResult.Rejected("no_refresh_token", terminal = true)
        val baseIssuer = session.issuer.ifBlank { issuer }.trimEnd('/')
        val tokenEndpoint = session.tokenUrl.ifBlank { "$baseIssuer/oauth/token" }
        val url = try {
            OauthUrls.check(tokenEndpoint, issuerHosts)
        } catch (e: AccountSignInException) {
            return OauthTokenResult.Rejected(e.code ?: "host", terminal = true)
        }
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", session.refreshToken)
            .add("client_id", session.clientId.ifBlank { clientId })
            .build()
        val raw = try {
            HttpSupport.execute(
                http,
                Request.Builder().url(url).header("Accept", "application/json").post(form).build(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            return OauthTokenResult.Failed(e)
        }
        if (raw.status in 500..599) return OauthTokenResult.Failed(ModelError.Server(raw.status))
        val root = jsonObject(raw.body)
        val err = root?.let { (it["error"] as? JsonObject)?.str("code") ?: it.str("error") }
        if (raw.status != 200 || err != null || root == null) {
            val code = err ?: "http_${raw.status}"
            return OauthTokenResult.Rejected(code, terminal = code in TERMINAL_REFRESH || raw.status == 401)
        }
        val access = root.str("access_token")?.takeIf { it.isNotBlank() }
            ?: return OauthTokenResult.Rejected("no_access_token", terminal = false)
        val expiresIn = (root["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: 3600L
        return OauthTokenResult.Ok(
            OauthTokens(
                accessToken = access,
                refreshToken = root.str("refresh_token"),
                idToken = root.str("id_token"),
                expiresInSec = expiresIn,
                scopes = root.str("scope")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
                apiBase = API_BASE,
            ),
        )
    }

    private suspend fun finishExchange(timeoutMs: Long, block: suspend () -> AccountSession): Result<AccountSession> = try {
        Result.success(withTimeout(timeoutMs) { block() })
    } catch (e: TimeoutCancellationException) {
        Result.failure(AccountSignInException(AccountSignInFailure.Network, "timeout", e))
    } catch (e: CancellationException) {
        throw e
    } catch (e: AccountSignInException) {
        Result.failure(e)
    } catch (e: Exception) {
        Result.failure(AccountSignInException(AccountSignInFailure.Network, cause = e))
    }

    private fun jsonObject(body: String): JsonObject? =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    data class ParsedAuthInput(val code: String? = null, val state: String? = null)

    companion object {
        const val PROVIDER = "openai-codex"
        const val HOST = "auth.openai.com"
        const val ISSUER = "https://auth.openai.com"
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val REDIRECT_URI = "http://localhost:1455/auth/callback"
        const val CALLBACK_PORT = 1455
        const val SCOPE = "openid profile email offline_access"
        const val ORIGINATOR = "pi"
        const val CLIENT_VERSION = "0.165.0"
        const val DEVICE_REDIRECT_URI = "https://auth.openai.com/deviceauth/callback"
        const val API_BASE = "https://chatgpt.com/backend-api/codex"
        const val USAGE_URL = "https://chatgpt.com/settings/usage"
        private const val DEVICE_CODE_TIMEOUT_SEC = 15 * 60L
        private const val AUTH_CLAIM = "https://api.openai.com/auth"
        private const val PROFILE_CLAIM = "https://api.openai.com/profile"
        private val JSON_TYPE = "application/json".toMediaType()
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Fallback models if the live `/codex/models` catalog cannot be fetched. */
        val DEFAULT_MODELS: List<ListedModel> = listOf(
            ListedModel("gpt-5.4", "GPT-5.4", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("none", "low", "medium", "high", "xhigh")),
            ListedModel("gpt-5.3-codex", "GPT-5.3 Codex", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh")),
            ListedModel("gpt-5.2-codex", "GPT-5.2 Codex", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh")),
            ListedModel("gpt-5.2", "GPT-5.2", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("none", "low", "medium", "high", "xhigh")),
            ListedModel("gpt-5.1-codex-max", "GPT-5.1 Codex Max", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh")),
            ListedModel("gpt-5.1-codex", "GPT-5.1 Codex", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high")),
            ListedModel("gpt-5.1-codex-mini", "GPT-5.1 Codex Mini", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high")),
            ListedModel("gpt-5.1", "GPT-5.1", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("none", "low", "medium", "high")),
            ListedModel("gpt-5-codex", "GPT-5 Codex", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high")),
            ListedModel("gpt-5", "GPT-5", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("minimal", "low", "medium", "high")),
            ListedModel("gpt-6-luna", "GPT-6 Luna", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")),
            ListedModel("gpt-6-sol", "GPT-6 Sol", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")),
            ListedModel("gpt-5.6-luna", "GPT-5.6 Luna", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh", "max")),
            ListedModel("gpt-5.6-sol", "GPT-5.6 Sol", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh", "max")),
            ListedModel("gpt-5.5", "GPT-5.5", toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true,
                reasoningEfforts = listOf("low", "medium", "high", "xhigh")),
        )

        fun parseAuthorizationInput(input: String): ParsedAuthInput {
            val value = input.trim()
            if (value.isEmpty()) return ParsedAuthInput()
            runCatching { value.toHttpUrl() }.getOrNull()?.let { url ->
                return ParsedAuthInput(
                    code = url.queryParameter("code"),
                    state = url.queryParameter("state"),
                )
            }
            if ('#' in value) {
                val (code, state) = value.split('#', limit = 2)
                return ParsedAuthInput(code = code.trim(), state = state.trim())
            }
            if ("code=" in value) {
                val params = LoopbackCallback.parseQuery(value.removePrefix("?"))
                return ParsedAuthInput(code = params["code"], state = params["state"])
            }
            return ParsedAuthInput(code = value)
        }

        fun jwtClaims(token: String?): JsonObject? {
            val payload = token?.split('.')?.getOrNull(1) ?: return null
            val bytes = runCatching { Base64.getUrlDecoder().decode(payload.trimEnd('=')) }.getOrNull() ?: return null
            return runCatching { JSON.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject }.getOrNull()
        }

        fun extractAccountId(accessToken: String?, idToken: String? = null): String? {
            for (token in listOfNotNull(accessToken, idToken)) {
                val claims = jwtClaims(token) ?: continue
                val id = (claims[AUTH_CLAIM] as? JsonObject)?.str("chatgpt_account_id")?.takeIf { it.isNotBlank() }
                if (id != null) return id
            }
            return null
        }

        fun extractLabel(accessToken: String?, idToken: String? = null): String {
            for (token in listOfNotNull(idToken, accessToken)) {
                val claims = jwtClaims(token) ?: continue
                val email = (claims[PROFILE_CLAIM] as? JsonObject)?.str("email") ?: claims.str("email")
                if (!email.isNullOrBlank()) return email
            }
            for (token in listOfNotNull(accessToken, idToken)) {
                val claims = jwtClaims(token) ?: continue
                val plan = (claims[AUTH_CLAIM] as? JsonObject)?.str("chatgpt_plan_type")?.takeIf { it.isNotBlank() }
                if (plan != null) return "ChatGPT ${plan.replaceFirstChar { it.uppercase() }}"
            }
            return ""
        }
    }
}
