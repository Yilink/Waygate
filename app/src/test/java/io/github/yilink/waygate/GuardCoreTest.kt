package io.github.yilink.waygate

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardCoreTest {

    @Test
    fun allowExemptionBeatsSameConditionBlockAskAndReroute() {
        val block = JumpRule(
            id = "r-block",
            callerPkg = "com.tencent.mobileqq",
            actionMatch = Intent.ACTION_VIEW,
            mimeMatch = JumpRule.APK_MIME,
            action = JumpRuleAction.BLOCK
        )
        val ask = block.copy(id = "r-ask", action = JumpRuleAction.ASK)
        val reroute = block.copy(
            id = "r-reroute",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.example.installer"
        )
        val allow = block.copy(id = "r-allow", action = JumpRuleAction.ALLOW)

        // 无论输入顺序如何，同条件下显式放行豁免 (ALLOW) 始终排在第一位
        val matched = JumpRule.findMatchingRules(
            rules = listOf(block, ask, reroute, allow),
            callerPkg = "com.tencent.mobileqq",
            targetPkg = "com.android.packageinstaller",
            scheme = "content",
            dataUri = "content://qq/file/demo.apk",
            eventAction = Intent.ACTION_VIEW,
            eventMimeType = JumpRule.APK_MIME
        )
        assertEquals(4, matched.size)
        assertEquals(JumpRuleAction.ALLOW, matched[0].action)
        assertEquals(JumpRuleAction.BLOCK, matched[1].action)
        assertEquals(JumpRuleAction.ASK, matched[2].action)
        assertEquals(JumpRuleAction.REROUTE, matched[3].action)
    }

    @Test
    fun negatedMimeProtectsImagePickerWhenFileDefaultConfigured() {
        var config = GuardConfig()
        config = GuardDefaults.apply(
            config = config,
            kind = DefaultKind.FILE,
            caller = JumpRule.ANY_PKG,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "bin.mt.plus"
        )

        // 选图片（GET_CONTENT + image/*）不应被 !image/* 文件规则误伤
        val imageHit = JumpRule.findMatchingRule(
            rules = config.jumpRules,
            callerPkg = "com.example.chat",
            targetPkg = "com.android.documentsui",
            scheme = "",
            eventAction = JumpRule.ACTION_GET_CONTENT,
            eventMimeType = "image/*"
        )
        assertNull(imageHit)

        // 选 PDF（GET_CONTENT + application/pdf）应正常命中 MT
        val pdfHit = JumpRule.findMatchingRule(
            rules = config.jumpRules,
            callerPkg = "com.example.chat",
            targetPkg = "com.android.documentsui",
            scheme = "",
            eventAction = JumpRule.ACTION_GET_CONTENT,
            eventMimeType = "application/pdf"
        )
        assertNotNull(pdfHit)
        assertEquals("bin.mt.plus", pdfHit?.reroutePkg)
    }

    @Test
    fun apkRuleMatchesInstallPackageAndOctetStreamApkExtension() {
        val config = GuardDefaults.apply(
            config = GuardConfig(),
            kind = DefaultKind.APK,
            caller = JumpRule.ANY_PKG,
            action = JumpRuleAction.REROUTE,
            reroutePkg = "com.example.installer"
        )

        val viaInstallAction = JumpRule.findMatchingRule(
            rules = config.jumpRules,
            callerPkg = "com.tencent.mobileqq",
            targetPkg = "com.miui.packageinstaller",
            scheme = "content",
            dataUri = "content://qq/cache/test.apk",
            eventAction = JumpRule.ACTION_INSTALL_PACKAGE,
            eventMimeType = ""
        )
        assertNotNull(viaInstallAction)
        assertEquals("com.example.installer", viaInstallAction?.reroutePkg)

        val viaOctetStream = JumpRule.findMatchingRule(
            rules = config.jumpRules,
            callerPkg = "com.tencent.mobileqq",
            targetPkg = "com.android.packageinstaller",
            scheme = "content",
            dataUri = "content://qq/cache/app_v2.apk",
            eventAction = Intent.ACTION_VIEW,
            eventMimeType = "application/octet-stream"
        )
        assertNotNull(viaOctetStream)
    }

    @Test
    fun selfPackageProtectionUsesWaygatePackageNotLegacyName() {
        assertTrue(JumpRule.isHardProtectedEvent("com.example.app", ModuleConstants.MODULE_PACKAGE))
        assertTrue(
            JumpRule.isSelfPackageManagementAction(
                targetPkg = "com.android.packageinstaller",
                action = Intent.ACTION_VIEW,
                dataUri = "package:${ModuleConstants.MODULE_PACKAGE}"
            )
        )
        assertTrue("com.oplus.appdetail" in JumpRule.PACKAGE_INSTALLER_PACKAGES)
        assertTrue("com.samsung.android.packageinstaller" in JumpRule.PACKAGE_INSTALLER_PACKAGES)
        assertTrue(JumpRule.isHardProtectedEvent("com.example.app", "com.oplus.securitypermission"))
        assertTrue(JumpRule.isHardProtectedEvent("com.example.app", "com.vivo.permissionmanager"))
        assertTrue(JumpRule.isHardProtectedEvent("com.example.app", "com.samsung.android.permissioncontroller"))
    }

    @Test
    fun guardConfigParseDistinguishesEmptyValidFromCorrupt() {
        assertNull(GuardConfig.parseResponse(null))
        assertNull(GuardConfig.parseResponse(""))
        assertNull(GuardConfig.parseResponse("{}"))
        assertNull(GuardConfig.parseResponse("{\"jumpGuardEnabled\":true}"))

        val emptyValid = GuardConfig.parseResponse(GuardConfig().toJson())
        assertNotNull(emptyValid)
        assertTrue(emptyValid!!.jumpRules.isEmpty())
        assertTrue(emptyValid.jumpGuardEnabled)

        // 损坏的已有配置绝不能静默恢复为全开状态，必须落到安全直通态
        val corrupted = GuardConfig.fromJson("{corrupt json")
        assertFalse(corrupted.jumpGuardEnabled)
        assertFalse(corrupted.jumpMonitorEnabled)
        assertFalse(corrupted.jumpUnwrapLinks)

        // 拒绝不兼容的未来 schemaVersion
        val futureSchema = """{"schemaVersion":99,"jumpRules":[]}"""
        assertNull(GuardConfig.parseResponse(futureSchema))
    }

    @Test
    fun backupMergeReassignsConflictingRuleIdsAndSkipsUnknownActions() {
        val currentRule = JumpRule(
            id = "same-id-A",
            callerPkg = "*",
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "example.com",
            action = JumpRuleAction.ASK
        )
        val oldBackupRuleWithSameId = JumpRule(
            id = "same-id-A",
            callerPkg = "*",
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "github.com",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "org.mozilla.firefox"
        )
        val merged = GuardBackup.merge(
            current = GuardConfig(jumpRules = listOf(currentRule)),
            imported = GuardConfig(jumpRules = listOf(oldBackupRuleWithSameId))
        )
        assertEquals(2, merged.jumpRules.size)
        val distinctIds = merged.jumpRules.map { it.id }.toSet()
        assertEquals("Merged rules must never share duplicate IDs", 2, distinctIds.size)

        // 未知动作字符串必须被跳过，绝不能静默解析成 BLOCK
        val backupWithUnknownAction = """
            {
              "type": "waygate_config",
              "version": 1,
              "config": {
                "schemaVersion": 1,
                "jumpRules": [
                  {
                    "id": "r-unknown",
                    "callerPkg": "com.a",
                    "targetPkg": "com.b",
                    "action": "FUTURE_DECOY_ACTION"
                  },
                  {
                    "id": "r-valid",
                    "callerPkg": "com.a",
                    "targetPkg": "com.c",
                    "action": "ASK"
                  }
                ]
              }
            }
        """.trimIndent()
        val parsed = GuardBackup.parseBackupJson(backupWithUnknownAction)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.skippedRuleCount)
        assertEquals(1, parsed.config.jumpRules.size)
        assertEquals("r-valid", parsed.config.jumpRules[0].id)
        assertEquals(JumpRuleAction.ASK, parsed.config.jumpRules[0].action)

        // 拒绝不兼容的未来备份 version
        val futureBackup = """{"type":"waygate_config","version":99,"config":{"jumpRules":[]}}"""
        assertNull(GuardBackup.parseBackupJson(futureBackup))
    }

    @Test
    fun guardBackupRoundtripStripsDebugAndSupportsMergeAndReplace() {
        val r1 = JumpRule(
            callerPkg = "com.tencent.mm",
            targetPkg = "com.taobao.taobao",
            action = JumpRuleAction.BLOCK
        )
        val r2 = JumpRule(
            callerPkg = JumpRule.ANY_PKG,
            scheme = JumpRule.SCHEME_WEB,
            hostPattern = "github.com",
            action = JumpRuleAction.REROUTE,
            reroutePkg = "org.mozilla.firefox"
        )
        val exported = GuardBackup.exportToJson(
            GuardConfig(
                jumpGuardEnabled = true,
                jumpUnwrapLinks = false,
                debugLogging = true,
                jumpRules = listOf(r1, r2)
            )
        )
        assertFalse("Exported backup must not include debugLogging", exported.contains("debugLogging"))

        val imported = GuardBackup.importFromJson(exported)
        assertNotNull(imported)
        assertFalse(imported!!.debugLogging)
        assertFalse(imported.jumpUnwrapLinks)
        assertEquals(2, imported.jumpRules.size)

        val current = GuardConfig(debugLogging = true, jumpRules = listOf(r1))
        val preview = GuardBackup.previewImport(current, imported)
        assertEquals(2, preview.totalImportedRules)
        assertEquals(1, preview.newRulesCount)
        assertEquals(1, preview.duplicateRulesCount)

        val merged = GuardBackup.merge(current, imported)
        assertEquals(2, merged.jumpRules.size)
        assertTrue(merged.debugLogging)

        val replaced = GuardBackup.replace(current, imported)
        assertEquals(2, replaced.jumpRules.size)
        assertTrue("Replace should preserve local debugLogging", replaced.debugLogging)
    }

    @Test
    fun guardBackupRejectsUnknownBackupType() {
        val unknownTypeJson = """
            {
              "type": "other_app_config",
              "version": 1,
              "config": {
                "jumpGuardEnabled": true,
                "jumpRules": [
                  {
                    "callerPkg": "com.sina.weibo",
                    "targetPkg": "com.taobao.taobao",
                    "scheme": "",
                    "action": "ASK"
                  }
                ]
              }
            }
        """.trimIndent()
        assertEquals(null, GuardBackup.importFromJson(unknownTypeJson))
    }

    @Test
    fun ruleClassifierBucketsAllCategories() {
        assertEquals(
            JumpRuleCategory.WEB,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", scheme = JumpRule.SCHEME_WEB, hostPattern = "github.com"))
        )
        assertEquals(
            JumpRuleCategory.APK,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", mimeMatch = JumpRule.APK_MIME))
        )
        assertEquals(
            JumpRuleCategory.PICKER_FILE,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", actionMatch = JumpRule.ACTION_PICK_IMAGES))
        )
        assertEquals(
            JumpRuleCategory.SCHEME,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "*", scheme = "tbopen"))
        )
        assertEquals(
            JumpRuleCategory.APP_JUMP,
            JumpRuleClassifier.classify(JumpRule(callerPkg = "com.a", targetPkg = "com.b"))
        )
    }
}
