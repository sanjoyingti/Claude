package com.arin.terminal

import android.content.Context
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext

/**
 * Linux built into Arin: an Ubuntu system in the app's own storage, run with PRoot (no root needed).
 * Commands, Node.js, npm and tools such as REA run inside it and see an ordinary Linux system.
 *
 * PRoot binaries ship as lib*.so files in the APK (jniLibs), built by
 * github.com/green-green-avk/build-proot-android from github.com/green-green-avk/proot (GPL-2.0).
 * Running programs from app storage needs targetSdk 28, the same as Termux.
 */
object Linux {
    const val HOME = "/root"

    /** Where attached files are copied, inside Linux. */
    const val FILES = "/root/files"

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .followRedirects(true)
        .build()

    private fun base(context: Context) = File(context.filesDir, "linux")
    fun rootfs(context: Context) = File(base(context), "rootfs")
    private fun tmp(context: Context) = File(base(context), "tmp").apply { mkdirs() }
    private fun fake(context: Context) = File(base(context), "fake").apply { mkdirs() }
    private fun marker(context: Context) = File(base(context), "installed")
    private fun nodeMarker(context: Context) = File(base(context), "node-ready")

    fun installed(context: Context): Boolean = marker(context).exists() && File(rootfs(context), "bin").exists()
    fun nodeReady(context: Context): Boolean = installed(context) && nodeMarker(context).exists()
    /** REA's program is installed in this Linux (npm puts it in /usr/local/bin), whether or not it's running. */
    fun reaInstalled(context: Context): Boolean = installed(context) &&
        listOf("usr/local/bin/rea", "usr/bin/rea", "root/.npm-global/bin/rea").any { File(rootfs(context), it).exists() }

    /** Ubuntu's name for this phone's processor family, or null if PRoot isn't bundled for it. */
    private fun ubuntuArch(): String? = when (Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a" -> "arm64"
        "armeabi-v7a" -> "armhf"
        "x86_64" -> "amd64"
        else -> null
    }

    fun supported(): Boolean = ubuntuArch() != null

