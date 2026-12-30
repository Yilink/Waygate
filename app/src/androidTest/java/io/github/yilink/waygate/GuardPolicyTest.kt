package io.github.yilink.waygate

import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuardPolicyTest {

    @Test
    fun linkUnwrapperUnwrapsKnownWarningPagesAndIgnoresOAuth() {
        val coolapk = JumpLinkUnwrapper.unwrap("https://www.coolapk.com/link?url=https%3A%2F%2Fgithub.com%2FYilink")
        assertNotNull(coolapk)
        assertEquals("https://github.com/Yilink", coolapk?.unwrappedUrl)

        val oauth = JumpLinkUnwrapper.unwrap("https://accounts.example.com/oauth?url=https%3A%2F%2Fapp.example.com")
        assertNull(oauth)

        val embedded = JumpLinkUnwrapper.extractEmbeddedWebUrl(
            "mibrowser://home?origin=contentextension&web_url=https%3A%2F%2Fexample.com%2Farticle"
        )
        assertEquals("https://example.com/article", embedded)
    }

    @Test
    fun chooserUnwrapperPreservesUriFlagsAndSkipsShare() {
        val innerView = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://demo.provider/doc.pdf"), "application/pdf")
        }
        val chooser = Intent.createChooser(innerView, null).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val unwrapped = JumpChooserUnwrapper.unwrapViewChooserIntent(chooser)
        assertNotNull(unwrapped)
        assertEquals(Intent.ACTION_VIEW, unwrapped?.action)
        assertEquals("application/pdf", unwrapped?.type)
        assertTrue((unwrapped!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        val shareChooser = Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain" }, null)
        assertNull(JumpChooserUnwrapper.unwrapViewChooserIntent(shareChooser))
    }

    @Test
    fun askSecretValidationRejectsForgedRequests() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        GuardStore.saveSystemReceipt(
            context = ctx,
            askSecret = "boot-secret-12345",
            resolveOk = true,
            executeOk = true,
            queryOk = true
        )
        assertTrue(GuardStore.verifyAskSecret(ctx, "boot-secret-12345"))
        assertFalse(GuardStore.verifyAskSecret(ctx, "forged-secret"))
        assertFalse(GuardStore.verifyAskSecret(ctx, ""))
        assertFalse(GuardStore.verifyAskSecret(ctx, null))

        val caps = GuardStore.getHookCapabilities(ctx)
        assertTrue(caps.activeSinceBoot)
        assertTrue(caps.resolveActivityHooked)
        assertFalse(caps.isDegraded)
    }
}
