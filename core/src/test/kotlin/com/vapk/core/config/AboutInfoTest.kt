package com.vapk.core.config

import org.junit.Assert.assertTrue
import org.junit.Test

class AboutInfoTest {
    @Test
    fun aboutTextIncludesDeveloperVersionLicenseAndThirdPartyNotices() {
        val summary = AboutInfo.aboutSummary("2.0.3", 51)
        assertTrue(summary.contains("Vapk 2.0.3（versionCode 51）"))
        assertTrue(summary.contains("开发者：${AboutInfo.DEVELOPER}"))
        assertTrue(summary.contains(AboutInfo.LICENSE_NAME))
        assertTrue(summary.contains(AboutInfo.COPYRIGHT))

        val dialog = AboutInfo.licenseDialogText("2.0.3", 51)
        assertTrue(dialog.contains(AboutInfo.LICENSE_SPDX))
        assertTrue(dialog.contains("隐私："))
        assertTrue(dialog.contains("第三方组件："))
        for (notice in AboutInfo.THIRD_PARTY_NOTICES) {
            assertTrue(dialog.contains(notice))
        }
    }
}