    private fun proot(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    // ------------------------------------------------------------------ install

    /**
     * Downloads Ubuntu 24.04 (about 30 MB), unpacks it, then installs Node.js 24, git, Python and
     * the basics. [log] receives progress lines. Takes a few minutes; safe to run again.
     */
    suspend fun install(context: Context, log: (String) -> Unit) = withContext(Dispatchers.IO) {
        val arch = ubuntuArch() ?: throw IllegalStateException("This phone's processor (${Build.SUPPORTED_ABIS.firstOrNull()}) isn't supported.")
        if (!proot(context).exists()) {
            throw IllegalStateException("PRoot is missing from this build of Arin (looked in ${context.applicationInfo.nativeLibraryDir}).")
        }
        if (!installed(context)) {
            log("Finding the latest Ubuntu 24.04 base image…")
            val listing = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
            val page = get(listing).use { it.body!!.string() }
            // Newest point release, e.g. ubuntu-base-24.04.3-base-arm64.tar.gz.
            val file = Regex("""ubuntu-base-24\.04(?:\.(\d+))?-base-$arch\.tar\.gz""").findAll(page)
                .maxByOrNull { it.groupValues[1].toIntOrNull() ?: 0 }?.value
                ?: throw IllegalStateException("Couldn't find the Ubuntu image for $arch at $listing")
            log("Downloading $file…")
            val root = rootfs(context)
            root.deleteRecursively()
            root.mkdirs()
            get(listing + file).use { resp ->
                val total = resp.body!!.contentLength()
                val counting = CountingStream(resp.body!!.byteStream()) { n ->
                    if (total > 0) log("Downloading Ubuntu… ${n * 100 / total}% of ${total / (1024 * 1024)} MB")
                    com.arin.selffix.InstallProgress.bytes("Ubuntu 24.04", n, total)
                }
                log("Unpacking Ubuntu…")
                extract(counting, root)
            }
            configure(context)
            marker(context).writeText(file)
            log("Ubuntu is unpacked.")
        } else {
            configure(context)
        }
        log("Installing basics with apt (this takes a few minutes)…")
        val script = """
            [ -f $DPKG_REPAIR_SCRIPT ] && bash $DPKG_REPAIR_SCRIPT
            set -e
            export DEBIAN_FRONTEND=noninteractive
            apt-get update
            apt-get install -y --no-install-recommends ca-certificates curl xz-utils procps git python3 python3-pip nano less unzip zip
            case "${'$'}(uname -m)" in aarch64) NA=arm64;; armv7l|armv8l) NA=armv7l;; x86_64) NA=x64;; *) echo "unknown arch"; exit 1;; esac
            if ! node -v 2>/dev/null | grep -Eq '^v24\.(2[2-9]|[3-9][0-9])\.'; then
              V=${'$'}(curl -fsSL https://nodejs.org/dist/latest-v24.x/ | grep -o "node-v24[0-9.]*-linux-${'$'}NA.tar.xz" | head -1)
              echo "Installing ${'$'}V"
              arin-fetch "https://nodejs.org/dist/latest-v24.x/${'$'}V" /tmp/node.tar.xz "Node.js" 2>/dev/null || curl -fsSL -o /tmp/node.tar.xz "https://nodejs.org/dist/latest-v24.x/${'$'}V"
              echo "Unpacking Node.js…"
              tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1 && rm -f /tmp/node.tar.xz
            fi
            echo "node ${'$'}(node -v), npm ${'$'}(npm -v)"
        """.trimIndent()
        val r = run(context, script, timeoutMs = 45 * 60_000L, onOutput = { line -> log(line) })
        if (r.exitCode != 0 || r.error != null) {
            throw IllegalStateException("Setting up Linux failed (exit ${r.exitCode}): ${r.error ?: r.combined().takeLast(600)}")
        }
        nodeMarker(context).writeText("ok")
        log("Linux is ready: Ubuntu 24.04 with Node.js, npm, git and Python.")
    }

    private fun devMarker(context: Context) = File(base(context), "devtools-ready")

    fun devToolsReady(context: Context): Boolean = installed(context) && devMarker(context).exists()

    /** Versions installed by [installDevTools] (checked November 2026). */
    const val KOTLINC_VERSION = "2.4.20"
    const val GRADLE_VERSION = "9.9.2"

    /**
     * Installs a Java/Kotlin toolchain: OpenJDK 21, the Kotlin compiler and Gradle, so Java and Kotlin
     * programs (and Gradle projects that don't need the Android SDK) build and run in Linux.
     */
    suspend fun installDevTools(context: Context, log: (String) -> Unit): Termux.Result {
        log("Installing Java 21, Kotlin $KOTLINC_VERSION and Gradle $GRADLE_VERSION…")
        configure(context) // also writes the apt repair script this step runs first
        val script = """
            [ -f $DPKG_REPAIR_SCRIPT ] && bash $DPKG_REPAIR_SCRIPT
            set -e
            export DEBIAN_FRONTEND=noninteractive
            apt-get update
            apt-get install -y --no-install-recommends openjdk-21-jdk-headless unzip zip
            mkdir -p /opt
            if [ ! -x /opt/kotlinc/bin/kotlinc ]; then
              arin-fetch https://github.com/JetBrains/kotlin/releases/download/v$KOTLINC_VERSION/kotlin-compiler-$KOTLINC_VERSION.zip /tmp/kotlinc.zip "Kotlin $KOTLINC_VERSION" 2>/dev/null || curl -fsSL -o /tmp/kotlinc.zip https://github.com/JetBrains/kotlin/releases/download/v$KOTLINC_VERSION/kotlin-compiler-$KOTLINC_VERSION.zip
              rm -rf /opt/kotlinc && unzip -q /tmp/kotlinc.zip -d /opt && rm /tmp/kotlinc.zip
            fi
            if [ ! -x /opt/gradle-$GRADLE_VERSION/bin/gradle ]; then
              arin-fetch https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip /tmp/gradle.zip "Gradle $GRADLE_VERSION" 2>/dev/null || curl -fsSL -o /tmp/gradle.zip https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip
              unzip -q /tmp/gradle.zip -d /opt && rm /tmp/gradle.zip
            fi
            ln -sf /opt/kotlinc/bin/kotlinc /opt/kotlinc/bin/kotlin /usr/local/bin/
            ln -sf /opt/gradle-$GRADLE_VERSION/bin/gradle /usr/local/bin/gradle
            java -version 2>&1 | head -1
            kotlinc -version 2>&1 | tail -1
            gradle --version 2>/dev/null | grep -m1 Gradle
        """.trimIndent()
        val r = run(context, script, timeoutMs = 45 * 60_000L, onOutput = log)
        if (r.exitCode == 0 && r.error == null) devMarker(context).writeText("ok")
        return r
    }

    private fun androidBuildMarker(context: Context) = File(base(context), "android-build-ready")

    /**
     * Bumped when the build setup gains a tool, so an existing install re-runs once to get it (now: arin-jdk, arin-ndk and
     * arin-build's tool doctor, project types and Java choice — owner's request, 2026-12-04).
     */
    private const val ANDROID_BUILD_VERSION = "2"

    /** True when apps can be compiled to APKs right here in Linux (JDK, Gradle, Android SDK, aapt2). */
    fun androidBuildReady(context: Context): Boolean = installed(context) && androidBuildMarker(context).readText2() == ANDROID_BUILD_VERSION

    /**
     * Installs everything needed to compile Android apps on the phone: JDK 21, Gradle, the Android SDK
     * (command-line tools, platform ${com.arin.builder.ProjectTemplate.SDK}), an aapt2 that runs on ARM, and the
     * arin-build command. Build mode then checks each build here before GitHub.
     */
    suspend fun installAndroidBuild(context: Context, log: (String) -> Unit): Termux.Result {
        log("Installing Android build tools: JDK 21, Gradle ${com.arin.builder.ProjectTemplate.GRADLE}, Android SDK ${com.arin.builder.ProjectTemplate.SDK}, aapt2…")
        configure(context)
        val script = context.assets.open("android-build-setup.sh").bufferedReader().use { it.readText() }
            .replace("@@GRADLE@@", com.arin.builder.ProjectTemplate.GRADLE)
            .replace("@@SDK@@", com.arin.builder.ProjectTemplate.SDK.toString())
        File(rootfs(context), "root/.arin/setup-android-build.sh").writeText(script)
        val r = run(context, DPKG_REPAIR + "bash /root/.arin/setup-android-build.sh", timeoutMs = 60 * 60_000L, onOutput = log)
        if (r.exitCode == 0 && r.error == null && r.combined().contains("ANDROID_BUILD_READY")) {
            androidBuildMarker(context).writeText(ANDROID_BUILD_VERSION)
            devMarker(context).writeText("ok")
        }
        return r
    }

    private fun File.readText2() = runCatching { if (exists()) readText().trim() else "" }.getOrDefault("")
    private fun buildKitMarker(context: Context) = File(base(context), "build-kit-ready")

    /** True when the full build kit (Java 17/21/25/27, NDK, CMake, Ninja, Node project tools) is installed. */
    fun buildKitReady(context: Context): Boolean = installed(context) && buildKitMarker(context).exists()

    /**
     * The full build kit (owner's request, 2026-12-04): every Java version, the Android NDK with CMake and Ninja, and the
     * tools for React Native, Expo, Capacitor and Cordova projects. [update]: fetch the newest release of each. Needs the
     * Android build tools ([installAndroidBuild]), which install arin-jdk and arin-ndk.
     */
    suspend fun installBuildKit(context: Context, update: Boolean, log: (String) -> Unit): Termux.Result {
        log(if (update) "Updating the build kit: every Java version, the NDK, CMake and the Node.js project tools…"
            else "Installing the build kit: Java 17, 21, 25 and 27, the Android NDK, CMake, Ninja and the Node.js project tools…")
        configure(context)
        val script = context.assets.open("build-kit-setup.sh").bufferedReader().use { it.readText() }
        File(rootfs(context), "root/.arin/setup-build-kit.sh").writeText(script)
        val r = run(context, DPKG_REPAIR + "bash /root/.arin/setup-build-kit.sh" + (if (update) " update" else ""), timeoutMs = 90 * 60_000L, onOutput = log)
        if (r.combined().contains("BUILD_KIT_READY")) buildKitMarker(context).writeText("ok")
        return r
    }

    private fun threeDMarker(context: Context) = File(base(context), "3d-kit-ready")

    /** True when the 3D kit (Godot converter, obj2gltf, glTF-Transform, Assimp, arin-3d) is installed. */
    fun threeDKitReady(context: Context): Boolean = installed(context) && threeDMarker(context).exists()

    /**
     * The 3D kit (owner's request, 2026-12-04): turns a downloaded 3D model (FBX, OBJ, glTF/GLB) into a phone-ready GLB
     * with its skeleton, face shapes, animations and textures (`arin-3d`), and adds Arin's Avatar3D kit to an app.
     */
    suspend fun installThreeDKit(context: Context, update: Boolean, log: (String) -> Unit): Termux.Result {
        log(if (update) "Updating the 3D kit…" else "Installing the 3D kit: Godot (3D converter), obj2gltf, glTF-Transform and Assimp…")
        configure(context)
        val root = rootfs(context)
        val dir = File(root, "opt/arin-3d").apply { mkdirs() }
        for ((asset, name) in listOf("kits/inspect3d.py" to "inspect3d.py", "kits/convert3d.gd" to "convert3d.gd", "kits/Avatar3D.kt.txt" to "Avatar3D.kt.txt")) {
            context.assets.open(asset).use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
        }
        val script = context.assets.open("3d-kit-setup.sh").bufferedReader().use { it.readText() }
        File(root, "root/.arin/setup-3d-kit.sh").writeText(script)
        val r = run(context, DPKG_REPAIR + "bash /root/.arin/setup-3d-kit.sh" + (if (update) " update" else ""), timeoutMs = 60 * 60_000L, onOutput = log)
        if (r.combined().contains("THREE_D_KIT_READY")) threeDMarker(context).writeText("ok")
        return r
    }

    /** Free space for Linux and its tools (bytes). */
    fun freeBytes(context: Context): Long = runCatching { android.os.StatFs(base(context).path).availableBytes }.getOrDefault(0L)
    private fun toolkitMarker(context: Context) = File(base(context), "apk-toolkit-ready")
    /** Bumped when the toolkit gains or changes a tool, so an existing install re-runs once to fetch it (now: smali/baksmali 3.0.9). */
    private const val TOOLKIT_VERSION = "4"

    /** True when the full APK toolkit (jadx, dex2jar, bundletool, apktool, APKEditor, signer, Kotlin, Gradle…) is installed. */
    fun apkToolkitReady(context: Context): Boolean = installed(context) && toolkitMarker(context).readText2() == TOOLKIT_VERSION

    /**
     * ARIN-PROTECTED: apk-toolkit — every tool to decompile, compile, change, rebuild, sign and package apps, always the
     * newest release (researched November 2026; each run looks up the latest versions and updates what is older).
     * Needs the Android SDK part ([installAndroidBuild]) for apksigner/d8/r8 and the native aapt2.
     */
    suspend fun installApkToolkit(context: Context, log: (String) -> Unit): Termux.Result {
        log("Installing the newest APK tools: Gradle, Kotlin, apktool, APKEditor, jadx, dex2jar, bundletool, signer, androguard…")
        configure(context)
        writeRebuildHelper(context)
        val script = context.assets.open("apk-toolkit-setup.sh").bufferedReader().use { it.readText() }
        File(rootfs(context), "root/.arin/setup-apk-toolkit.sh").writeText(script)
        val r = run(context, DPKG_REPAIR + "bash /root/.arin/setup-apk-toolkit.sh", timeoutMs = 60 * 60_000L, onOutput = log)
        if (r.combined().contains("APK_TOOLKIT_READY")) toolkitMarker(context).writeText(TOOLKIT_VERSION)
        return r
    }

    /** Commands that need the Android build tools / APK toolkit. */
    private val needsTools = Regex("""(?:^|[\s;&|(/])(gradlew?|sdkmanager|avdmanager|apkanalyzer|aapt2?|d8|r8|apksigner|zipalign|bundletool|arin-build|arin-tools|arin-verify-apk|arin-gen-icons|arin-doctor|arin-update-tools|kotlinc|kotlin|detekt|ktlint|spotbugs|osv-scanner|proguard|retrace|yq|protoc|xmllint|jadx|vineflower|cfr|smali|baksmali|d2j-[\w-]+|apktool|apkeditor|uber-apk-signer|androguard|rsvg-convert|cwebp|optipng|patchelf|7zz?|zstd|brotli|rebuild-sign\.sh)\b""")

    /**
     * ARIN-PROTECTED: apk-toolkit in every tab — before a command that uses a build or APK tool runs, Arin makes sure
     * the tools are installed (installing them the first time). Returns a problem to report, or null.
     */
    suspend fun ensureToolsFor(context: Context, command: String, log: (String) -> Unit): String? {
        if (!installed(context) || !needsTools.containsMatchIn(command)) return null
        if (!androidBuildReady(context)) {
            log("Installing the Android build tools first (JDK, Gradle, Android SDK, aapt2) — first time only…")
            val a = installAndroidBuild(context, log)
            if (!androidBuildReady(context)) return "The Android build tools didn't finish installing: " +
                (a.error ?: a.combined().lines().lastOrNull { it.isNotBlank() }.orEmpty())
        }
        val stamp = File(rootfs(context), "opt/arin-tools/LAST_UPDATED").readText2().toLongOrNull() ?: 0L
        val stale = stamp > 0L && (System.currentTimeMillis() / 1000L - stamp) > 14L * 86_400L
        if (!apkToolkitReady(context) || stale) {
            log(if (stale) "Updating the app-building & APK toolkit to the newest releases…" else "Installing the APK toolkit (jadx, dex2jar, bundletool, apktool…) — first time only…")
            installApkToolkit(context, log)
        }
        return null
    }

    /** Told to the model in every tab: what is installed and how to use it. */
    const val TOOLS_NOTE = "\n\nALL-IN-ONE APP & APK TOOLS in Arin's Linux (always latest, auto-updated & self-healed; " +
        "`arin-tools` lists versions, `arin-update-tools` updates SDK+all tools, `arin-doctor` auto-repairs): " +
        "JDK 21, Gradle (latest) & ./gradlew, Kotlin (kotlinc), Android SDK at /opt/android-sdk (sdkmanager, platforms, " +
        "build-tools: apksigner, d8, r8, dexdump, apkanalyzer; native ARM aapt2/aidl/zipalign/adb), " +
        "`arin-build <project dir>` (self-healing Gradle build, auto-installs missing compileSdk/tools, prints ARIN_APK=path), " +
        "quality & security (detekt, ktlint, spotbugs, osv-scanner, xmllint), data & assets (yq, protoc, zstd, brotli, 7zz, " +
        "ImageMagick convert, rsvg-convert, cwebp, optipng, Pillow, `arin-gen-icons <img|svg> <res>`), " +
        "APK engineering (apktool 3.x + Apktool-patched ARM aapt2, apkeditor, bundletool, uber-apk-signer, proguard, retrace, " +
        "smali/baksmali 3.0.9, jadx, vineflower, cfr, dex2jar, androguard, readelf/patchelf, ripgrep), " +
        "`bash /root/.arin/rebuild-sign.sh <decoded dir|apk|aab|apks> [out.apk]` (self-healing rebuild + sign), and " +
        "`arin-verify-apk <apk>` (ZIP/manifest/DEX/16KB ELF/signature check). " +
        "3D MODELS FOR APPS (Settings → Linux → 3D kit; never Blender, which has no ARM build): `arin-3d prepare <model|folder|zip> " +
        "[out.glb]` turns a downloaded FBX/OBJ/glTF model (textures in or beside it) into one phone-ready GLB with its skeleton, " +
        "face shapes and animations, and prints a plain report of what it can do; `arin-3d inspect <glb>`; `arin-3d kit <project " +
        "dir>` adds Arin's Avatar3D kit (SceneView: turn/zoom, animations, blinking, expressions, lip sync with text-to-speech) " +
        "to an app — put the GLB in app/src/main/assets/models/. Never write your own 3D converter. Use these built-in tools directly."

    /** Script (inside Linux) that installs what REA needs to analyse APKs. */
    const val ANDROID_TOOLS_SCRIPT = "/root/.arin/setup-android-tools.sh"

    /** Repairs apt when a package's setup failed under PRoot (systemd, D-Bus…). Safe to run any time. */
    const val DPKG_REPAIR_SCRIPT = "/root/.arin/dpkg-repair.sh"

    /** Prefix for any command that installs with apt: finishes or repairs a stuck earlier install first. */
    const val DPKG_REPAIR = "[ -f $DPKG_REPAIR_SCRIPT ] && bash $DPKG_REPAIR_SCRIPT; "

    private val dpkgRepairScript = """
        #!/bin/bash
        # Written by Arin. Under PRoot there is no systemd or D-Bus, so those packages (and the desktop packages
        # that need them: GTK, the full desktop Java, apt's apksigner) can never finish installing, and every later
        # apt install then fails with "Sub-process /usr/bin/dpkg returned an error code (1)".
        # Arin needs none of them (it uses the headless JDK and the Android SDK's own apksigner), so this removes
        # the unfinished ones, blocks them from coming back, and finishes the rest.
        export DEBIAN_FRONTEND=noninteractive
        # Packages for another processor or from another release, forced in earlier: healed first (apt-heal.sh).
        [ -f /root/.arin/apt-heal.sh ] && bash /root/.arin/apt-heal.sh
        mkdir -p /etc/apt/preferences.d
        cat > /etc/apt/preferences.d/arin-no-desktop <<'PIN'
        Package: apksigner default-jre openjdk-*-jre dbus-user-session libgtk-3-0t64 libgtk-3-bin libgtk-3-common libdecor-0-plugin-1-gtk systemd-resolved networkd-dispatcher
        Pin: version *
        Pin-Priority: -1
        PIN
        pending() { dpkg-query -W -f='${'$'}{db:Status-Abbrev} ${'$'}{binary:Package}\n' 2>/dev/null | awk '{s=substr(${'$'}1,2,1)} s!="i" && s!="n" && s!="c" {print ${'$'}2}'; }
        [ -n "${'$'}(pending)" ] || { dpkg --audit 2>/dev/null | grep -q . || exit 0; }
        echo "Repairing an unfinished package install (systemd/D-Bus can't run inside the phone's Linux)…"
        CORE='^(dbus|dbus-[a-z-]+|systemd|systemd-[a-z-]+|libpam-systemd|networkd-dispatcher|udev|polkitd|policykit-1|dconf-service|dconf-gsettings-backend|at-spi2-core)${'$'}'
        DESK='^(apksigner|default-jre|openjdk-[0-9]+-jre|dbus-user-session|systemd-resolved|networkd-dispatcher|libgtk-3-[a-z0-9-]+|libgtk-3-0t64|gsettings-desktop-schemas|libdecor-0-plugin-1-gtk|at-spi2-core|dconf-service|dconf-gsettings-backend|libatk-bridge[a-z0-9.-]*|libatk[a-z0-9.-]*)${'$'}'
        stub() { for s in postinst prerm postrm; do for f in "/var/lib/dpkg/info/${'$'}1.${'$'}s" "/var/lib/dpkg/info/${'$'}{1%%:*}.${'$'}s"; do [ -f "${'$'}f" ] && printf '#!/bin/sh\nexit 0\n' > "${'$'}f"; done; done; }
        for p in ${'$'}(pending); do echo "${'$'}{p%%:*}" | grep -Eq "${'$'}CORE|${'$'}DESK" && stub "${'$'}p"; done
        RM=""; for p in ${'$'}(pending); do echo "${'$'}{p%%:*}" | grep -Eq "${'$'}DESK" && RM="${'$'}RM ${'$'}p"; done
        if [ -n "${'$'}RM" ]; then
          echo "Removing desktop packages that can't work here:${'$'}RM"
          dpkg --purge --force-depends --force-remove-reinstreq ${'$'}RM 2>&1 | tail -3
        fi
        dpkg --configure -a 2>&1 | tail -5
        # Anything still stuck: skip just its setup script (only the systemd/D-Bus kind gets here).
        for p in ${'$'}(pending); do echo "${'$'}{p%%:*}" | grep -Eq "${'$'}CORE" && stub "${'$'}p"; done
        dpkg --configure -a >/dev/null 2>&1
        apt-get -f install -y 2>&1 | tail -3
        if [ -n "${'$'}(pending)" ]; then echo "Still not set up:"; pending | head -20
        else echo "Package install repaired."; fi
        exit 0
    """.trimIndent() + "\n"

    /**
     * REA analyses APKs through jadx-headless-mcp (a Java program, so it runs on ARM too) and decodes resources
     * with apktool; both need a full JDK. REA finds them through REA_JADX_MCP_JAR, JAVA_HOME and
     * REA_APKTOOL_COMMAND, written to ~/.arin/rea.env, which REA's start command loads.
     * JADX version and checksum are REA's pinned ones (docs/guides/android/android-analysis.md).
     *
     * For CHANGING an app and getting an installable APK back, two more pure-Java tools go in:
     * APKEditor (decompiles AND rebuilds with no arm64 aapt2 needed) and uber-apk-signer (zipalign + sign).
     * A signing key is generated once. [writeRebuildHelper] (writes [REBUILD_SIGN_SCRIPT]) ties them together.
     */
    private fun androidToolsScript(context: Context): String =
        context.assets.open("android-tools-setup.sh").bufferedReader().use { it.readText() }

    /** Helper (inside Linux) that rebuilds a decoded APKEditor project and signs it. */
    const val REBUILD_SIGN_SCRIPT = "/root/.arin/rebuild-sign.sh"

    /**
     * Writes the rebuild + sign helper (assets/rebuild-sign.sh) into Linux. Called by every install AND before every
     * rebuild, so a fix to the helper reaches phones that already have the tools — no reinstall needed.
     * Usage: bash rebuild-sign.sh <decoded-dir|apk|apks|xapk|apkm|aab> [out.apk]  (prints the finished APK path last)
     */
    fun writeRebuildHelper(context: Context) {
        File(rootfs(context), "root/.arin").mkdirs()
        val text = context.assets.open("rebuild-sign.sh").bufferedReader().use { it.readText() }
        File(rootfs(context), "root/.arin/rebuild-sign.sh").writeText(text)
    }

    /** Installs JDK, JADX, apktool, APKEditor and uber-apk-signer, and writes the rebuild helper. */
    suspend fun installAndroidTools(context: Context, log: (String) -> Unit): Termux.Result {
        log("Installing REA's Android tools (JDK 21, JADX, apktool, APKEditor, signer)…")
        configure(context)
        writeRebuildHelper(context)
        return run(context, DPKG_REPAIR + "bash $ANDROID_TOOLS_SCRIPT", timeoutMs = 30 * 60_000L, onOutput = log)
    }

    /** Installs REA (npm package rea-agents) in Linux. */
    suspend fun installRea(context: Context, log: (String) -> Unit): Termux.Result {
        log("Checking Node.js (REA needs 22.23.4+, 24.22.1+ or 26.12.1+)…")
        // An older Node 24 from an earlier setup is too old for current REA: put the newest Node 24 in place.
        val nodeFix = """
            ok=${'$'}(node -e 'const [a,b,c]=process.versions.node.split(".").map(Number);const v=a*1e6+b*1e3+c;process.stdout.write(String((a===22&&v>=22023004)||(a===24&&v>=24022001)||(a>=26&&v>=26012001)))' 2>/dev/null)
            if [ "${'$'}ok" != "true" ]; then
              case "${'$'}(uname -m)" in aarch64) NA=arm64;; armv7l|armv8l) NA=armv7l;; x86_64) NA=x64;; *) echo "unknown arch"; exit 1;; esac
              V=${'$'}(curl -fsSL https://nodejs.org/dist/latest-v24.x/ | grep -o "node-v24[0-9.]*-linux-${'$'}NA.tar.xz" | head -1)
              echo "Updating Node.js to ${'$'}V"
              arin-fetch "https://nodejs.org/dist/latest-v24.x/${'$'}V" /tmp/node.tar.xz "Node.js" 2>/dev/null || curl -fsSL -o /tmp/node.tar.xz "https://nodejs.org/dist/latest-v24.x/${'$'}V"
              echo "Unpacking Node.js…"
              tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1 && rm -f /tmp/node.tar.xz
            fi
            echo "node ${'$'}(node -v)"
        """.trimIndent()
        val n = run(context, nodeFix, timeoutMs = 20 * 60_000L, onOutput = log)
        if (n.exitCode != 0) return n
        log("Installing REA (npm install -g rea-agents)…")
        return run(
            context,
            // --omit=optional skips frida's native add-on (needs a desktop, and its install crashes under PRoot).
            "npm install --global rea-agents --omit=optional --no-fund --no-audit 2>&1 | tail -15 && COLUMNS=120 rea --version",
            timeoutMs = 30 * 60_000L,
            onOutput = log,
        )
    }

    /** Deletes the Linux system and everything in it. */
    /** What each installed tool is, for Settings → Linux (Installed / Uninstall). */
    enum class Tool(val label: String, val detail: String) {
        JAVA("Java 21, Kotlin & Gradle", "Compile Java and Kotlin programs"),
        ANDROID_SDK("Android SDK & build tools", "Compile apps into APKs on this phone (aapt2, d8, apksigner, arin-build)"),
        APK_TOOLKIT("APK toolkit", "jadx, apktool, APKEditor, dex2jar, bundletool, uber-apk-signer, androguard"),
        THREE_D_KIT("3D kit: models for apps", "arin-3d: FBX, OBJ, glTF → phone-ready GLB with skeleton, face shapes & animations (Godot, obj2gltf, glTF-Transform, Assimp) + Avatar3D for 3D assistants"),
        BUILD_KIT("Build kit: every Java, C/C++ & app types", "Java 17, 21, 25, 27, Android NDK, CMake, Ninja, React Native / Expo / Capacitor / Cordova tools — Arin also gets any of these by itself when a project needs it"),
    }

    fun toolInstalled(context: Context, tool: Tool): Boolean = when (tool) {
        Tool.JAVA -> devToolsReady(context)
        Tool.ANDROID_SDK -> androidBuildReady(context)
        Tool.APK_TOOLKIT -> apkToolkitReady(context)
        Tool.BUILD_KIT -> buildKitReady(context)
        Tool.THREE_D_KIT -> threeDKitReady(context)
    }

    /** Removes one tool from Linux (Linux itself and the other tools stay). */
    suspend fun uninstallTool(context: Context, tool: Tool, log: (String) -> Unit): Termux.Result {
        log("Uninstalling ${tool.label}…")
        val script = when (tool) {
            Tool.JAVA -> """
                $DPKG_REPAIR
                export DEBIAN_FRONTEND=noninteractive
                apt-get purge -y 'openjdk-21-*' 2>&1 | tail -2
                apt-get autoremove -y >/dev/null 2>&1
                rm -rf /opt/kotlinc /opt/gradle-*
                rm -f /usr/local/bin/kotlinc /usr/local/bin/kotlin /usr/local/bin/kotlinr /usr/local/bin/gradle
                echo "Removed Java, Kotlin and Gradle."
            """.trimIndent()
            Tool.ANDROID_SDK -> """
                rm -rf /opt/android-sdk /root/.android /etc/profile.d/arin-android.sh
                rm -f /usr/local/bin/arin-build /usr/local/bin/apksigner /usr/local/bin/d8 /usr/local/bin/r8 /usr/local/bin/dexdump /usr/local/bin/aapt2 /usr/local/bin/zipalign
                echo "Removed the Android SDK and build tools."
            """.trimIndent()
            Tool.APK_TOOLKIT -> """
                rm -rf /opt/arin-tools /opt/jadx /opt/dex2jar
                rm -f /opt/rea-android/APKEditor.jar /opt/rea-android/uber-apk-signer.jar
                rm -f /usr/local/bin/jadx /usr/local/bin/apkeditor /usr/local/bin/uber-apk-signer /usr/local/bin/bundletool /usr/local/bin/arin-tools /usr/local/bin/d2j-*
                pip3 uninstall -y --break-system-packages androguard >/dev/null 2>&1 || pip3 uninstall -y androguard >/dev/null 2>&1 || true
                echo "Removed the APK toolkit (apktool stays: REA uses it)."
            """.trimIndent()
            Tool.THREE_D_KIT -> """
                rm -rf /opt/arin-3d /usr/local/bin/arin-3d
                npm uninstall -g obj2gltf @gltf-transform/cli >/dev/null 2>&1 || true
                echo "Removed the 3D kit."
            """.trimIndent()
            Tool.BUILD_KIT -> """
                find /opt/arin-jdks -mindepth 1 -maxdepth 1 ! -type l -exec rm -rf {} + 2>/dev/null
                rm -rf /opt/arin-ndk; find /opt/android-sdk/ndk -maxdepth 1 -type l -delete 2>/dev/null
                npm uninstall -g cordova >/dev/null 2>&1 || true
                arin-jdk 21 >/dev/null 2>&1 || true
                echo "Removed the build kit (Java 21 stays: the Android build tools use it)."
            """.trimIndent()
        }
        val r = run(context, script, timeoutMs = 15 * 60_000L, onOutput = log)
        if (r.exitCode == 0 && r.error == null) when (tool) {
            Tool.JAVA -> { devMarker(context).delete(); androidBuildMarker(context).delete(); toolkitMarker(context).delete(); buildKitMarker(context).delete() }
            Tool.ANDROID_SDK -> { androidBuildMarker(context).delete(); toolkitMarker(context).delete(); buildKitMarker(context).delete() }
            Tool.APK_TOOLKIT -> toolkitMarker(context).delete()
            Tool.BUILD_KIT -> buildKitMarker(context).delete()
            Tool.THREE_D_KIT -> threeDMarker(context).delete()
        }
        return r
    }

    /** Removes REA (the npm package) from Linux. */
    suspend fun uninstallRea(context: Context, log: (String) -> Unit): Termux.Result {
        log("Uninstalling REA…")
        return run(context, "pkill -f mcp-bridge.mjs; npm uninstall --global rea-agents 2>&1 | tail -2; echo 'Removed REA.'", timeoutMs = 10 * 60_000L, onOutput = log)
    }

    suspend fun remove(context: Context) = withContext(Dispatchers.IO) {
        // PRoot may have made folders read-only; make them writable so they can be deleted.
        base(context).walkBottomUp().forEach { runCatching { it.setWritable(true) } }
        base(context).deleteRecursively()
    }

    private fun get(url: String): okhttp3.Response {
        val resp = http.newCall(Request.Builder().url(url).header("User-Agent", "Arin").build()).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IllegalStateException("Download failed: HTTP ${resp.code} for $url")
        }
        return resp
    }

