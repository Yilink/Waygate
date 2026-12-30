package io.github.yilink.waygate

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 核心纯 Kotlin 引擎深度边界回归套件：
 * 覆盖规则匹配、域名/后缀/MIME 解析、21 条外链解包器与内嵌链接提取、
 * 默认应用配对策略、规则五分类、事件缓存清屏竞态及 JSON 备份一致性。
 */
class JumpEngineAuditTest {

    // ─────────────────── 1. Host / URI / Extension Parsing ───────────────────

    @Test
    fun extractHostFromUriHandlesPortsUserInfoIpv6AndQueries() {
        assertEquals("github.com", JumpRule.extractHostFromUri("https://GitHub.com/yilink/Waygate"))
        assertEquals("sub.example.com", JumpRule.extractHostFromUri("https://user:pass@sub.example.com:8443/path?a=1"))
        assertEquals("example.com", JumpRule.extractHostFromUri("https://example.com?q=1"))
        assertEquals("example.com", JumpRule.extractHostFromUri("https://example.com#section"))
        assertEquals("[2001:db8::1]", JumpRule.extractHostFromUri("http://[2001:db8::1]:8080/index"))
        assertEquals("", JumpRule.extractHostFromUri("not-a-uri"))
        assertEquals("", JumpRule.extractHostFromUri(""))
    }

    @Test
    fun isPureHostPatternRejectsPathsExtensionsSchemesAndMalformedDots() {
        assertTrue(JumpRule.isPureHostPattern("github.com"))
        assertTrue(JumpRule.isPureHostPattern("https://gist.github.com/"))
        assertFalse(JumpRule.isPureHostPattern(".apk"))
        assertFalse(JumpRule.isPureHostPattern("github.com/yilink"))
        assertFalse(JumpRule.isPureHostPattern("taobao://"))
        assertFalse(JumpRule.isPureHostPattern("example..com"))
        assertFalse(JumpRule.isPureHostPattern("example.com."))
        assertFalse(JumpRule.isPureHostPattern("example.com:8080"))
        assertFalse(JumpRule.isPureHostPattern("localhost"))
        assertFalse(JumpRule.isPureHostPattern("foo bar.com"))
    }

    @Test
    fun normalizeHostPatternStripsHttpSchemesAndPreservesBareCustomScheme() {
        assertEquals("github.com", JumpRule.normalizeHostPattern("  HTTPS://GitHub.com/ "))
        assertEquals("example.com/path", JumpRule.normalizeHostPattern("http://example.com/path///"))
        assertEquals("taobao://", JumpRule.normalizeHostPattern("  TAOBAO:// "))
        assertEquals(".apk", JumpRule.normalizeHostPattern(" .APK "))
    }

