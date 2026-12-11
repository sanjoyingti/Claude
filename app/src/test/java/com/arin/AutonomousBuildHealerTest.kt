package com.arin

import com.arin.builder.AutonomousBuildHealer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AutonomousBuildHealerTest {

    @Test
    fun parsesCompilerAndDependencyDiagnostics() {
        val log = """
            e: file:///app/src/main/java/com/arin/Demo.kt:42:18 Unsupported escape sequence.
            e: file:///app/src/main/java/com/arin/Demo.kt:55:9 Unresolved reference: Retrofit
            > Could not find com.github.user:cool-lib:1.0.0.
        """.trimIndent()
        val diags = AutonomousBuildHealer.parseBuildLog(log)
        assertEquals(3, diags.size)
        assertTrue(diags.any { it.kind == AutonomousBuildHealer.ErrorKind.UnsupportedEscape })
        assertTrue(diags.any { it.kind == AutonomousBuildHealer.ErrorKind.UnresolvedReference && it.symbolOrArtifact == "Retrofit" })
        assertTrue(diags.any { it.kind == AutonomousBuildHealer.ErrorKind.MissingDependency && it.symbolOrArtifact == "com.github.user:cool-lib:1.0.0" })
    }

    @Test
    fun healsMissingDependenciesAndRegexEscapesAutonomously() {
        val dir = Files.createTempDirectory("arin-heal-test").toFile()
        try {
            val appDir = File(dir, "app").apply { mkdirs() }
            val srcDir = File(appDir, "src/main/java/com/example").apply { mkdirs() }
            val gradle = File(appDir, "build.gradle.kts").apply {
                writeText("dependencies {\n    implementation(\"androidx.core:core-ktx:1.15.0\")\n}\n")
            }
            val ktFile = File(srcDir, "Sample.kt").apply {
                writeText("package com.example\nimport retrofit2.Retrofit\nval r = Regex(\"\\s+\")\n")
            }
            val settings = File(dir, "settings.gradle.kts").apply {
                writeText("dependencyResolutionManagement {\n    repositories {\n        google()\n        mavenCentral()\n    }\n}\n")
            }

            val log = """
                e: ${ktFile.absolutePath}:3:16 Unsupported escape sequence.
                > Could not find com.github.demo:kit:1.0.0.
            """.trimIndent()

            val result = AutonomousBuildHealer.healProjectOnce(dir, log, allowNetworkLookup = false)
            assertTrue(result.resolvedCount >= 3)
            assertTrue(gradle.readText().contains("com.squareup.retrofit2:retrofit"))
            assertTrue(ktFile.readText().contains("Regex(\"\"\"\\s+\"\"\")"))
            assertTrue(settings.readText().contains("https://jitpack.io"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun selfHealingLoopRetriesUntilBuildSucceeds() = runBlocking {
        val dir = Files.createTempDirectory("arin-loop-test").toFile()
        try {
            val appDir = File(dir, "app").apply { mkdirs() }
            val srcDir = File(appDir, "src/main/java/com/example").apply { mkdirs() }
            File(appDir, "build.gradle.kts").writeText("dependencies {\n}\n")
            File(srcDir, "Net.kt").writeText("package com.example\nimport okhttp3.OkHttpClient\n")

            var attempts = 0
            val outcome = AutonomousBuildHealer.runSelfHealingLoop(
                projectDir = dir,
                maxRounds = 4,
                allowNetworkLookup = false,
                runBuild = {
                    attempts++
                    val gradleText = File(appDir, "build.gradle.kts").readText()
                    if (gradleText.contains("com.squareup.okhttp3:okhttp")) {
                        true to "BUILD SUCCESSFUL"
                    } else {
                        false to "e: app/src/main/java/com/example/Net.kt:2:8 Unresolved reference: okhttp3"
                    }
                },
            )
            assertTrue(outcome.succeeded)
            assertEquals(2, outcome.rounds)
            assertEquals(2, attempts)
            assertTrue(outcome.appliedActions.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