    private class CountingStream(private val inner: InputStream, private val onProgress: (Long) -> Unit) : InputStream() {
        private var count = 0L
        private var lastReport = 0L
        override fun read(): Int = inner.read().also { if (it >= 0) bump(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) bump(it.toLong()) }
        override fun close() = inner.close()
        private fun bump(n: Long) {
            count += n
            if (count - lastReport > 2L * 1024 * 1024) {
                lastReport = count
                onProgress(count)
            }
        }
    }

    /** Unpacks a .tar.gz, keeping symlinks and permissions; hard links become copies. */
    private suspend fun extract(input: InputStream, root: File) {
        val hardLinks = mutableListOf<Pair<File, String>>()
        TarArchiveInputStream(GZIPInputStream(input.buffered(256 * 1024))).use { tar ->
            while (true) {
                coroutineContext.ensureActive()
                val e: TarArchiveEntry = tar.nextEntry ?: break
                val name = e.name.removePrefix("./").trimEnd('/')
                if (name.isEmpty() || name.split('/').any { it == ".." }) continue
                val out = File(root, name)
                when {
                    e.isDirectory -> out.mkdirs()
                    e.isSymbolicLink -> {
                        out.parentFile?.mkdirs()
                        runCatching { out.delete() }
                        runCatching { Os.symlink(e.linkName, out.absolutePath) }
                    }
                    e.isLink -> hardLinks += out to e.linkName.removePrefix("./")
                    e.isFile -> {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { tar.copyTo(it, 64 * 1024) }
                    }
                    else -> continue // device nodes, fifos: not possible or needed in app storage
                }
                if (!e.isSymbolicLink) runCatching { Os.chmod(out.absolutePath, e.mode and 0x1FF or (if (e.isDirectory) 0x1C0 else 0x180)) }
            }
        }
        hardLinks.forEach { (out, target) ->
            val src = File(root, target)
            if (src.isFile) {
                out.parentFile?.mkdirs()
                src.copyTo(out, overwrite = true)
                runCatching { Os.chmod(out.absolutePath, Os.stat(src.absolutePath).st_mode and 0x1FF) }
            }
        }
    }

