package top.niunaijun.blackboxa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateReleaseTest {
    @Test
    fun selectsNewestNumericVersionForTheInstalledBuildType() {
        val files = sequenceOf(
            "BlackBox_4.9.9_universal-debug.apk" to 100L,
            "BlackBox_4.10.0_universal-debug.apk" to 200L,
            "BlackBox_5.0.0_arm64-v8a-debug.apk" to 300L,
            "BlackBox_6.0.0_universal-release.apk" to 400L,
            "MITAttendance-debug.apk" to 500L
        )

        assertEquals(
            UpdateRelease("BlackBox_4.10.0_universal-debug.apk", 200L, "4.10.0"),
            UpdateRelease.latest(files, "4.0.1", debuggable = true)
        )
        assertEquals(
            UpdateRelease("BlackBox_6.0.0_universal-release.apk", 400L, "6.0.0"),
            UpdateRelease.latest(files, "4.0.1", debuggable = false)
        )
    }

    @Test
    fun ignoresCurrentOlderAndMalformedArtifacts() {
        val files = sequenceOf(
            "BlackBox_4.0.1_universal-debug.apk" to 100L,
            "BlackBox_4.0.0_universal-debug.apk" to 100L,
            "../BlackBox_4.0.2_universal-debug.apk" to 100L,
            "BlackBox_4.0.2_universal-debug.apk" to 0L,
            "BlackBox_4.0.3_universal-debug.apk" to Long.MAX_VALUE,
            "BlackBox_9999999999.0.0_universal-debug.apk" to 100L
        )

        assertNull(UpdateRelease.latest(files, "4.0.1", debuggable = true))
    }
}
