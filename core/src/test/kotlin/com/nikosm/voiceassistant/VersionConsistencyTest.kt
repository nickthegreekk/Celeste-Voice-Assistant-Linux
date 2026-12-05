package com.nikosm.voiceassistant

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The guard for the 0.2.10 packaging defect: the jars and packages were 0.2.10 while
 * [APP_VERSION] — the constant Settings → About and the update check read — still said 0.2.9.
 *
 * The constant is hand-maintained (there is no jpackage manifest entry to read), so this test
 * compares it with the Gradle project version the test task passes in. It fails the build on a
 * forgotten bump instead of shipping a package that reports the previous release.
 */
class VersionConsistencyTest {

    @Test
    fun `the advertised version matches the Gradle project version`() {
        val projectVersion = System.getProperty("project.version")
            ?: error(
                "project.version is not set: core/build.gradle.kts must pass it to the test task"
            )
        assertEquals(
            "APP_VERSION (Settings/About and the update check) has drifted from the build version",
            projectVersion,
            APP_VERSION,
        )
    }
}
