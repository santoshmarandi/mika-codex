package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.oauth.AccountSession
import com.wangzan101.mika.core.model.oauth.CodexAuth
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class CodexProviderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val caps = Capabilities(toolCalls = true, vision = true, contextTokens = 272_000, reasoning = true)

    private fun store(lister: suspend (ProviderConfig.Kind, String, String?, Map<String, String>) -> ModelListResult = { _, _, _, _ ->
        ModelListResult.Ok(emptyList())
    }) = ProviderStore(tmp.root, AesGcmKeyCipher { key }, modelLister = lister)

    @Test fun codexSessionIsEncryptedListedAndBuildsModel() = runTest {
        val calls = mutableListOf<Triple<ProviderConfig.Kind, String, String?>>()
        val s = store { kind, url, token, _ ->
            calls += Triple(kind, url, token)
            ModelListResult.Ok(listOf(ListedModel("gpt-5.4")))
        }
        val session = AccountSession(
            provider = CodexAuth.PROVIDER,
            accountId = "acct_free_1",
            label = "free@example.com",
            accessToken = "codex-access-SECRET",
            refreshToken = "codex-refresh-SECRET",
            expiresAtMs = System.currentTimeMillis() + 3_600_000,
            apiBase = CodexAuth.API_BASE,
            clientId = CodexAuth.CLIENT_ID,
            issuer = CodexAuth.ISSUER,
        )
        val p = s.connectAccount(session, listOf(ListedModel("gpt-5.4")))
        assertEquals(ProviderConfig.Kind.ChatGptCodex, p.kind)
        assertEquals(ProviderStore.CHATGPT_CODEX_NAME, p.name)
        assertEquals(CodexAuth.API_BASE, p.baseUrl)
        assertEquals(session, s.accountSession(p.id))
        tmp.root.walk().filter(File::isFile).forEach { f ->
            assertFalse(f.name, f.readText().contains("SECRET"))
        }
        s.listModels(p)
        assertEquals(Triple(ProviderConfig.Kind.ChatGptCodex, CodexAuth.API_BASE, "codex-access-SECRET"), calls.single())
        assertTrue(s.use(ModelRole.Main, p.id, "gpt-5.4", caps))
        assertNotNull(s.modelFor(ModelRole.Main))
        s.signOutAccount(p.id)
        assertFalse(s.accountSession(p.id)!!.signedIn)
        assertEquals("free@example.com", s.accountSession(p.id)!!.label)
    }
}
