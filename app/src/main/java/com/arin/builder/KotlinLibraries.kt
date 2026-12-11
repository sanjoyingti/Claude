package com.arin.builder

/**
 * Error doctor — missing libraries (owner's request, 2026-12-04): code that imports a well-known library which the
 * project never added ("Unresolved reference 'preferencesDataStore'") is the most common build error after missing
 * imports. Arin itself (no AI, no credit) reads the imports of every Kotlin file and names the libraries they need;
 * BuildAgent adds them (newest stable release, else the version here) before the code goes to GitHub.
 */
object KotlinLibraries {
    /** An import prefix → the libraries it needs ("group:artifact:fallback-version"; "ksp:" / "plugin:" as in Project.deps). */
    private val table: List<Pair<String, List<String>>> = listOf(
        "androidx.datastore.preferences" to listOf("androidx.datastore:datastore-preferences:1.1.7"),
        "androidx.datastore" to listOf("androidx.datastore:datastore:1.1.7"),
        "androidx.room" to listOf("androidx.room:room-runtime:2.7.2", "androidx.room:room-ktx:2.7.2", "ksp:androidx.room:room-compiler:2.7.2"),
        "retrofit2.converter.gson" to listOf("com.squareup.retrofit2:converter-gson:2.11.0"),
        "retrofit2.converter.moshi" to listOf("com.squareup.retrofit2:converter-moshi:2.11.0"),
        "retrofit2.converter.scalars" to listOf("com.squareup.retrofit2:converter-scalars:2.11.0"),
        "retrofit2" to listOf("com.squareup.retrofit2:retrofit:2.11.0"),
        "okhttp3.logging" to listOf("com.squareup.okhttp3:logging-interceptor:4.12.0"),
        "okhttp3" to listOf("com.squareup.okhttp3:okhttp:4.12.0"),
        "com.google.gson" to listOf("com.google.code.gson:gson:2.11.0"),
        "com.squareup.moshi.kotlin" to listOf("com.squareup.moshi:moshi-kotlin:1.15.2"),
        "com.squareup.moshi" to listOf("com.squareup.moshi:moshi:1.15.2"),
        "coil3.network.okhttp" to listOf("io.coil-kt.coil3:coil-network-okhttp:3.2.0"),
        "coil3.compose" to listOf("io.coil-kt.coil3:coil-compose:3.2.0", "io.coil-kt.coil3:coil-network-okhttp:3.2.0"),
        "coil.compose" to listOf("io.coil-kt:coil-compose:2.7.0"),
        "com.bumptech.glide" to listOf("com.github.bumptech.glide:glide:4.16.0"),
        "androidx.work" to listOf("androidx.work:work-runtime-ktx:2.10.2"),
        "androidx.camera.camera2" to listOf("androidx.camera:camera-camera2:1.4.2"),
        "androidx.camera.lifecycle" to listOf("androidx.camera:camera-lifecycle:1.4.2"),
        "androidx.camera.view" to listOf("androidx.camera:camera-view:1.4.2"),
        "androidx.camera.core" to listOf("androidx.camera:camera-core:1.4.2", "androidx.camera:camera-camera2:1.4.2"),
        "androidx.media3.ui" to listOf("androidx.media3:media3-ui:1.6.1"),
        "androidx.media3.exoplayer" to listOf("androidx.media3:media3-exoplayer:1.6.1"),
        "androidx.media3.session" to listOf("androidx.media3:media3-session:1.6.1"),
        "androidx.biometric" to listOf("androidx.biometric:biometric:1.1.0"),
        "androidx.security.crypto" to listOf("androidx.security:security-crypto:1.1.0"),
        "androidx.core.splashscreen" to listOf("androidx.core:core-splashscreen:1.0.1"),
        "androidx.webkit" to listOf("androidx.webkit:webkit:1.13.0"),
        "androidx.browser" to listOf("androidx.browser:browser:1.8.0"),
        "androidx.preference" to listOf("androidx.preference:preference-ktx:1.2.1"),
        "androidx.paging.compose" to listOf("androidx.paging:paging-compose:3.3.6"),
        "androidx.paging" to listOf("androidx.paging:paging-runtime-ktx:3.3.6"),
        "androidx.glance.appwidget" to listOf("androidx.glance:glance-appwidget:1.1.1"),
        "androidx.appcompat" to listOf("androidx.appcompat:appcompat:1.7.1"),
        "androidx.constraintlayout.compose" to listOf("androidx.constraintlayout:constraintlayout-compose:1.1.1"),
        "androidx.constraintlayout" to listOf("androidx.constraintlayout:constraintlayout:2.2.1"),
        "androidx.recyclerview" to listOf("androidx.recyclerview:recyclerview:1.4.0"),
        "com.google.android.material" to listOf("com.google.android.material:material:1.12.0"),
        "com.google.accompanist.permissions" to listOf("com.google.accompanist:accompanist-permissions:0.37.3"),
        "com.google.mlkit.vision.barcode" to listOf("com.google.mlkit:barcode-scanning:17.3.0"),
        "com.google.mlkit.vision.text" to listOf("com.google.mlkit:text-recognition:16.0.1"),
        "com.google.zxing" to listOf("com.google.zxing:core:3.5.3"),
        "org.jsoup" to listOf("org.jsoup:jsoup:1.21.1"),
        // 3D characters and assistants (Arin's Avatar3D kit): SceneView on Google's Filament.
        "io.github.sceneview" to listOf("io.github.sceneview:sceneview:4.79.0"),
        "kotlinx.coroutines" to listOf("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2"),
    )

    /** The libraries the project's Kotlin files import but the project doesn't have ([have]: "group:artifact" keys it has). */
    fun needed(files: Map<String, String>, have: Set<String>): List<String> {
        val imports = files.filterKeys { it.endsWith(".kt") }.values
            .flatMap { t -> Regex("""(?m)^\s*import\s+([\w.]+)""").findAll(t).map { it.groupValues[1] }.toList() }.toSet()
        val out = linkedSetOf<String>()
        for (imp in imports) {
            val libs = table.firstOrNull { (prefix, _) -> imp == prefix || imp.startsWith("$prefix.") }?.second ?: continue
            libs.filter { key(it) !in have }.forEach { out += it }
        }
        return out.toList()
    }

    /** "ksp:group:artifact:1.0" → "group:artifact" (what makes two entries the same library). */
    fun key(dep: String): String = dep.removePrefix("ksp:").removePrefix("plugin:").split(":").take(2).joinToString(":")

    /** The "group:artifact" keys written in a Gradle file (implementation("g:a:v"), implementation 'g:a:v', libs aliases aside). */
    fun inGradle(text: String): Set<String> =
        Regex("""["']([\w.-]+):([\w.-]+)(?::[^"']*)?["']""").findAll(text).map { it.groupValues[1] + ":" + it.groupValues[2] }.toSet()

    /** Adds [deps] to an existing app Gradle file's dependencies block (imported projects; Kotlin or Groovy DSL). */
    fun addToGradle(text: String, deps: List<String>, kts: Boolean): String? {
        val m = Regex("""(?m)^dependencies\s*\{""").find(text) ?: return null
        val lines = deps.filter { !it.startsWith("plugin:") }.joinToString("") { d ->
            val ksp = d.startsWith("ksp:")
            val conf = if (ksp) "ksp" else "implementation"
            val c = d.removePrefix("ksp:")
            if (kts) "\n    $conf(\"$c\")" else "\n    $conf '$c'"
        }
        if (lines.isEmpty()) return null
        return text.substring(0, m.range.last + 1) + lines + text.substring(m.range.last + 1)
    }
}