    /** Settings that make Ubuntu work inside an app: DNS, hosts, apt without a sandbox user, a home folder. */
    private fun configure(context: Context) {
        val root = rootfs(context)
        com.arin.selffix.InstallProgress.ensureFetchTool(context)
        File(root, "etc").mkdirs()
        File(root, "etc/resolv.conf").apply { runCatching { delete() } }.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        File(root, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        File(root, "etc/apt/apt.conf.d").mkdirs()
        File(root, "etc/apt/apt.conf.d/01-arin").writeText(
            "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\nDPkg::Use-Pty \"false\";\n",
        )
        // PRoot has no systemd / D-Bus, so those packages' setup scripts always fail and leave apt stuck
        // ("dpkg returned an error code (1)"). Never pull them in as extras, and repair a stuck apt before installs.
        File(root, "etc/apt/apt.conf.d/02-arin-no-recommends").writeText(
            "APT::Install-Recommends \"0\";\nAPT::Install-Suggests \"0\";\n",
        )
        File(root, DPKG_REPAIR_SCRIPT.removePrefix("/")).apply { parentFile?.mkdirs() }.writeText(dpkgRepairScript)
        runCatching { context.assets.open("apt-heal.sh").bufferedReader().use { File(root, "root/.arin/apt-heal.sh").writeText(it.readText()) } }
        File(root, "etc/profile.d").mkdirs()
        File(root, "etc/profile.d/arin.sh").writeText(
            "# Set by Arin: PRoot can't translate io_uring or handle glibc's rseq; both can crash Node/npm.\n" +
                "export UV_USE_IO_URING=0\nexport GLIBC_TUNABLES=glibc.pthread.rseq=0\n" +
                "# No real terminal: give a size, or REA's CLI crashes (double free) when it asks for one.\n" +
                "export COLUMNS=\${COLUMNS:-120} LINES=\${LINES:-40}\n",
        )
        File(root, "root/.npmrc").takeIf { !it.exists() }?.writeText("fund=false\naudit=false\nupdate-notifier=false\n")
        File(root, "root/.arin").mkdirs()
        File(root, ANDROID_TOOLS_SCRIPT.removePrefix("/")).writeText(androidToolsScript(context))
        File(root, "root/files").mkdirs()
        File(root, "root/.arin").mkdirs()
        File(root, "tmp").mkdirs()
        runCatching { Os.chmod(File(root, "tmp").absolutePath, 0x1FF) }
        // Android hides some /proc files from apps; give programs harmless stand-ins.
        val f = fake(context)
        File(f, "loadavg").writeText("0.12 0.07 0.02 2/165 765\n")
        File(f, "uptime").writeText("7524.15 22341.88\n")
        File(f, "version").writeText("Linux version ${System.getProperty("os.version")} (arin@android) #1 SMP PREEMPT\n")
        File(f, "stat").writeText(
            "cpu  1957 0 2877 93280 262 342 254 87 0 0\ncpu0 31 0 226 12027 82 10 4 9 0 0\n" +
                "intr 63361 0 0 0\nctxt 38014093\nbtime 1694292441\nprocesses 26442\nprocs_running 1\nprocs_blocked 0\nsoftirq 75663 0 5903 6 25375 10774 0 243 11685 0 21677\n",
        )
        File(f, "vmstat").writeText("nr_free_pages 136341\nnr_zone_inactive_anon 4\nnr_zone_active_anon 0\n")
    }

    // ------------------------------------------------------------------ running

    /**
     * Runs [command] with bash in Linux (home /root, as root) and waits until it finishes, at most
     * [timeoutMs]. Background jobs it starts (nohup … &) keep running after it returns.
     */
    /**
     * ARIN-PROTECTED: per-run-workdir — the script Arin runs for one command. It starts in [workDir] (the folder this
     * chat's task is working in; /root when there is none), not always in /root, so `cd myproject` in one command
     * still holds for the next command of the same task. Where the command ends up is written to [cwdFile] (read back
     * by the caller and kept per chat, never shared between chats). A folder that no longer exists is reported, and
     * the command runs in the home folder instead. Pure, so it is tested by really running it with bash.
     */
    fun script(command: String, done: String, workDir: String?, cwdFile: String, home: String = HOME): String {
        val wd = workDir?.takeIf { it.isNotBlank() }
        val q = { s: String -> "'" + s.replace("'", "'\\''") + "'" }
        val start = if (wd == null) "cd ${q(home)} 2>/dev/null\n"
            else "cd ${q(wd)} 2>/dev/null || { echo ${q("Arin: the working folder $wd no longer exists — running in $home")} >&2; cd ${q(home)} 2>/dev/null; }\n"
        return start + "(\nset -o pipefail\n$command\n__arin_rc=\$?\npwd > ${q(cwdFile)} 2>/dev/null\nexit \$__arin_rc\n)\nrc=\$?\nprintf '\\n$done%s\\n' \"\$rc\" >&2\n"
    }

    suspend fun run(
        context: Context,
        command: String,
        timeoutMs: Long = 15 * 60_000L,
        /** The folder this task works in (kept per chat by the caller); null = the home folder. */
        workDir: String? = null,
        onOutput: ((String) -> Unit)? = null,
    ): Termux.Result = withContext(Dispatchers.IO) {
        if (!installed(context)) return@withContext Termux.Result("", "", null, "Linux isn't installed. Open Settings → Linux and tap Install Linux.")
        val root = rootfs(context)
        // Installs from older Arin versions get the newer fixes too.
        if (File(root, "etc/profile.d/arin.sh").let { !it.exists() || !it.readText().contains("COLUMNS") } ||
            !File(root, ANDROID_TOOLS_SCRIPT.removePrefix("/")).exists() ||
            !File(root, DPKG_REPAIR_SCRIPT.removePrefix("/")).exists()
        ) runCatching { configure(context) }
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val startedAt = System.currentTimeMillis()
        val done = "__ARIN_DONE_${id}__"
        // The command goes in a script file, so no quoting is needed. Its exit code is printed on a
        // marker line, so background jobs it leaves running don't keep us waiting.
        val script = File(root, "tmp/arin-$id.sh")
        // pipefail: a crash before "| head" must not look like success.
        val cwdFile = File(root, "tmp/arin-$id.cwd")
        script.writeText(script(command, done, workDir, "/tmp/arin-$id.cwd"))
        val cmd = mutableListOf(
            proot(context).absolutePath,
            "-0", "-r", root.absolutePath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${root.absolutePath}/tmp:/dev/shm",
            "--link2symlink",
            "-w", HOME,
        )
        listOf("loadavg", "stat", "uptime", "version", "vmstat").forEach { name ->
            if (!File("/proc/$name").canRead()) cmd += listOf("-b", "${File(fake(context), name).absolutePath}:/proc/$name")
        }
        cmd += listOf(
            "/usr/bin/env", "-i",
            "HOME=$HOME", "USER=root", "LANG=C.UTF-8", "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TMPDIR=/tmp", "CI=1", "DEBIAN_FRONTEND=noninteractive", "NPM_CONFIG_UPDATE_NOTIFIER=false",
            // Node's libuv uses io_uring for files; PRoot can't translate io_uring paths, which corrupts
            // memory (malloc(): invalid size, double free) in npm and REA. Use plain syscalls instead.
            "UV_USE_IO_URING=0",
            // glibc 2.35+ registers rseq, which PRoot doesn't handle; it can corrupt the heap.
            "GLIBC_TUNABLES=glibc.pthread.rseq=0",
            // No real terminal here: programs that ask for the terminal size (REA's CLI does) crash under PRoot
            // with "double free or corruption" unless a size is given.
            "COLUMNS=120", "LINES=40",
            "NPM_CONFIG_FUND=false", "NPM_CONFIG_AUDIT=false",
            "/bin/bash", "-l", "/tmp/arin-$id.sh",
        )
        val env = linkedMapOf<String, String>().apply {
            put("PROOT_TMP_DIR", tmp(context).absolutePath)
            put("PROOT_LOADER", File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so").absolutePath)
            val l32 = File(context.applicationInfo.nativeLibraryDir, "libproot-loader32.so")
            if (l32.exists()) put("PROOT_LOADER_32", l32.absolutePath)
            put("PATH", "/system/bin")
            put("ANDROID_ROOT", "/system")
            put("ANDROID_DATA", "/data")
            if (noSeccomp(context)) put("PROOT_NO_SECCOMP", "1")
        }
        // The command runs in Arin's separate Linux process (LinuxWorker) when it can: if the phone runs out of memory,
        // Android closes that process, not Arin. Otherwise (Android 9 and older, or it can't start) it runs inside Arin.
        val launched = LinuxWorker.Client.launch(context, id, cmd, root, env)
        val process: Process? = if (launched != null) null else {
            val pb = ProcessBuilder(cmd).directory(root)
            pb.environment().apply { clear(); putAll(env) }
            // An empty input (see LinuxWorker): a command that asks a question gets an answer at once instead of waiting
            // until its time runs out.
            pb.redirectInput(File("/dev/null"))
            try {
                pb.start()
            } catch (e: Exception) {
                return@withContext Termux.Result("", "", null, "Couldn't start Linux: ${e.message}")
            }
        }
        val stopper = Running { if (process != null) kill(process) else launched?.stop() }
        // ARIN-PROTECTED: tab-process-stop — every command is registered under its tab (chat / build), so Stop kills
        // exactly that tab's commands and everything they started — other tabs' commands keep running.
        val tabId = coroutineContext[com.arin.selffix.TabScope]?.id ?: ""
        active.getOrPut(tabId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(stopper)
        // While a Linux command runs, Arin keeps its "working" notification, so Android treats it as busy, not idle.
        com.arin.app.ReplyService.hold(context, "linux:$id")
        val out = StringBuffer()
        val err = StringBuffer()
        val finished = kotlinx.coroutines.CompletableDeferred<Int?>()
        fun pump(stream: InputStream, into: StringBuffer, isErr: Boolean) = Thread {
            runCatching {
                stream.bufferedReader().forEachLine { line ->
                    if (isErr && line.startsWith(done)) {
                        finished.complete(line.removePrefix(done).trim().toIntOrNull())
                    } else if (!finished.isCompleted) {
                        if (into.length < 2_000_000) into.append(line).append('\n')
                        onOutput?.invoke(line)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        if (process != null) {
            pump(process.inputStream, out, false)
            pump(process.errorStream, err, true)
            Thread {
                val code = runCatching { process.waitFor() }.getOrNull()
                finished.complete(code)
            }.apply { isDaemon = true; start() }
        } else if (launched != null) {
            pump(launched.stdoutStream(), out, false)
            pump(launched.stderrStream(), err, true)
            Thread {
                val code = runCatching { kotlinx.coroutines.runBlocking { launched.run.exited.await() } }.getOrNull()
                finished.complete(code)
            }.apply { isDaemon = true; start() }
        }
        try {
            val code = withTimeout(timeoutMs) { finished.await() }
            // Give the subshell a moment to have written where it ended up.
            var cwd: String? = null
            repeat(10) { if (cwd == null) { cwd = runCatching { cwdFile.readText().trim() }.getOrNull()?.ifBlank { null }; if (cwd == null) Thread.sleep(20) } }
            val all = out.toString() + err.toString()
            // ARIN-PROTECTED: proot-fallback — some kernels (emulators, a few phones) reject PRoot's fast seccomp mode, so the
            // shell can't even open /dev/null. Nothing ran in that case: switch to the compatible mode once, remember it, retry.
            if (!noSeccomp(context) && Regex("""(/dev/null|cannot duplicate pipe)[^\n]*Function not implemented""").containsMatchIn(all)) {
                context.getSharedPreferences("arin-linux", Context.MODE_PRIVATE).edit().putBoolean("no_seccomp", true).apply()
                runCatching { script.delete() }; runCatching { cwdFile.delete() }
                return@withContext Linux.run(context, command, timeoutMs, workDir, onOutput)
            }
            // Android closed the Linux process (the phone ran out of memory). Arin is fine: say so plainly.
            if (launched?.run?.processLost == true && code == null) {
                return@withContext Termux.Result(out.toString(), err.toString(), null,
                    "The phone ran out of memory, so Android closed Arin's Linux process and this command stopped. Arin itself " +
                        "kept running. Do this in smaller steps, with smaller files or less memory (for Gradle: fewer workers, " +
                        "a smaller -Xmx), or build on GitHub.", cwd = cwd)
            }
            // The memory guard stopped part of this command so Android wouldn't close Arin: say so plainly.
            val stopped = com.arin.MemoryWatch.lastStop?.takeIf { it.time >= startedAt }
            val errText = err.toString() + (stopped?.let {
                "\n[Arin stopped \"${it.what.take(120)}\" — it was using ${it.mb} MB and the phone was almost out of memory, so Android " +
                    "would have closed Arin. Do this in smaller steps, with smaller files, or with less memory.]\n"
            } ?: "")
            Termux.Result(out.toString(), errText, code, null, cwd = cwd)
        } catch (e: TimeoutCancellationException) {
            stopper.stop()
            Termux.Result(out.toString(), err.toString(), null, "Stopped after ${timeoutMs / 60_000} min without finishing.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            stopper.stop() // Stop was pressed: the command and everything it started
            throw e
        } finally {
            com.arin.app.ReplyService.release(context, "linux:$id")
            active[tabId]?.remove(stopper)
            launched?.let { LinuxWorker.Client.done(id) }
            runCatching { script.delete() }
            runCatching { cwdFile.delete() }
        }
    }

    /** A running command and how to stop it (with everything it started). */
    private class Running(val stop: () -> Unit)

    /** Commands running now, per tab (TabScope id). */
    private val active = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Running>>()

    /** Stop: kills every command [tab] is running now, with everything they started. */
    fun stopTab(tab: String) { active[tab]?.toList()?.forEach { it.stop() } }

    fun pidOf(p: Process): Int? =
        runCatching { (p.javaClass.getMethod("pid").invoke(p) as Number).toInt() }.getOrNull()
            ?: runCatching { p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p) }.getOrNull()

    /** Kills [p] and all its descendants (Gradle, Java, npm…), deepest first — a plain destroy leaves those running. */
    fun kill(p: Process) {
        pidOf(p)?.let { killTree(it, alsoRoot = false) }
        runCatching { p.destroyForcibly() }
    }

    /** Kills process [root]'s descendants, deepest first, and then [root] itself (by its process id). */
    fun killTree(root: Int, alsoRoot: Boolean = true) {
        runCatching {
            val kids = HashMap<Int, MutableList<Int>>()
            File("/proc").listFiles()?.forEach { d ->
                val pid = d.name.toIntOrNull() ?: return@forEach
                runCatching {
                    val ppid = File(d, "stat").readText().substringAfterLast(')').trim().split(' ')[1].toInt()
                    kids.getOrPut(ppid) { mutableListOf() }.add(pid)
                }
            }
            val order = mutableListOf<Int>()
            fun walk(x: Int, depth: Int) { if (depth > 64) return; kids[x]?.forEach { walk(it, depth + 1) }; order += x }
            walk(root, 0)
            order.filter { it != root }.forEach { runCatching { android.os.Process.sendSignal(it, 9) } }
            if (alsoRoot) runCatching { android.os.Process.sendSignal(root, 9) }
        }
    }

    /** True once this device was found to need PRoot's compatible (no-seccomp) mode. */
    fun noSeccomp(context: Context): Boolean = context.getSharedPreferences("arin-linux", Context.MODE_PRIVATE).getBoolean("no_seccomp", false)

    /**
     * Copies an attached file into Linux and returns its path there, or null. [sub]: the chat's own folder under
     * /root/files (e.g. chats/<chat>), so one tab's files are never mixed with another tab's (tab isolation, 2026-12-09).
     */
    fun importFile(context: Context, input: InputStream, name: String, sub: String = ""): String? = runCatching {
        if (!installed(context)) return null
        val safe = name.replace('/', '_').ifBlank { "file" }
        val cleanSub = sub.trim('/').replace("..", "_")
        val dir = File(rootfs(context), if (cleanSub.isEmpty()) "root/files" else "root/files/$cleanSub").apply { mkdirs() }
        var target = File(dir, safe)
        var n = 1
        while (target.exists()) {
            target = File(dir, safe.substringBeforeLast('.', safe) + " ($n)" + (if ('.' in safe) "." + safe.substringAfterLast('.') else ""))
            n++
        }
        target.outputStream().use { input.copyTo(it, 64 * 1024) }
        if (cleanSub.isEmpty()) "$FILES/${target.name}" else "$FILES/$cleanSub/${target.name}"
    }.getOrNull()
}

/** Where commands run: Arin's built-in Linux when installed, otherwise Termux. */
object Shell {
    fun usesLinux(context: Context): Boolean = Linux.installed(context)

    fun home(context: Context): String = if (usesLinux(context)) Linux.HOME else Termux.HOME

    fun problem(context: Context): String? =
        if (usesLinux(context)) null
        else Termux.problem(context)?.let {
            "No terminal is set up. Open Settings → Terminal and tap Install Linux (built in), or set up Termux."
        }

    /** Runs [command] in [workDir] (this task's folder; null = home). The result's `cwd` is where it ended up. */
    suspend fun run(context: Context, command: String, timeoutMs: Long = 15 * 60_000L, workDir: String? = null): Termux.Result =
        if (usesLinux(context)) Linux.run(context, command, timeoutMs, workDir = workDir)
        else Termux.run(context, command, workdir = workDir ?: Termux.HOME, timeoutMs = timeoutMs)

    /** A line describing the environment, for the model. */
    fun describe(context: Context): String =
        if (usesLinux(context)) {
            "Ubuntu 24.04 Linux built into the Arin app (PRoot, ${System.getProperty("os.arch")}), you are root, home is /root. " +
                "Install packages with apt-get install -y; Node.js 24, npm, git and Python 3 are installed. " +
                "Files the person attaches are copied to ${Linux.FILES}. " +
                (if (Linux.devToolsReady(context)) "Developer tools are installed: Java 21 (javac, java), Kotlin (kotlinc), Gradle. " else "") +
                (if (Linux.androidBuildReady(context))
                    "Android build tools are installed (JDK 21, Gradle, Android SDK at /opt/android-sdk, ARM aapt2): compile any Android " +
                        "project folder to an APK with: arin-build /path/to/project (prints ARIN_APK=<path> on success, errors otherwise). " +
                        "Build mode (<build>) also compiles and fixes apps here first, then on GitHub for download links. "
                else "Android APKs can't be compiled on the phone until the Android build tools are installed (Settings → Linux → " +
                    "Install Android build tools); meanwhile use Build mode (<build>), which builds on GitHub. ") +
                "If an REA Android/APK tool says JADX, a JDK or apktool is missing, run: bash ${Linux.ANDROID_TOOLS_SCRIPT} " +
                "(then call the tool again; REA restarts automatically). Other APK tools you can install yourself: " +
                "pip install androguard, or use unzip/apktool on files in /root/files. " +
                "STRICT (owner's rule): when the person attached an APK and asks to update, modify or change it, change THAT APK " +
                "the way below — never send <build> and never write a new app for it. " +
                "To CHANGE any app and produce an installable APK: decode it for editing with apkeditor d -f -i <app.apk> -o " +
                "/root/files/rea/<name> (-f lets you decode again over an old folder; split bundles .apks/.xapk/.apkm: first " +
                "apkeditor m -i <bundle> -o /root/files/<name>.apk), edit the smali/resources under that folder (sed, python or the " +
                "write/edit tools all work), then run bash ${Linux.REBUILD_SIGN_SCRIPT} /root/files/rea/<name> — it rebuilds " +
                "(APKEditor, no aapt2 needed; a folder made by apktool d is rebuilt with apktool) and signs (uber-apk-signer), printing the " +
                "finished signed APK path on its last line. Run it again after every fix; a changed file or a different command " +
                "lets a failed rebuild run again. The person can install that APK from the Rebuild & install button, " +
                "or you can tell them the path. Arin saves every signed APK to the phone's Download folder by itself " +
                "(<app_name>_<YYYYMMDD_HHMMSS>.apk) before anything installs it; adb pair / connect / install get at most " +
                "${AdbGuard.MAX_TRIES} failed tries per task — after that, stop and tell the person to install it from " +
                "Downloads by hand. Re-signed APKs carry Arin's key, so if the original app is installed it must be " +
                "uninstalled first (an APK signed by someone else's key can't be updated in place)."
        } else {
            "Termux on Android (${System.getProperty("os.arch")}, no root), home ~ = ${Termux.HOME}. Install packages with pkg install -y."
        }
}