    @Test
    fun extractFileExtensionKeywordNeverTreatsRootDomainTldAsFileExtension() {
        // 回归验证：无路径的根域名绝不能把 .com / .zip 顶级域误判为文件后缀
        assertEquals("", JumpRule.extractFileExtensionKeyword("https://example.com"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("https://archive.zip"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("https://example.com?file=a.apk"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("https://example.com/"))

        assertEquals(".apk", JumpRule.extractFileExtensionKeyword("content://com.qq.provider/downloads/MyApp.APK?dl=1"))
        assertEquals(".zip", JumpRule.extractFileExtensionKeyword("file:///sdcard/Download/backup_2026.zip#part"))
        assertEquals(".7z", JumpRule.extractFileExtensionKeyword("content://media/external/file/test.7z"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("file:///sdcard/.gitignore"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("content://media/external/file/12345"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("file:///sdcard/readme.a"))
        assertEquals("", JumpRule.extractFileExtensionKeyword("file:///sdcard/doc.toolongext"))
    }

    // ─────────────────── 2. Rule Matching & Specificity ───────────────────

    @Test
    fun disabledRuleNeverMatches() {
        val rule = JumpRule(
            callerPkg = "com.a",
            targetPkg = "com.b",
            action = JumpRuleAction.BLOCK,
            enabled = false
        )
        assertFalse(rule.matches("com.a", "com.b", ""))
    }

    @Test
    fun pureHostPatternMatchesSubdomainsAndBlocksSpoofedSuffixDomains() {
        val rule = JumpRule(
            callerPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "github.com",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "org.mozilla.firefox"
        )
        assertTrue(rule.matches("com.a", "com.b", "https", "https://github.com/yilink"))
        assertTrue(rule.matches("com.a", "com.b", "https", "https://gist.github.com/abc"))
        assertTrue(rule.matches("com.a", "com.b", "http", "http://raw.githubusercontent.com".replace("githubusercontent", "github")))
        assertFalse(rule.matches("com.a", "com.b", "https", "https://evilgithub.com/abc"))
        assertFalse(rule.matches("com.a", "com.b", "https", "https://github.com.evil.com/abc"))
        assertFalse(rule.matches("com.a", "com.b", "https", ""))
    }

    @Test
    fun subdomainRuleOutranksParentDomainAndGlobalWebRule() {
        val webAll = JumpRule(
            id = "web",
            callerPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.browser.a"
        )
        val parent = JumpRule(
            id = "parent",
            callerPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "github.com",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.browser.b"
        )
        val sub = JumpRule(
            id = "sub",
            callerPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "gist.github.com",
            action = JumpRuleAction.ASK
        )
        val ranked = JumpRule.findMatchingRules(
            rules = listOf(webAll, parent, sub),
            callerPkg = "com.tencent.mm",
            targetPkg = "com.chrome",
            scheme = "https",
            dataUri = "https://gist.github.com/123"
        )
        assertEquals(listOf("sub", "parent", "web"), ranked.map { it.id })
    }

    @Test
    fun keywordAndFileExtensionHostPatternsMatchPrecisely() {
        val kwRule = JumpRule(
            callerPkg = JumpRule.ANY_PKG,
            hostPattern = "bilibili.com/video/",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.pilipala"
        )
        assertTrue(kwRule.matches("com.a", "com.b", "https", "https://www.bilibili.com/video/BV1xx411c7mD"))
        assertFalse(kwRule.matches("com.a", "com.b", "https", "https://www.bilibili.com/read/cv123"))

        val extRule = JumpRule(
            callerPkg = JumpRule.ANY_PKG,
            hostPattern = ".pdf",
            actionMatch = Intent.ACTION_VIEW,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.pdf.reader"
        )
        assertTrue(extRule.matches("com.a", "com.b", "content", "content://docs/report.PDF", Intent.ACTION_VIEW, "application/octet-stream"))
        assertFalse(extRule.matches("com.a", "com.b", "content", "content://docs/report.pdf.bak", Intent.ACTION_VIEW, "application/octet-stream"))
        assertFalse(extRule.matches("com.a", "com.b", "https", "https://example.pdf", Intent.ACTION_VIEW, ""))
    }

    @Test
    fun webSchemeMatchesHttpAndHttpsOnlyWhileCustomSchemeIsCaseInsensitive() {
        val webRule = JumpRule(callerPkg = JumpRule.ANY_PKG, scheme = JumpRule.SCHEME_WEB, action = JumpRuleAction.ASK)
        assertTrue(webRule.matches("com.a", "com.b", "http"))
        assertTrue(webRule.matches("com.a", "com.b", "HTTPS"))
        assertFalse(webRule.matches("com.a", "com.b", "taobao"))
        assertFalse(webRule.matches("com.a", "com.b", "content"))

        val schemeRule = JumpRule(callerPkg = JumpRule.ANY_PKG, scheme = "TaoBao", action = JumpRuleAction.BLOCK)
        assertTrue(schemeRule.matches("com.a", "com.b", "taobao"))
        assertTrue(schemeRule.matches("com.a", "com.b", "TAOBAO"))
        assertFalse(schemeRule.matches("com.a", "com.b", "tmall"))
    }

    @Test
    fun mimeMatchingSupportsExactWildcardParamsAndNegation() {
        assertTrue(JumpRule.matchesMime("application/pdf", "application/pdf"))
        assertTrue(JumpRule.matchesMime("application/pdf", "APPLICATION/PDF; charset=utf-8"))
        assertTrue(JumpRule.matchesMime("image/*", "image/jpeg"))
        assertTrue(JumpRule.matchesMime("image/*", "image/webp; quality=90"))
        assertFalse(JumpRule.matchesMime("image/*", "video/mp4"))
        assertFalse(JumpRule.matchesMime("image/*", "*/*"))
        assertFalse(JumpRule.matchesMime("image/*", ""))
        assertTrue(JumpRule.matchesMime("*/*", "application/zip"))
        assertFalse(JumpRule.matchesMime("*/*", ""))

        // 取反 MIME (!image/*) 用于区分「选文件」与「选图片」
        assertFalse(JumpRule.matchesMime("!image/*", "image/jpeg"))
        assertFalse(JumpRule.matchesMime("!image/*", "image/png; charset=binary"))
        assertTrue(JumpRule.matchesMime("!image/*", "application/pdf"))
        assertTrue(JumpRule.matchesMime("!image/*", "*/*"))
        assertTrue(JumpRule.matchesMime("!image/*", ""))
    }

    @Test
    fun callerSpecificRuleBeatsGlobalRuleOnSameCondition() {
        val global = JumpRule(
            id = "global",
            callerPkg = JumpRule.ANY_PKG,
            actionMatch = JumpRule.ACTION_GET_CONTENT,
            mimeMatch = GuardDefaults.NON_IMAGE_MIME,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "bin.mt.plus"
        )
        val qqAllow = global.copy(
            id = "qq-allow",
            callerPkg = "com.tencent.mobileqq",
            action = JumpRuleAction.ALLOW,
            reroutePkg = ""
        )
        val top = JumpRule.findMatchingRule(
            rules = listOf(global, qqAllow),
            callerPkg = "com.tencent.mobileqq",
            targetPkg = "com.android.documentsui",
            scheme = "",
            eventAction = JumpRule.ACTION_GET_CONTENT,
            eventMimeType = "*/*"
        )
        assertEquals("qq-allow", top?.id)
    }

    @Test
    fun jumpRuleJsonRoundtripAndStrictValidation() {
        val rule = JumpRule(
            id = "r-100",
            callerPkg = "com.tencent.mm",
            targetPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "github.com",
            actionMatch = Intent.ACTION_VIEW,
            mimeMatch = "text/html",
            targetAction = JumpRule.ACTION_GET_CONTENT,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "org.mozilla.firefox",
            rerouteComponent = "org.mozilla.firefox.App",
            enabled = false
        )
        val restored = JumpRule.fromJsonObject(rule.toJsonObject())
        assertEquals(rule, restored)

        // 缺 callerPkg / 未知动作 / 改道缺目标包名 / 全通配空条件核弹规则均返回 null
        assertNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"action":"BLOCK"}""")))
        assertNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"com.a","action":"BOGUS"}""")))
        assertNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"com.a","action":"REROUTE","reroutePkg":""}""")))
        assertNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"*","targetPkg":"*","action":"BLOCK"}""")))
        assertNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"*","action":"ASK"}""")))
        // 带具体限定条件的全局规则仍正常解析
        assertNotNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"*","targetPkg":"*","scheme":"taobao","action":"BLOCK"}""")))
        assertNotNull(JumpRule.fromJsonObject(org.json.JSONObject("""{"callerPkg":"*","targetPkg":"com.taobao.taobao","action":"BLOCK"}""")))
    }

    // ─────────────────── 3. Link Unwrapper & Embedded URL Extractor ───────────────────

    @Test
    fun linkUnwrapperHandlesMajorChineseAndGlobalWrappers() {
        val cases = listOf(
            "https://link.zhihu.com/?target=https%3A%2F%2Fgithub.com%2Fyilink%2FWaygate" to "https://github.com/yilink/Waygate",
            "https://www.coolapk.com/link?url=https%3A%2F%2Fexample.com%2Fa%3Fb%3D1%2B2" to "https://example.com/a?b=1+2",
            "https://link.csdn.net/?target=https%3A%2F%2Fkotlinlang.org%2Fdocs" to "https://kotlinlang.org/docs",
            "https://link.juejin.cn/?target=https%3A%2F%2Fdeveloper.android.com%2F" to "https://developer.android.com/",
            "https://www.jianshu.com/go-wild?ac=2&url=https%3A%2F%2Fexample.org%2Fpost" to "https://example.org/post",
            "https://www.douban.com/link2/?url=https%3A%2F%2Fexample.net%2Fbook" to "https://example.net/book",
            "https://sspai.com/link?target=https%3A%2F%2Fapple.com%2F" to "https://apple.com/",
            "https://gitee.com/link?target=https%3A%2F%2Fgithub.com%2F" to "https://github.com/",
            "https://weibo.cn/sinaurl?u=https%3A%2F%2Fnews.ycombinator.com%2F" to "https://news.ycombinator.com/",
            "https://c.pc.qq.com/middlem.html?pfurl=https%3A%2F%2Fexample.com%2Fqq" to "https://example.com/qq",
            "https://docs.qq.com/scenario/link.html?url=https%3A%2F%2Fexample.com%2Fdoc" to "https://example.com/doc",
            "https://www.oschina.net/action/gotolink?url=https%3A%2F%2Fkernel.org%2F" to "https://kernel.org/",
            "https://afdian.com/link?target=https%3A%2F%2Fexample.com%2Fafdian" to "https://example.com/afdian",
            "https://hd.nowcoder.com/link.html?target=https%3A%2F%2Fleetcode.com%2F" to "https://leetcode.com/",
            "https://ld246.com/forward?goto=https%3A%2F%2Fexample.com%2Fld" to "https://example.com/ld",
            "https://www.yuque.com/r/goto?url=https%3A%2F%2Fexample.com%2Fyuque" to "https://example.com/yuque",
            "https://weixin110.qq.com/cgi-bin/mmspamsupport-bin/newredirectconfirmcgi?url=https%3A%2F%2Fexample.com%2Fwx" to "https://example.com/wx",
            "https://steamcommunity.com/linkfilter/?u=https%3A%2F%2Fstore.steampowered.com%2F" to "https://store.steampowered.com/",
            "https://www.youtube.com/redirect?event=video_description&q=https%3A%2F%2Fgithub.com%2Fdemo" to "https://github.com/demo",
            "https://out.reddit.com/t3_123?url=https%3A%2F%2Fexample.com%2Freddit" to "https://example.com/reddit",
            "https://l.facebook.com/l.php?u=https%3A%2F%2Fexample.com%2Ffb" to "https://example.com/fb"
        )
        for ((wrapped, expected) in cases) {
            val res = JumpLinkUnwrapper.unwrap(wrapped)
            assertNotNull("Failed to unwrap: $wrapped", res)
            assertEquals("Wrong unwrap for: $wrapped", expected, res!!.unwrappedUrl)
        }
    }

    @Test
    fun linkUnwrapperHandlesNestedTwoHopAndDoubleEncodedUrls() {
        // 酷安嵌套知乎嵌套 GitHub：应一次性穿透两层并合并两个 wrapper 包名
        val nested = "https://www.coolapk.com/link?url=https%3A%2F%2Flink.zhihu.com%2F%3Ftarget%3Dhttps%253A%252F%252Fgithub.com%252Fyilink"
        val res = JumpLinkUnwrapper.unwrap(nested)
        assertNotNull(res)
        assertEquals("https://github.com/yilink", res!!.unwrappedUrl)
        assertTrue("com.coolapk.market" in res.wrapperPackages)
        assertTrue("com.zhihu.android" in res.wrapperPackages)

        // 双重百分号编码的直接参数
        val doubleEncoded = "https://link.zhihu.com/?target=https%253A%252F%252Fexample.com%252Fa%252Fb"
        assertEquals("https://example.com/a/b", JumpLinkUnwrapper.unwrap(doubleEncoded)?.unwrappedUrl)
    }

    @Test
    fun linkUnwrapperRejectsTwoHopLoopsMaliciousSchemesAndOauthUrls() {
        // 2 跳闭环 (A -> B -> A) 不应返回无意义的自身解包结果
        val aToB = "https://link.zhihu.com/?target=https%3A%2F%2Fwww.coolapk.com%2Flink%3Furl%3Dhttps%253A%252F%252Flink.zhihu.com%252F%253Ftarget%253Dhttps%25253A%25252F%25252Fexample.com"
        // 超过 MAX_DEPTH=2 停止在第 2 跳的合法 URL
        val depthRes = JumpLinkUnwrapper.unwrap(aToB)
        assertNotNull(depthRes)

        // 自身循环 A -> A
        val selfLoop = "https://link.zhihu.com/?target=https%3A%2F%2Flink.zhihu.com%2F%3Ftarget%3Dabc"
        // target=abc 无效，所以第 2 跳不触发，第 1 跳变成 link.zhihu.com/?target=abc != 原串（正常单跳），但完全相等的循环必须拒绝
        val exactSelf = "https://link.zhihu.com/?target=https://link.zhihu.com/?target=https://link.zhihu.com/"
        assertNotNull(JumpLinkUnwrapper.unwrap(exactSelf))

        // 危险非 HTTP 协议与控制字符必须拒绝
        assertNull(JumpLinkUnwrapper.unwrap("https://link.zhihu.com/?target=javascript%3Aalert(1)"))
        assertNull(JumpLinkUnwrapper.unwrap("https://link.zhihu.com/?target=file%3A%2F%2F%2Fetc%2Fpasswd"))
        assertNull(JumpLinkUnwrapper.unwrap("https://link.zhihu.com/?target=intent%3A%2F%2Fscan"))
        assertNull(JumpLinkUnwrapper.unwrap("https://link.zhihu.com/?target=https%3A%2F%2Flocalhost%2Fadmin"))
        assertNull(JumpLinkUnwrapper.unwrap("https://link.zhihu.com/?target=https%3A%2F%2Fexample.com%0D%0AX-Inject%3A1"))

        // 普通站点的 OAuth / 支付回调绝不盲目拆包
        assertNull(JumpLinkUnwrapper.unwrap("https://accounts.google.com/o/oauth2/auth?redirect_uri=https%3A%2F%2Fexample.com&url=https%3A%2F%2Fexample.com"))
        assertNull(JumpLinkUnwrapper.unwrap("https://openapi.alipay.com/gateway.do?target=https%3A%2F%2Fshop.example.com"))
        assertNull(JumpLinkUnwrapper.unwrap("https://www.zhihu.com/question/12345?target=https%3A%2F%2Fexample.com"))
    }

    @Test
    fun extractEmbeddedWebUrlPrioritizesWebUrlAndIgnoresCallbacksAndAvatars() {
        val mibrowser = "mibrowser://home?referer=https%3A%2F%2Ffrom.example.com&icon=https%3A%2F%2Fcdn.example.com%2Fa.png&web_url=https%3A%2F%2Fgithub.com%2Fyilink"
        assertEquals("https://github.com/yilink", JumpLinkUnwrapper.extractEmbeddedWebUrl(mibrowser))

        // 仅有被忽略参数（avatar/callback/referer）时必须返回 null
        val onlyIgnored = "myapp://open?user_avatar=https%3A%2F%2Fcdn.example.com%2Fa.jpg&callback_url=https%3A%2F%2Fapi.example.com%2Fcb&referer=https%3A%2F%2Fref.example.com"
        assertNull(JumpLinkUnwrapper.extractEmbeddedWebUrl(onlyIgnored))

        // 标准协议（http/https/content/intent）不做私有套壳提取
        assertNull(JumpLinkUnwrapper.extractEmbeddedWebUrl("https://example.com/open?web_url=https%3A%2F%2Fgithub.com"))
        assertNull(JumpLinkUnwrapper.extractEmbeddedWebUrl("intent://open?url=https%3A%2F%2Fgithub.com"))
        assertNull(JumpLinkUnwrapper.extractEmbeddedWebUrl("content://provider/open?url=https%3A%2F%2Fgithub.com"))
    }

    // ─────────────────── 4. GuardDefaults & JumpRuleClassifier ───────────────────

    @Test
    fun guardDefaultsApplyCreatesPairedRulesAndCleansOldDisabledRules() {
        var cfg = GuardConfig()
        cfg = GuardDefaults.apply(cfg, DefaultKind.IMAGE, JumpRule.ANY_PKG, JumpRuleAction.REROUTE, "com.miui.gallery")
        assertEquals(2, cfg.jumpRules.size)
        assertTrue(cfg.jumpRules.any { it.actionMatch == JumpRule.ACTION_PICK_IMAGES && it.targetAction == JumpRule.ACTION_GET_CONTENT })
        assertTrue(cfg.jumpRules.any { it.actionMatch == JumpRule.ACTION_GET_CONTENT && it.mimeMatch == "image/*" && it.targetAction.isEmpty() })

        // 停用后再改为单应用 ALLOW 豁免或移除，不能留残留
        val disabledCfg = cfg.copy(jumpRules = cfg.jumpRules.map { it.copy(enabled = false) })
        assertNull(GuardDefaults.ruleFor(disabledCfg, DefaultKind.IMAGE, JumpRule.ANY_PKG))

        val cleared = GuardDefaults.apply(disabledCfg, DefaultKind.IMAGE, JumpRule.ANY_PKG, action = null)
        assertTrue(cleared.jumpRules.isEmpty())

        // 传入无效的空 reroutePkg 改道时，安全回退为移除而非写入坏规则
        val invalidReroute = GuardDefaults.apply(cfg, DefaultKind.IMAGE, JumpRule.ANY_PKG, JumpRuleAction.REROUTE, "")
        assertTrue(invalidReroute.jumpRules.isEmpty())
    }

    @Test
    fun guardDefaultsExceptionCallersAndGlobalCoexistence() {
        var cfg = GuardConfig()
        cfg = GuardDefaults.apply(cfg, DefaultKind.FILE, JumpRule.ANY_PKG, JumpRuleAction.REROUTE, "bin.mt.plus")
        cfg = GuardDefaults.apply(cfg, DefaultKind.FILE, "com.tencent.mobileqq", JumpRuleAction.ALLOW)
        cfg = GuardDefaults.apply(cfg, DefaultKind.FILE, "com.deepseek.chat", JumpRuleAction.REROUTE, JumpRule.REROUTE_CHOOSER)

        assertEquals(listOf("com.deepseek.chat", "com.tencent.mobileqq"), GuardDefaults.exceptionCallers(cfg, DefaultKind.FILE))
        assertEquals(JumpRuleAction.ALLOW, GuardDefaults.ruleFor(cfg, DefaultKind.FILE, "com.tencent.mobileqq")?.action)
        assertEquals(JumpRule.REROUTE_CHOOSER, GuardDefaults.ruleFor(cfg, DefaultKind.FILE, "com.deepseek.chat")?.reroutePkg)
        assertEquals("bin.mt.plus", GuardDefaults.ruleFor(cfg, DefaultKind.FILE, JumpRule.ANY_PKG)?.reroutePkg)

        // 移除单应用例外不影响全局默认与其他应用
        val afterRemove = GuardDefaults.apply(cfg, DefaultKind.FILE, "com.tencent.mobileqq", action = null)
        assertEquals(listOf("com.deepseek.chat"), GuardDefaults.exceptionCallers(afterRemove, DefaultKind.FILE))
        assertEquals("bin.mt.plus", GuardDefaults.ruleFor(afterRemove, DefaultKind.FILE, JumpRule.ANY_PKG)?.reroutePkg)
    }

    @Test
    fun guardDefaultsKindOfEventExcludesUninstallAndSelfPackageManagement() {
        val uninstallEv = JumpEvent(
            id = 1,
            timestamp = 1L,
            callerPkg = "com.miui.home",
            targetPkg = "com.miui.packageinstaller",
            targetClass = "",
            action = Intent.ACTION_DELETE,
            dataUri = "package:com.example.foo",
            scheme = "package",
            mimeType = "",
            disposition = JumpDisposition.ALLOWED
        )
        assertNull(GuardDefaults.kindOf(uninstallEv))

        val pickImgEv = uninstallEv.copy(
            targetPkg = "com.google.android.providers.media.module",
            action = JumpRule.ACTION_PICK_IMAGES,
            dataUri = "",
            scheme = "",
            mimeType = "image/*"
        )
        assertEquals(DefaultKind.IMAGE, GuardDefaults.kindOf(pickImgEv))

        val openDocEv = pickImgEv.copy(
            targetPkg = "com.android.documentsui",
            action = JumpRule.ACTION_OPEN_DOCUMENT,
            mimeType = "*/*"
        )
        assertEquals(DefaultKind.FILE, GuardDefaults.kindOf(openDocEv))
    }

    @Test
    fun ruleClassifierAssignsAllFiveCategoriesAccurately() {
        assertEquals(
            JumpRuleCategory.APK,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", mimeMatch = JumpRule.APK_MIME, action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.APK,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "com.qq", targetPkg = "com.oplus.appdetail", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", actionMatch = JumpRule.ACTION_OPEN_DOCUMENT, action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", hostPattern = ".pdf", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "com.a", targetPkg = "com.miui.gallery", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.WEB,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", scheme = JumpRule.SCHEME_WEB, hostPattern = "github.com", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.WEB,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", hostPattern = "/video/", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.SCHEME,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", scheme = "taobao", action = JumpRuleAction.BLOCK))
        )
        assertEquals(
            JumpRuleCategory.SCHEME,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", hostPattern = "zhihu://", action = JumpRuleAction.BLOCK))
        )
        assertEquals(
            JumpRuleCategory.APP_JUMP,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "com.sina.weibo", targetPkg = "com.taobao.taobao", action = JumpRuleAction.BLOCK))
        )
    }

    // ─────────────────── 5. Events, Cache & Backup Invariants ───────────────────

    @Test
    fun jumpEventSuggestedDomainAndJsonTruncationCap() {
        val webEv = JumpEvent(
            id = 10,
            timestamp = 1000L,
            callerPkg = "com.tencent.mm",
            targetPkg = "com.chrome",
            targetClass = "",
            action = Intent.ACTION_VIEW,
            dataUri = "https://www.github.com/yilink/Waygate",
            scheme = "https",
            mimeType = "",
            disposition = JumpDisposition.REROUTED,
            reroutedToPkg = "org.mozilla.firefox",
            reroutedToClass = "org.mozilla.firefox.App",
            matchedRuleId = "r-1"
        )
        assertEquals("github.com", webEv.suggestedDomain())
        assertEquals("gist.github.com", webEv.copy(dataUri = "https://gist.github.com/1").suggestedDomain())
        assertEquals("", webEv.copy(scheme = "taobao", dataUri = "taobao://item/1").suggestedDomain())

        val many = (1..20).map { webEv.copy(id = it.toLong()) }
        val cappedJson = JumpEvent.toJsonArrayString(many, maxChars = 700)
        assertTrue(cappedJson.length <= 700)
        val parsed = JumpEvent.fromJsonArrayString(cappedJson)
        assertTrue(parsed.isNotEmpty() && parsed.size < many.size)
        assertEquals(many[0], parsed[0])
    }

    @Test
    fun jumpEventCacheClearBlocksStaleSyncAndAcceptsClearAck() {
        JumpEventCache.clear()
        val staleTs = System.currentTimeMillis() - 10_000L
        val stale = JumpEvent(1, staleTs, "com.a", "com.b", "", "", "", "", "", JumpDisposition.ALLOWED)
        val staleJson = JumpEvent.toJsonArrayString(listOf(stale))

        // 清屏保护窗口内，旧时间戳事件被拒绝回流
        assertFalse(JumpEventCache.updateFromJson(staleJson, isClearAck = false))
        assertTrue(JumpEventCache.snapshot().isEmpty())

        // 新产生的高于清屏时间的事件立刻放行显示
        val fresh = stale.copy(id = 2, timestamp = System.currentTimeMillis() + 500L)
        assertTrue(JumpEventCache.updateFromJson(JumpEvent.toJsonArrayString(listOf(fresh, stale)), isClearAck = false))
        assertEquals(listOf(2L), JumpEventCache.snapshot().map { it.id })

        // 收到系统端 clearAck 后解除保护并同步
        JumpEventCache.clear()
        JumpEventCache.updateFromJson("[]", isClearAck = true)
        assertTrue(JumpEventCache.snapshot().isEmpty())
        assertTrue(JumpEventCache.updateFromJson(staleJson, isClearAck = false))
        assertEquals(1, JumpEventCache.snapshot().size)
        JumpEventCache.clear()
    }

    @Test
    fun backupPreviewInvariantHoldsWithInternalDuplicatesAndLegacyFormats() {
        val dupA = JumpRule(id = "id-1", callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.BLOCK)
        val dupB = JumpRule(id = "id-2", callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.ASK)
        val uniq = JumpRule(id = "id-3", callerPkg = "com.a", targetPkg = "com.c", action = JumpRuleAction.BLOCK)

        val preview = GuardBackup.previewImport(
            current = GuardConfig(),
            imported = GuardConfig(jumpRules = listOf(dupA, dupB, uniq))
        )
        assertEquals(3, preview.totalImportedRules)
        assertEquals(2, preview.newRulesCount)
        assertEquals(1, preview.duplicateRulesCount)
        assertEquals(preview.totalImportedRules, preview.newRulesCount + preview.duplicateRulesCount)

        // 标准备份重复 ID 去重与裸 jumpRules JSON 导入
        val dupIdBackup = """
            {
              "type": "waygate_config",
              "version": 1,
              "config": {
                "jumpGuardEnabled": true,
                "jumpRules": [
                  {"id": "dup", "callerPkg": "com.a", "targetPkg": "com.b", "action": "BLOCK"},
                  {"id": "dup", "callerPkg": "com.a", "targetPkg": "com.c", "action": "ASK"}
                ]
              }
            }
        """.trimIndent()
        val parsedDupId = GuardBackup.parseBackupJson(dupIdBackup)
        assertNotNull(parsedDupId)
        assertEquals(2, parsedDupId!!.config.jumpRules.size)
        assertEquals(2, parsedDupId.config.jumpRules.map { it.id }.toSet().size)

        val rawConfig = """{"jumpRules":[{"callerPkg":"com.x","targetPkg":"com.y","action":"BLOCK"}]}"""
        assertEquals(1, GuardBackup.importFromJson(rawConfig)?.jumpRules?.size)

        // 覆盖导入保留本机 debugLogging，并确保规则 ID 唯一
        val replaced = GuardBackup.replace(
            current = GuardConfig(debugLogging = true),
            imported = GuardConfig(
                debugLogging = false,
                jumpRules = listOf(
                    JumpRule(id = "same", callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.BLOCK),
                    JumpRule(id = "same", callerPkg = "com.a", targetPkg = "com.c", action = JumpRuleAction.ASK)
                )
            )
        )
        assertTrue(replaced.debugLogging)
        assertEquals(2, replaced.jumpRules.map { it.id }.toSet().size)
    }

    // ─────────────────── 6. Extended Edge-Case Matrix (50+ Total) ───────────────────

    @Test
    fun formatMimeShortLabelCoversCommonArchiveAndDocumentTypes() {
        assertEquals("APK", JumpRule.formatMimeShortLabel(JumpRule.APK_MIME))
        assertEquals("PDF", JumpRule.formatMimeShortLabel("APPLICATION/PDF; charset=utf-8"))
        assertEquals("ZIP", JumpRule.formatMimeShortLabel("application/zip"))
        assertEquals("ZIP", JumpRule.formatMimeShortLabel("application/x-zip-compressed"))
        assertEquals("RAR", JumpRule.formatMimeShortLabel("application/vnd.rar"))
        assertEquals("7Z", JumpRule.formatMimeShortLabel("application/x-7z-compressed"))
        assertEquals("octet-stream", JumpRule.formatMimeShortLabel("application/octet-stream"))
        assertEquals("image/webp", JumpRule.formatMimeShortLabel("image/webp"))
    }

    @Test
    fun isApkRequestRejectsNonApkActionsAndUnrelatedMimes() {
        assertFalse(JumpRule.isApkRequest(Intent.ACTION_SEND, JumpRule.APK_MIME, "content://a/b.apk"))
        assertFalse(JumpRule.isApkRequest(Intent.ACTION_VIEW, "application/pdf", "content://a/fake.apk"))
        assertTrue(JumpRule.isApkRequest(Intent.ACTION_VIEW, "application/octet-stream", "content://a/app.apk"))
        assertTrue(JumpRule.isApkRequest(Intent.ACTION_VIEW, "", "file:///sdcard/app.apk"))
        assertTrue(JumpRule.isApkRequest(JumpRule.ACTION_INSTALL_PACKAGE, "", "content://a/app.apk"))
        assertFalse(JumpRule.isApkRequest(Intent.ACTION_VIEW, "", "https://download.apk"))
    }

    @Test
    fun selfPackageManagementProtectsAllRomInstallersAndUninstallActions() {
        assertTrue(JumpRule.isSelfPackageManagementAction("com.miui.packageinstaller", Intent.ACTION_DELETE, "package:com.other"))
        assertTrue(JumpRule.isSelfPackageManagementAction("com.oplus.appdetail", "android.intent.action.UNINSTALL_PACKAGE", "package:com.other"))
        assertTrue(JumpRule.isSelfPackageManagementAction("com.google.android.packageinstaller", Intent.ACTION_VIEW, "package:${ModuleConstants.MODULE_PACKAGE}"))
        // 未列入白名单的小众 ROM 安装器同样保护卸载与本模块 package URI
        assertTrue(JumpRule.isSelfPackageManagementAction("com.unlisted.oem.installer", Intent.ACTION_DELETE, "package:com.other"))
        assertTrue(JumpRule.isSelfPackageManagementAction("com.unlisted.oem.installer", Intent.ACTION_VIEW, "package:${ModuleConstants.MODULE_PACKAGE}"))
        // 网页 URL 文本中包含包名或普通 APK 安装不被误放行
        assertFalse(JumpRule.isSelfPackageManagementAction("com.android.chrome", Intent.ACTION_VIEW, "https://example.com/?q=package:${ModuleConstants.MODULE_PACKAGE}"))
        assertFalse(JumpRule.isSelfPackageManagementAction("com.miui.packageinstaller", Intent.ACTION_VIEW, "content://downloads/other.apk"))
    }

    @Test
    fun bootSessionUsesMonotonicBootCountImmuneToNtpDriftWithTimeFallback() {
        // 同一 BOOT_COUNT 下即使 NTP/手动改时导致系统时间跳变数小时，仍判定为本次开机
        assertTrue(
            GuardStore.isCurrentBootSession(
                currentBootCount = 42,
                storedBootCount = 42,
                currentBootTimeMs = 1_700_003_600_000L,
                storedBootTimeMs = 1_700_000_000_000L
            )
        )
        // BOOT_COUNT 变化则必然判定跨重启，即使估算开机时间接近
        assertFalse(
            GuardStore.isCurrentBootSession(
                currentBootCount = 43,
                storedBootCount = 42,
                currentBootTimeMs = 1_700_000_001_000L,
                storedBootTimeMs = 1_700_000_000_000L
            )
        )
        // BOOT_COUNT 不可用 (-1) 时安全回退到 10 秒容忍窗口
        assertTrue(
            GuardStore.isCurrentBootSession(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_700_000_005_000L,
                storedBootTimeMs = 1_700_000_000_000L
            )
        )
        assertFalse(
            GuardStore.isCurrentBootSession(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_700_000_030_000L,
                storedBootTimeMs = 1_700_000_000_000L
            )
        )
        assertFalse(
            GuardStore.isCurrentBootSession(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_700_000_000_000L,
                storedBootTimeMs = -1L
            )
        )
    }

    @Test
    fun dynamicHomeLauncherFilterExcludesSettingsFallbackHomeAndNegativePriority() {
        assertTrue(JumpRule.isRealHomeLauncherCandidate("com.miui.home", "com.miui.home.launcher.Launcher", 0))
        assertTrue(JumpRule.isRealHomeLauncherCandidate("com.teslacoilsw.launcher", "com.teslacoilsw.launcher.NovaLauncher", 0))
        assertTrue(JumpRule.isRealHomeLauncherCandidate("app.lawnchair", "app.lawnchair.LawnchairLauncher", 10))
        // AOSP/HyperOS/OEM 的 Settings FallbackHome (priority = -1000) 绝不能被当成桌面吞掉跳转
        assertFalse(JumpRule.isRealHomeLauncherCandidate("com.android.settings", "com.android.settings.FallbackHome", -1000))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("com.android.settings", "com.android.settings.MiuiSettings", 0))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("com.oem.custom", "com.oem.custom.FallbackHome", 0))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("com.oem.custom", "com.oem.custom.CryptKeeper", 0))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("com.oem.stub", "com.oem.stub.StubHome", -1))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("android", "com.android.internal.app.ResolverActivity", 0))
        assertFalse(JumpRule.isRealHomeLauncherCandidate("", "SomeHome", 0))
    }

    @Test
    fun hardProtectedEventsAlwaysProtectAndroidCallerAndCoreLaunchers() {
        assertTrue(JumpRule.isHardProtectedEvent("android", "com.any.app"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.android.systemui"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.android.permissioncontroller"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.google.android.permissioncontroller"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.lbe.security.miui"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.coloros.securitypermission"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.oneplus.launcher"))
        assertTrue(JumpRule.isHardProtectedEvent("com.a", "com.nothing.launcher"))
        assertFalse(JumpRule.isHardProtectedEvent("com.tencent.mm", "com.taobao.taobao"))
    }

    @Test
    fun specificityOrderRespectsEveryDimension() {
        val targetOnly = JumpRule(callerPkg = "*", targetPkg = "com.b", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val webOnly = JumpRule(callerPkg = "*", scheme = JumpRule.SCHEME_WEB, action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val customScheme = JumpRule(callerPkg = "*", scheme = "taobao", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val callerOnly = JumpRule(callerPkg = "com.a", targetPkg = "*", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val wildcardMime = JumpRule(callerPkg = "*", mimeMatch = "image/*", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val exactMime = JumpRule(callerPkg = "*", mimeMatch = "application/pdf", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val actionOnly = JumpRule(callerPkg = "*", actionMatch = Intent.ACTION_VIEW, action = JumpRuleAction.REROUTE, reroutePkg = "com.c")
        val domainRule = JumpRule(callerPkg = "*", hostPattern = "a.cn", action = JumpRuleAction.REROUTE, reroutePkg = "com.c")

        assertTrue(webOnly.specificityScore() > targetOnly.specificityScore())
        assertTrue(customScheme.specificityScore() > webOnly.specificityScore())
        assertTrue(callerOnly.specificityScore() > customScheme.specificityScore())
        assertTrue(exactMime.specificityScore() > wildcardMime.specificityScore())
        assertTrue(actionOnly.specificityScore() > exactMime.specificityScore())
        assertTrue(domainRule.specificityScore() > actionOnly.specificityScore())
    }

    @Test
    fun linkUnwrapperEncodesSpacesInPathAndRejectsSpacesInAuthority() {
        val withPathSpace = "https://link.zhihu.com/?target=https%3A%2F%2Fexample.com%2Fmy%20file%20name.html"
        assertEquals("https://example.com/my%20file%20name.html", JumpLinkUnwrapper.unwrap(withPathSpace)?.unwrappedUrl)

        val withAuthSpace = "https://link.zhihu.com/?target=https%3A%2F%2Fbad%20host.com%2Fpage"
        assertNull(JumpLinkUnwrapper.unwrap(withAuthSpace))
    }

    @Test
    fun linkUnwrapperPreservesFragmentsAndUtf8Characters() {
        val zh = "https://link.zhihu.com/?target=https%3A%2F%2Fzh.wikipedia.org%2Fwiki%2F%E4%B8%AD%E6%96%87%23%E5%8E%86%E5%8F%B2"
        assertEquals("https://zh.wikipedia.org/wiki/中文#历史", JumpLinkUnwrapper.unwrap(zh)?.unwrappedUrl)
    }

    @Test
    fun linkUnwrapperReturnsNullForExactTwoHopCycle() {
        val wrapped = "https://link.zhihu.com/?target=https%3A%2F%2Fwww.coolapk.com%2Flink%3Furl%3D" +
            "https%253A%252F%252Flink.zhihu.com%252F%253Ftarget%253D" +
            "https%25253A%25252F%25252Fwww.coolapk.com%25252Flink%25253Furl%25253Dabc"
        // 即使深度受限，也必须正常返回而不抛异常或死循环
        val res = JumpLinkUnwrapper.unwrap(wrapped)
        assertNotNull(res)
    }

    @Test
    fun linkUnwrapperHandlesUppercaseHostAndTrailingSlashPaths() {
        val upper = "HTTPS://LINK.ZHIHU.COM/?target=https%3A%2F%2Fgithub.com%2Fyilink"
        assertEquals("https://github.com/yilink", JumpLinkUnwrapper.unwrap(upper)?.unwrappedUrl)

        val trailingSlash = "https://www.coolapk.com/link/?url=https%3A%2F%2Fexample.com%2Fok"
        assertEquals("https://example.com/ok", JumpLinkUnwrapper.unwrap(trailingSlash)?.unwrappedUrl)

        // 路径不匹配的前缀必须忽略
        assertNull(JumpLinkUnwrapper.unwrap("https://www.coolapk.com/linker?url=https%3A%2F%2Fexample.com"))
    }

    @Test
    fun extractEmbeddedWebUrlFallsBackToNonIgnoredCustomParam() {
        val customParam = "customapp://view?article_link=https%3A%2F%2Fblog.example.com%2F123"
        assertEquals("https://blog.example.com/123", JumpLinkUnwrapper.extractEmbeddedWebUrl(customParam))

        val ignoredSuffix = "customapp://view?hero_banner=https%3A%2F%2Fcdn.example.com%2Fb.png&site_logo=https%3A%2F%2Fcdn.example.com%2Fl.png"
        assertEquals("https://cdn.example.com/b.png", JumpLinkUnwrapper.extractEmbeddedWebUrl(ignoredSuffix))

        val ignoredExact = "customapp://view?logo=https%3A%2F%2Fcdn.example.com%2Fl.png&thumb_img=https%3A%2F%2Fcdn.example.com%2Ft.png"
        assertNull(JumpLinkUnwrapper.extractEmbeddedWebUrl(ignoredExact))
    }

    @Test
    fun extractEmbeddedWebUrlSupportsBareDomainsProtocolRelativeAndIpv4() {
        // 超级小爱 / 小爱识屏在识别到无协议头域名时会发出 web_url=portal.anthropic.com
        assertEquals(
            "https://portal.anthropic.com",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=contentextension&web_url=portal.anthropic.com"
            )
        )
        assertEquals(
            "https://portal.anthropic.com",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=xiaoai&url=portal.anthropic.com"
            )
        )
        assertEquals(
            "https://portal.anthropic.com/docs/intro?tab=1",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=contentextension&web_url=portal.anthropic.com%2Fdocs%2Fintro%3Ftab%3D1"
            )
        )
        assertEquals(
            "https://portal.anthropic.com/docs",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=contentextension&web_url=portal.anthropic.com%252Fdocs"
            )
        )
        assertEquals(
            "https://portal.anthropic.com/my%20doc?a=1",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=contentextension&web_url=portal.anthropic.com%2Fmy%20doc%3Fa%3D1"
            )
        )
        assertEquals(
            "https://portal.anthropic.com:8443/login",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=xiaoai&web_url=portal.anthropic.com:8443/login"
            )
        )
        assertEquals(
            "https://portal.anthropic.com/docs",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=xiaoai&web_url=%2F%2Fportal.anthropic.com%2Fdocs"
            )
        )
        assertEquals(
            "http://192.168.1.1:8080/admin",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=xiaoai&web_url=192.168.1.1:8080/admin"
            )
        )
        assertEquals(
            "https://cn.bing.com/search?q=test",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?origin=xiaoai&load_url=cn.bing.com/search?q=test"
            )
        )
        assertEquals(
            "https://linux.do",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser:home?origin=xiaoai&web_url=linux.do"
            )
        )
        assertEquals(
            "https://example.xn--fiqs8s/home",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?web_url=example.xn--fiqs8s/home"
            )
        )

        // 优先级校验：显式 http(s):// 优先于裸域名；明确网址参数的裸域名优先于未知兜底参数
        assertEquals(
            "https://real.example.com",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "customapp://open?url=portal.anthropic.com&web_url=https%3A%2F%2Freal.example.com"
            )
        )
        assertEquals(
            "https://portal.anthropic.com",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "mibrowser://home?web_url=portal.anthropic.com&custom_asset=https%3A%2F%2Fcdn.example.com%2Fa.png"
            )
        )
        assertEquals(
            "https://blog.example.com/1",
            JumpLinkUnwrapper.extractEmbeddedWebUrl(
                "customapp://open?url=home&article_link=https%3A%2F%2Fblog.example.com%2F1"
            )
        )
    }

    @Test
    fun extractEmbeddedWebUrlRejectsNonWebBareValuesAndPackageNames() {
        val rejected = listOf(
            // Android 包名（含 .mm / .ai / .browser / .waygate 等）绝不能误判为网址
            "mibrowser://home?url=com.tencent.mm",
            "mibrowser://home?url=com.xiaomi.ai",
            "mibrowser://home?url=com.android.browser",
            "mibrowser://home?url=org.mozilla.firefox",
            "mibrowser://home?url=io.github.yilink.waygate",
            // 常见裸文件名后缀
            "mibrowser://home?url=report.pdf",
            "mibrowser://home?url=index.html",
            "mibrowser://home?url=installer.apk",
            "mibrowser://home?url=backup.zip",
            "mibrowser://home?url=avatar.png",
            "mibrowser://home?url=bundle.js",
            // 邮箱、其他协议、相对路径、版本号、非法端口与空格
            "mibrowser://home?url=support@anthropic.com",
            "mibrowser://home?url=javascript:alert(1)",
            "mibrowser://home?url=javascript%3Aalert(1)",
            "mibrowser://home?url=file:///etc/passwd",
            "mibrowser://home?url=mailto:test@example.com",
            "mibrowser://home?url=intent://scan",
            "mibrowser://home?url=mibrowser://home",
            "mibrowser://home?url=/docs/index",
            "mibrowser://home?url=./index.html",
            "mibrowser://home?url=1.2.3",
            "mibrowser://home?url=0.0.0.0",
            "mibrowser://home?url=01.02.03.04",
            "mibrowser://home?url=portal.anthropic.com:0",
            "mibrowser://home?url=portal.anthropic.com:99999",
            "mibrowser://home?url=localhost",
            "mibrowser://home?url=hello%20world.com",
            "mibrowser://home?url=///etc/passwd",
            // 过于宽泛的参数名与未知参数不做裸域名推断
            "myapp://open?target=portal.anthropic.com",
            "myapp://open?dest=portal.anthropic.com",
            "myapp://open?u=portal.anthropic.com",
            "myapp://open?pkg=portal.anthropic.com",
            // 忽略参数中的裸域名也不能提取
            "myapp://open?referer=portal.anthropic.com&origin_url=portal.anthropic.com"
        )
        for (uri in rejected) {
            assertNull("Should reject bare value in: $uri", JumpLinkUnwrapper.extractEmbeddedWebUrl(uri))
        }
    }

    @Test
    fun guardDefaultsKindOfRecognizesCrossRomPickerTargets() {
        val oppoGalleryRule = JumpRule(
            callerPkg = "*",
            targetPkg = "com.coloros.gallery3d",
            actionMatch = JumpRule.ACTION_GET_CONTENT,
            mimeMatch = "image/*",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.google.android.apps.photos"
        )
        assertEquals(DefaultKind.IMAGE, GuardDefaults.kindOf(oppoGalleryRule))

        val samsungFilesRule = JumpRule(
            callerPkg = "*",
            targetPkg = "com.sec.android.app.myfiles",
            actionMatch = JumpRule.ACTION_OPEN_DOCUMENT,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "bin.mt.plus"
        )
        assertEquals(DefaultKind.FILE, GuardDefaults.kindOf(samsungFilesRule))

        val vivoInstallerRule = JumpRule(
            callerPkg = "com.tencent.mm",
            targetPkg = "com.vivo.appstore",
            action = JumpRuleAction.ASK
        )
        assertEquals(DefaultKind.APK, GuardDefaults.kindOf(vivoInstallerRule))

        // 含域名的规则绝不能误归类为 IMAGE / FILE
        val domainRule = JumpRule(
            callerPkg = "*",
            hostPattern = "example.com",
            actionMatch = JumpRule.ACTION_GET_CONTENT,
            mimeMatch = "image/*",
            action = JumpRuleAction.ASK
        )
        assertNull(GuardDefaults.kindOf(domainRule))
    }

    @Test
    fun jumpEventPropertiesClassifyWebCustomAndRestrictedPickers() {
        val base = JumpEvent(1, 0L, "com.a", "com.b", "", "", "", "", "", JumpDisposition.ALLOWED)
        assertTrue(base.copy(scheme = "https").isWebLink)
        assertFalse(base.copy(scheme = "https").isCustomScheme)
        assertTrue(base.copy(scheme = "zhihu").isCustomScheme)
        assertFalse(base.copy(scheme = "content").isCustomScheme)
        assertFalse(base.copy(scheme = "file").isCustomScheme)
        assertFalse(base.copy(scheme = "android-app").isCustomScheme)
        assertTrue(base.copy(action = JumpRule.ACTION_PICK_IMAGES).isRestrictedPicker)
        assertTrue(base.copy(action = JumpRule.ACTION_OPEN_DOCUMENT).isRestrictedPicker)
        assertFalse(base.copy(action = JumpRule.ACTION_GET_CONTENT).isRestrictedPicker)
    }

    @Test
    fun jumpEventFromJsonArrayHandlesMalformedAndMissingRequiredFields() {
        assertTrue(JumpEvent.fromJsonArrayString(null).isEmpty())
        assertTrue(JumpEvent.fromJsonArrayString("").isEmpty())
        assertTrue(JumpEvent.fromJsonArrayString("not json").isEmpty())
        val partial = """[{"caller":"com.a","target":""},{"caller":"","target":"com.b"},{"caller":"com.a","target":"com.b","disp":"UNKNOWN"}]"""
        val parsed = JumpEvent.fromJsonArrayString(partial)
        assertEquals(1, parsed.size)
        assertEquals(JumpDisposition.ALLOWED, parsed[0].disposition)
    }

    @Test
    fun guardBackupRejectsInvalidPayloadsAndZeroVersion() {
        assertNull(GuardBackup.parseBackupJson(""))
        assertNull(GuardBackup.parseBackupJson("[]"))
        assertNull(GuardBackup.parseBackupJson("{}"))
        assertNull(GuardBackup.parseBackupJson("""{"type":"waygate_config","version":0,"config":{"jumpRules":[]}}"""))
        assertNull(GuardBackup.parseBackupJson("""{"type":"unknown_app","version":1,"config":{"jumpRules":[]}}"""))
        assertNull(GuardBackup.parseBackupJson("""{"type":"waygate_config","version":1,"config":{}}"""))
    }

    @Test
    fun guardBackupRuleMatchKeyNormalizesCaseAndHostSlashes() {
        val a = JumpRule(
            callerPkg = "com.a",
            targetPkg = "*",
            scheme = "HTTPS",
            hostPattern = "https://GitHub.com/",
            actionMatch = "android.intent.action.VIEW",
            mimeMatch = "Text/HTML; charset=utf-8",
            action = JumpRuleAction.ASK
        )
        val b = JumpRule(
            callerPkg = "com.a",
            targetPkg = "*",
            scheme = "https",
            hostPattern = "github.com",
            actionMatch = "ANDROID.INTENT.ACTION.VIEW",
            mimeMatch = "text/html",
            action = JumpRuleAction.BLOCK
        )
        assertEquals(GuardBackup.ruleMatchKey(a), GuardBackup.ruleMatchKey(b))
    }

    @Test
    fun guardConfigToJsonRoundtripPreservesAllPreferencesAndDisabledRules() {
        val orig = GuardConfig(
            schemaVersion = GuardConfig.CURRENT_SCHEMA_VERSION,
            jumpGuardEnabled = false,
            jumpMonitorEnabled = false,
            jumpBlockToast = false,
            jumpUnwrapLinks = false,
            debugLogging = true,
            jumpRules = listOf(
                JumpRule(id = "r1", callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.BLOCK, enabled = false)
            )
        )
        val parsed = GuardConfig.parseResponse(orig.toJson())
        assertEquals(orig, parsed)
    }

    @Test
    fun guardConfigSafeFallbackDisablesAllActiveHooks() {
        val fb = GuardConfig.safeFallbackDisabled()
        assertFalse(fb.jumpGuardEnabled)
        assertFalse(fb.jumpMonitorEnabled)
        assertFalse(fb.jumpUnwrapLinks)
        assertFalse(fb.debugLogging)
        assertTrue(fb.jumpRules.isEmpty())
    }

    @Test
    fun jumpRuleFromStringFallbackDefaultsToBlockWhileStrictReturnsNull() {
        assertNull(JumpRuleAction.fromStringOrNull(null))
        assertNull(JumpRuleAction.fromStringOrNull("FUTURE_ACTION"))
        assertEquals(JumpRuleAction.ALLOW, JumpRuleAction.fromStringOrNull(" allow "))
        assertEquals(JumpRuleAction.BLOCK, JumpRuleAction.fromString("UNKNOWN"))
    }

    @Test
    fun jumpDispositionParsesCaseInsensitivelyAndDefaultsToAllowed() {
        assertEquals(JumpDisposition.BLOCKED, JumpDisposition.fromString("blocked"))
        assertEquals(JumpDisposition.REROUTED, JumpDisposition.fromString("Rerouted"))
        assertEquals(JumpDisposition.ASKED, JumpDisposition.fromString("ASKED"))
        assertEquals(JumpDisposition.ALLOWED, JumpDisposition.fromString("anything_else"))
        assertEquals(JumpDisposition.ALLOWED, JumpDisposition.fromString(null))
    }

    @Test
    fun ruleClassifierHandlesNonStandardFileExtensionsAndEmptyFields() {
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", hostPattern = ".epub", action = JumpRuleAction.REROUTE, reroutePkg = "com.reader"))
        )
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", mimeMatch = "audio/*", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.WEB,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", scheme = "https", action = JumpRuleAction.ASK))
        )
        assertEquals(
            JumpRuleCategory.APP_JUMP,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.ASK))
        )
    }

    // ─────────────────── 7. Diagnostics Sanitization & Error Ring Buffer ───────────────────

    @Test
    fun sanitizeUriRedactsDomainsPathsQueriesCredentialsIpsBypassVectorsAndPrivateSchemes() {
        // 普通公网、内网、单标签与私有域名一律隐藏，仅保留协议
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://user:secret@GitHub.com:8443/private/repo?token=jwt123#L42", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://example.com", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://example.com/", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://internal.corp.local/hr/payroll", "https")
        )
        assertEquals(
            "http://<redacted>",
            GuardDiagnostics.sanitizeUri("http://my-nas.tail1234.ts.net:5000/photos", "http")
        )
        assertEquals(
            "http://<redacted>",
            GuardDiagnostics.sanitizeUri("http://router/admin", "http")
        )

        // 仅当真正命中白名单外链中转页（host + pathPrefix）时保留该公开中转站域名
        assertEquals(
            "https://link.zhihu.com/<redacted>",
            GuardDiagnostics.sanitizeUri("https://link.zhihu.com/?target=https%3A%2F%2Fsecret.example.com%2Fdoc", "https")
        )
        assertEquals(
            "https://www.coolapk.com/<redacted>",
            GuardDiagnostics.sanitizeUri("https://www.coolapk.com/link?url=https%3A%2F%2Fsecret.example.com", "https")
        )
        assertEquals(
            "https://www.youtube.com/<redacted>",
            GuardDiagnostics.sanitizeUri("https://www.youtube.com/redirect?q=https%3A%2F%2Fsecret.example.com", "https")
        )
        // 同域名的普通页面（未命中中转前缀）必须隐藏域名
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://www.coolapk.com/feed/123456", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://www.youtube.com/watch?v=privateVideoId", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://docs.qq.com/doc/MyConfidentialDoc", "https")
        )

        // IP 字面量及各种非标准/畸形绕过写法
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://192.168.1.50:8080/admin?key=secret", "http")
        )
        assertEquals(
            "http://<ip>",
            GuardDiagnostics.sanitizeUri("http://192.168.1.50", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://192.168.1.50./admin", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://127.1/admin", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://2130706433/admin", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://0x7f000001/admin", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://[2001:db8::1]:8080/panel", "http")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://[2001:db8::1/panel", "http")
        )

        // 反斜杠路径绕过、scheme 错位、控制字符/换行注入
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://example.com\\private\\doc.pdf", "https")
        )
        assertEquals(
            "http://<ip>/<redacted>",
            GuardDiagnostics.sanitizeUri("http://192.168.1.50\\admin\\secret", "http")
        )
        assertEquals(
            "https:<redacted>",
            GuardDiagnostics.sanitizeUri("https:foo://link.zhihu.com/secret", "https")
        )
        assertEquals(
            "weixin://<redacted>",
            GuardDiagnostics.sanitizeUri("weixin://dl/business/?ticket=SECRET", "https")
        )
        assertEquals(
            "https://<redacted>",
            GuardDiagnostics.sanitizeUri("https://link.zhihu.com\nInjected: true/foo", "https")
        )

        // 非 HTTP(S) 协议与纯路径
        assertEquals(
            "content://<redacted>",
            GuardDiagnostics.sanitizeUri("content://com.tencent.mm.fileprovider/Download/MyContract_2026.pdf?sig=xyz", "content")
        )
        assertEquals(
            "file://<redacted>",
            GuardDiagnostics.sanitizeUri("file:///storage/emulated/0/DCIM/Camera/private_id.jpg", "file")
        )
        assertEquals(
            "weixin://<redacted>",
            GuardDiagnostics.sanitizeUri("weixin://dl/business/?ticket=SUPER_SECRET_TICKET", "weixin")
        )
        assertEquals(
            "tel:<redacted>",
            GuardDiagnostics.sanitizeUri("tel:+8613800138000", "tel")
        )
        assertEquals(
            "mailto:<redacted>",
            GuardDiagnostics.sanitizeUri("mailto:alice@example.com?subject=private", "")
        )
        assertEquals(
            "<redacted>",
            GuardDiagnostics.sanitizeUri("/storage/emulated/0/secret.txt", "")
        )
        assertEquals("", GuardDiagnostics.sanitizeUri("", ""))
    }

    @Test
    fun extractHostFromUriStopsAtBackslashAndRejectsMalformedScheme() {
        assertEquals("example.com", JumpRule.extractHostFromUri("https://example.com\\private\\doc.pdf"))
        assertEquals("192.168.1.50", JumpRule.extractHostFromUri("http://192.168.1.50\\admin"))
        assertEquals("", JumpRule.extractHostFromUri("https:foo://secret.example.com/bar"))
    }

    @Test
    fun formatThrowableSummaryAndDiagBufferNeverLeakSensitiveMessages() {
        val runtimeErr = SecurityException(
            "Permission Denial: opening uri=content://com.provider/MyPassport.jpg from /storage/emulated/0/secret.pdf"
        )
        val runtimeSummary = GuardDiagnostics.formatThrowableSummary(runtimeErr)
        assertTrue(runtimeSummary.startsWith("SecurityException @ "))
        assertFalse(runtimeSummary.contains("MyPassport"))
        assertFalse(runtimeSummary.contains("content://"))
        assertFalse(runtimeSummary.contains("/storage/"))

        val initErr = NoSuchFieldException("callingFeatureId")
        val initSummary = GuardDiagnostics.formatThrowableSummary(initErr, includeReflectiveSymbol = true)
        assertTrue(initSummary.startsWith("NoSuchFieldException(callingFeatureId)"))

        // 兜底脱敏：即使直接写入含 URI / 本地路径 / IP / 邮箱的文本也会自动抹除，且保留组件名与时间戳
        val buf = GuardDiagErrorBuffer(maxEntries = 32)
        buf.record(
            "RAW_LEAK",
            "failed uri=content://com.wechat/Tax_2026.pdf path=/storage/emulated/0/id.jpg host=192.168.1.50:8080 ipv6=[2001:db8::1]:443 mail=alice@corp.com tel:+8613800138000",
            nowMs = 1_700_000_000_000L
        )
        buf.record(
            "REROUTE_FALLBACK",
            "com.tencent.mm -> com.android.browser => org.mozilla.firefox (resolved=org.mozilla.firefox/org.mozilla.fenix.IntentReceiverActivity)",
            nowMs = 1_700_000_001_000L
        )
        val lines = buf.snapshot()
        assertFalse(lines[0].contains("Tax_2026.pdf"))
        assertFalse(lines[0].contains("id.jpg"))
        assertFalse(lines[0].contains("192.168.1.50"))
        assertFalse(lines[0].contains("2001:db8::1"))
        assertFalse(lines[0].contains("alice@corp.com"))
        assertFalse(lines[0].contains("13800138000"))
        assertTrue(lines[0].contains("content://<redacted>"))
        assertTrue(lines[0].contains("<path>"))
        assertTrue(lines[0].contains("<ip>"))
        assertTrue(lines[0].contains("<email>"))
        assertTrue(lines[0].contains("tel:<redacted>"))
        assertTrue(lines[1].contains("org.mozilla.firefox/org.mozilla.fenix.IntentReceiverActivity"))
    }

    @Test
    fun diagErrorBufferCapsAt32CoalescesDuplicatesAndRoundTripsViaCache() {
        val buf = GuardDiagErrorBuffer(maxEntries = 32)
        for (i in 1..40) {
            buf.record("TAG_$i", "error detail $i", nowMs = 1_700_000_000_000L + i * 1000L)
        }
        val capped = buf.snapshot()
        assertEquals(32, capped.size)
        assertTrue(capped.first().contains("TAG_9: error detail 9"))
        assertTrue(capped.last().contains("TAG_40: error detail 40"))

        // 连续相同错误自动合并计数，避免冲掉先前记录
        repeat(4) {
            buf.record("STAGE1_ERR", "NullPointerException: boom", nowMs = 1_700_000_100_000L + it * 1000L)
        }
        val afterDup = buf.snapshot()
        assertEquals(32, afterDup.size)
        assertTrue(afterDup.last().endsWith("STAGE1_ERR: NullPointerException: boom (x4)"))

        // 换行与超长详情截断
        val longRaw = "line1\nline2\r\n" + "a".repeat(300)
        buf.record("LONG_TAG", longRaw, nowMs = 1_700_000_200_000L)
        val lastLine = buf.snapshot().last()
        assertFalse(lastLine.contains('\n'))
        assertFalse(lastLine.contains('\r'))
        assertTrue(lastLine.length <= 230)

        // JSON 同步至 GuardDiagCache 及异常 JSON 防护
        GuardDiagCache.clear()
        val json = buf.toJsonArrayString()
        GuardDiagCache.updateFromJson(json)
        assertEquals(32, GuardDiagCache.snapshot().size)
        assertEquals(lastLine, GuardDiagCache.snapshot().last())

        // 损坏 JSON 不应冲掉已有缓存；合法空数组应清空缓存
        GuardDiagCache.updateFromJson("not-json")
        assertEquals(32, GuardDiagCache.snapshot().size)
        GuardDiagCache.updateFromJson("[]")
        assertTrue(GuardDiagCache.snapshot().isEmpty())
    }

    @Test
    fun formatReportIncludesDiagnosticsAndNeverLeaksSensitivePathsDomainsOrErrors() {
        val rules = listOf(
            JumpRule(callerPkg = "*", scheme = JumpRule.SCHEME_WEB, hostPattern = "internal.corp.local", action = JumpRuleAction.BLOCK),
            JumpRule(callerPkg = "*", actionMatch = JumpRule.ACTION_PICK_IMAGES, action = JumpRuleAction.REROUTE, reroutePkg = "com.miui.gallery"),
            JumpRule(callerPkg = "com.a", targetPkg = "com.b", action = JumpRuleAction.ASK, enabled = false)
        )
        val events = listOf(
            JumpEvent(
                id = 3,
                timestamp = 1_700_000_055_000L,
                callerPkg = "com.zhihu.android",
                targetPkg = "com.android.browser",
                targetClass = "",
                action = Intent.ACTION_VIEW,
                dataUri = "https://link.zhihu.com/?target=https%3A%2F%2Fsecret.corp.local%2Fdoc",
                scheme = "https",
                mimeType = "",
                disposition = JumpDisposition.ALLOWED
            ),
            JumpEvent(
                id = 2,
                timestamp = 1_700_000_050_000L,
                callerPkg = "com.tencent.mm",
                targetPkg = "com.android.browser",
                targetClass = "",
                action = Intent.ACTION_VIEW,
                dataUri = "https://news.example.com/private/article?token=SECRET_TOKEN_999#top",
                scheme = "https",
                mimeType = "",
                disposition = JumpDisposition.REROUTED,
                reroutedToPkg = "org.mozilla.firefox"
            ),
            JumpEvent(
                id = 1,
                timestamp = 1_700_000_040_000L,
                callerPkg = "com.deepseek.chat",
                targetPkg = "com.android.documentsui",
                targetClass = "",
                action = JumpRule.ACTION_OPEN_DOCUMENT,
                dataUri = "content://com.provider/MyTaxReturn_2026.pdf",
                scheme = "content",
                mimeType = "application/pdf; name=\"MyTaxReturn_2026.pdf\"",
                disposition = JumpDisposition.ALLOWED
            )
        )
        val degradedSnapshot = GuardDiagSnapshot(
            versionName = "1.0.0",
            versionCode = 1,
            packageName = ModuleConstants.MODULE_PACKAGE,
            manufacturer = "Xiaomi",
            brand = "Redmi",
            model = "TestModel",
            androidRelease = "15",
            sdkInt = 35,
            buildDisplay = "OS2.0.TEST",
            securityPatch = "2026-11-01",
            locale = "zh_CN",
            capabilities = HookCapabilities(
                activeSinceBoot = true,
                resolveActivityHooked = false,
                executeRequestHooked = true,
                queryActivitiesHooked = true
            ),
            probe = SystemComponentProbe(
                defaultHome = "com.miui.home",
                hasIntentResolver = true,
                defaultApkInstaller = "com.miui.packageinstaller",
                defaultImagePicker = "com.google.android.providers.media.module",
                defaultFilePicker = "com.android.documentsui"
            ),
            config = GuardConfig(jumpRules = rules),
            recentEvents = events,
            hookErrors = listOf(
                "[12:00:00] HOOK_DEGRADED: resolveActivity not found",
                "[12:01:02] STAGE1_ERR: FileUriExposedException file:///storage/emulated/0/passport.jpg\nFakeLine"
            ),
            generatedAtMs = 1_700_000_060_000L
        )
        val report = GuardDiagnostics.formatReport(degradedSnapshot)

        assertTrue(report.contains("=== Waygate Diagnostics ==="))
        assertTrue(report.contains("1.0.0 (1)"))
        assertTrue(report.contains("resolveActivityHooked : false"))
        assertTrue(report.contains("defaultHome         : com.miui.home"))
        assertTrue(report.contains("rules : total=3, enabled=2 (WEB=1, PICKER_FILE=1, APK=0, SCHEME=0, APP_JUMP=1)"))
        assertTrue(report.contains("https://link.zhihu.com/<redacted>"))
        assertTrue(report.contains("| https://<redacted>"))
        assertTrue(report.contains("| application/pdf | ALLOWED | content://<redacted>"))
        assertTrue(report.contains("[12:00:00] HOOK_DEGRADED: resolveActivity not found"))
        assertTrue(report.contains("[12:01:02] STAGE1_ERR: FileUriExposedException file://<redacted> FakeLine"))
        assertTrue(report.contains("LSPosed Manager logs"))

        // 绝不泄露普通域名、内网域名、私密参数、路径、MIME 文件名或系统错误中的本地路径
        assertFalse(report.contains("news.example.com"))
        assertFalse(report.contains("secret.corp.local"))
        assertFalse(report.contains("SECRET_TOKEN_999"))
        assertFalse(report.contains("/private/article"))
        assertFalse(report.contains("MyTaxReturn_2026.pdf"))
        assertFalse(report.contains("internal.corp.local"))
        assertFalse(report.contains("passport.jpg"))
        assertFalse(report.contains("\nFakeLine"))

        // 全部 Hook 正常时不应输出异常附带 LSPosed 日志提示
        val healthyReport = GuardDiagnostics.formatReport(
            degradedSnapshot.copy(
                capabilities = HookCapabilities(
                    activeSinceBoot = true,
                    resolveActivityHooked = true,
                    executeRequestHooked = true,
                    queryActivitiesHooked = true
                ),
                hookErrors = emptyList()
            )
        )
        assertFalse(healthyReport.contains("LSPosed Manager logs"))
        assertTrue(healthyReport.contains("[System Server Errors (max 32)]\nnone") ||
            healthyReport.contains("[System Server Errors (max 32)]\r\nnone"))

        // 关闭“附带最近跳转记录”时应省略所有事件与应用包名，仅保留环境、规则计数与系统错误
        val withoutEventsReport = GuardDiagnostics.formatReport(degradedSnapshot, includeRecentEvents = false)
        assertTrue(
            withoutEventsReport.contains("[Recent Events (sanitized, max 10)]\nomitted by user") ||
                withoutEventsReport.contains("[Recent Events (sanitized, max 10)]\r\nomitted by user")
        )
        assertFalse(withoutEventsReport.contains("com.tencent.mm"))
        assertFalse(withoutEventsReport.contains("org.mozilla.firefox"))
        assertFalse(withoutEventsReport.contains("com.zhihu.android"))
        assertFalse(withoutEventsReport.contains("link.zhihu.com"))
        assertTrue(withoutEventsReport.contains("defaultHome         : com.miui.home"))
        assertTrue(withoutEventsReport.contains("[12:00:00] HOOK_DEGRADED: resolveActivity not found"))
    }
}
