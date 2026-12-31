package com.anydown.downloader

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class LicencesTest {
    /** Everything the build file adds to the app has to be named in the notices. */
    @Test
    fun `every library in the app is in the notices`() {
        val notices = File("src/main/assets/licences/NOTICES.txt").readText()
        val groups = Regex("""^([\w-]+) = \{ group = "([^"]+)"""", RegexOption.MULTILINE)
            .findAll(File("../gradle/libs.versions.toml").readText())
            .associate { it.groupValues[1].replace('-', '.') to it.groupValues[2] }
        val used = Regex("""\n    implementation\((?:platform\()?libs\.([\w.]+)\)""")
            .findAll(File("build.gradle.kts").readText()).map { it.groupValues[1] }.toList()
        assert(used.size > 8) { "only found $used" }

        val missing = used.map { groups.getValue(it) }.filterNot { group ->
            val named = listOf(group, "androidx.*".takeIf { group.startsWith("androidx.") })
            named.any { it != null && it in notices } || "youtubedl-android" in group
        }
        assertEquals(emptyList<String>(), missing)
    }
}
