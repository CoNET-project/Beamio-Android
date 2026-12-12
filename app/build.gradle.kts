import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

import java.util.Collections
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.google.services)
}

// Release signing: same keystore as Android-init-NDEF / android-NDEF POS (sibling project).
// A worktree has no keystore: point at the main checkout's directory by path (never copy the files),
// -PreleaseKeystoreDir=<dir> or ORG_GRADLE_PROJECT_releaseKeystoreDir=<dir>.
val androidInitNdefDir = providers.gradleProperty("releaseKeystoreDir").orNull?.let { file(it) }
    ?: rootProject.file("../Android-init-NDEF")
if (providers.gradleProperty("releaseKeystoreDir").isPresent && !androidInitNdefDir.resolve("keystore.properties").exists()) {
    throw GradleException("releaseKeystoreDir has no keystore.properties: $androidInitNdefDir")
}
val keystorePropertiesFile = androidInitNdefDir.resolve("keystore.properties")
// Native key import binding (spec 25.25): the SDK side compiles only against the unreleased 0.2.7 line.
// Default: src/nativekeyNone (no native key, import unavailable, shell gate passes everything through).
val chatSdkNativeKey = providers.gradleProperty("chatSdkNativeKey").orNull == "true"
// Release rule (2026-11-17): a release or store build must mount BeamioShellRecord, i.e. use the nativekeySdk line. A build without it
// is a degraded shell, and no degraded shell may be published (project rule). The check runs at configuration for any requested
// release-type task, so no package is produced by the default (nativekeyNone) variant.
// Artifact-level check (2026-11-17): the release APK or AAB must contain the native-key binding that mounts BeamioShellRecord.
// The check reads the built artifact's dex entries and looks for the binding's class descriptor. R8 keeps the class under its own
// name (-keep rule above), so the descriptor is present only when the class is in the package. Each task checks its own output.
fun checkNativeKeyDex(artifact: File) {
    if (!artifact.isFile) throw GradleException("release artifact missing: ${artifact.path}")
    val needle = "com/beamio/app/nativekey/NativeKeySdkBinding".toByteArray(Charsets.UTF_8)
    fun contains(hay: ByteArray, pat: ByteArray): Boolean {
        outer@ for (i in 0..hay.size - pat.size) {
            for (j in pat.indices) if (hay[i + j] != pat[j]) continue@outer
            return true
        }
        return false
    }
    var dexCount = 0
    var hits = 0
    ZipFile(artifact).use { zf ->
        for (e in Collections.list(zf.entries())) {
            if (!e.name.endsWith(".dex")) continue
            dexCount++
            if (contains(zf.getInputStream(e).use { it.readBytes() }, needle)) hits++
        }
    }
    if (dexCount == 0 || hits == 0) {
        throw GradleException("release artifact ${artifact.name} lacks NativeKeySdkBinding (dex entries=$dexCount): BeamioShellRecord is not mounted (release rule 2026-11-17)")
    }
}
val verifyNativeKeyMountedApk = tasks.register("verifyNativeKeyMountedApk") {
    doLast { checkNativeKeyDex(layout.buildDirectory.file("outputs/apk/release/app-release.apk").get().asFile) }
}
val verifyNativeKeyMountedAab = tasks.register("verifyNativeKeyMountedAab") {
    doLast { checkNativeKeyDex(layout.buildDirectory.file("outputs/bundle/release/app-release.aab").get().asFile) }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(verifyNativeKeyMountedApk) }
tasks.matching { it.name == "bundleRelease" }.configureEach { finalizedBy(verifyNativeKeyMountedAab) }
// Same artifact check for the store build: identical criteria, the store output paths.
val verifyNativeKeyMountedStoreApk = tasks.register("verifyNativeKeyMountedStoreApk") {
    doLast { checkNativeKeyDex(layout.buildDirectory.file("outputs/apk/store/app-store.apk").get().asFile) }
}
val verifyNativeKeyMountedStoreAab = tasks.register("verifyNativeKeyMountedStoreAab") {
    doLast { checkNativeKeyDex(layout.buildDirectory.file("outputs/bundle/store/app-store.aab").get().asFile) }
}
tasks.matching { it.name == "assembleStore" }.configureEach { finalizedBy(verifyNativeKeyMountedStoreApk) }
tasks.matching { it.name == "bundleStore" }.configureEach { finalizedBy(verifyNativeKeyMountedStoreAab) }

// The check looks at the whole task graph of this project, not only the requested names: a bundle or assemble aggregate
// (bundle, assemble, build, install, publish, package, check) reaches the release variant too, so it counts as release-like.
gradle.taskGraph.whenReady {
    val releaseLike = allTasks.any { t ->
        t.project == project && (
            Regex("(?i)(release|store)").containsMatchIn(t.name) ||
                Regex("^(assemble|bundle|build|install|publish|package|check|lint)$").matches(t.name)
            )
    }
    if (releaseLike && !chatSdkNativeKey) {
        throw GradleException("release/store artifact tasks require -PchatSdkNativeKey=true (BeamioShellRecord must be mounted; release rule 2026-11-17).")
    }
}
// the chat SDK version and its AAR SHA-256 are pinned in app/chat-sdk.lock. -PchatSdkVersion may be omitted;
// when given it must equal the lock. verifyChatSdkLock checks the resolved AAR bytes on every build.
val chatSdkLock: Map<String, String> = file("chat-sdk.lock").takeIf { it.isFile }?.readLines()
    ?.filter { it.isNotBlank() && !it.trimStart().startsWith("#") && it.contains("=") }
    ?.associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }
    ?: throw GradleException("app/chat-sdk.lock missing: the chat SDK must be pinned.")
val chatSdkLockedVersion: String = chatSdkLock["chat_sdk_version"]?.takeIf { it.isNotBlank() }
    ?: throw GradleException("app/chat-sdk.lock has no chat_sdk_version")
val chatSdkLockedSha: String = chatSdkLock["chat_sdk_aar_sha256"]?.lowercase()?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) }
    ?: throw GradleException("app/chat-sdk.lock has no valid chat_sdk_aar_sha256")
val chatSdkVersion: String = providers.gradleProperty("chatSdkVersion").orNull?.also {
    if (it != chatSdkLockedVersion) throw GradleException("-PchatSdkVersion=$it is not the pinned $chatSdkLockedVersion in app/chat-sdk.lock (update the lock in its own reviewed commit).")
} ?: chatSdkLockedVersion
val chatSdkFormalVersion = Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$").matches(chatSdkVersion)
// Plan N page record + legacy PGP migration (spec r3ay 25.52D). (2026-11-14, spec r3cx §25.52AZ.4): the
// window.BeamioShellRecord channel is part of release and store builds. Debug builds have it too unless -PplanN=false.
val planN = providers.gradleProperty("planN").orNull != "false"
// Expected embedded zip SHA-256 for BuildConfig.PWA_ZIP_SHA256 comes from pwa-embed.lock (written with
// the freeze manifest), never from the zip itself (same-sha-gate.md section 3 item 1). verifyPwaEmbedLock
// checks the zip against the lock on every build; a missing lock leaves the value blank, which the gate
// rejects and the store startup check treats as "load nothing".
val pwaEmbedLock: Map<String, String> = file("pwa-embed.lock").takeIf { it.isFile }?.readLines()
    ?.filter { it.isNotBlank() && !it.trimStart().startsWith("#") && it.contains("=") }
    ?.associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }
    ?: emptyMap()
val embeddedPwaZipSha256: String = pwaEmbedLock["zip_sha256"]?.lowercase()
    ?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) } ?: ""
// build-time identity of the embedded package, so a fast cold start can
// seed bridge trust without reading the APK ZIP. PWA_ZIP_VER is the lock's zip_ver (plain x.y.z only, else "").
// PWA_CONTENT_SHA256 is the content digest of src/main/assets/SilentPassUI.zip computed exactly like the runtime
// EmbeddedPwaBundleStore.contentLines after EmbeddedPwaZip.unzip: every non-directory entry (last one wins), __MACOSX/
// removed, the two .loaded-* marker names skipped, one line "path\u0000sha256(contents)" per file, sorted, each line
// plus "\n", SHA-256. It is computed only when every byte of the ZIP hashes to the lock's zip_sha256 (else ""), and
// verifyPwaContentConstant (after verifyPwaEmbedLock) fails the build when it is missing.
val embeddedPwaZipVer: String = pwaEmbedLock["zip_ver"]
    ?.takeIf { Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$").matches(it) } ?: ""
val embeddedPwaContentSha256: String = run {
    val zip = file("src/main/assets/SilentPassUI.zip")
    if (!zip.isFile || embeddedPwaZipSha256.isEmpty()) return@run ""
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    val bytes = zip.readBytes()
    if (hex(MessageDigest.getInstance("SHA-256").digest(bytes)) != embeddedPwaZipSha256) return@run ""
    val entries = LinkedHashMap<String, String>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
        var e = zis.nextEntry
        while (e != null) {
            if (!e.isDirectory) {
                val name = File(e.name).normalize().invariantSeparatorsPath
                if (name.startsWith("../") || name == ".." || File(name).isAbsolute) {
                    throw GradleException("SilentPassUI.zip entry escapes the bundle: ${e.name}")
                }
                entries[name] = hex(MessageDigest.getInstance("SHA-256").digest(zis.readBytes()))
            }
            zis.closeEntry()
            e = zis.nextEntry
        }
    }
    val markers = setOf(".loaded-sha256", ".loaded-content-sha256")
    val lines = entries.filterKeys { k -> k != "__MACOSX" && !k.startsWith("__MACOSX/") && k.substringAfterLast('/') !in markers }
        .map { (k, v) -> "$k\u0000$v" }
        .sorted()
    val all = MessageDigest.getInstance("SHA-256")
    lines.forEach { all.update((it + "\n").toByteArray(Charsets.UTF_8)) }
    hex(all.digest())
}
// Spec r3np §25.52Y.38 item 2 (a) / r3nq §25.52Y.41 item 3: capability bits come only from the formal V4 binding
// (formalFields, below). This build has no manifest source for them, so the list is empty. Test-only PWA properties
// are refused by verifyShellPwaVersion. Without a capability list, walletCredential and the shellRecordRead
// W-field read-back answer not_trusted.
val pwaCapabilities: List<String> = emptyList()
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

android {
    namespace = "com.beamio.app"
    // Beamio Opus JNI glue (links pinned jniLibs/libbeamio_opus.so). Locked for 16 KB pages.
    ndkVersion = "27.3.13750724"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        // Consumer website APK and store id.
        applicationId = "com.beamio.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 196
        versionName = "1.0.178"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Pinned libbeamio_opus.so ABIs (arm64 / v7a / x86_64).
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none")
            }
        }

        // SHA-256 of the bundled SilentPassUI.zip; the store bootstrap refuses to load anything else.
        // With -PpwaFreezeManifest the preBuild gate already requires this file to equal the frozen zip_sha256.
        buildConfigField("String", "PWA_ZIP_SHA256", "\"$embeddedPwaZipSha256\"")
        // content digest and version of that same package (build-time constants, see above).
        buildConfigField("String", "PWA_CONTENT_SHA256", "\"$embeddedPwaContentSha256\"")
        buildConfigField("String", "PWA_ZIP_VER", "\"$embeddedPwaZipVer\"")
        // §25.52Y.38 item 2 (a): capability bits of that same package and the zip_sha256 they are bound to ("" when none).
        buildConfigField("String", "PWA_CAPABILITIES", "\"${pwaCapabilities.joinToString(",")}\"")
        buildConfigField("String", "PWA_CAPABILITIES_ZIP_SHA256", "\"${if (pwaCapabilities.isEmpty()) "" else embeddedPwaZipSha256}\"")
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    buildFeatures {
        buildConfig = true
    }
    dependenciesInfo {
        // The website APK must rebuild byte for byte from its commit. The dependency block AGP adds to an APK's signing
        // block is encrypted afresh on every build, so it is left out of APKs. The store AAB keeps it (Play uses it); the
        // store universal APK is produced from the bundle and is unaffected.
        includeInApk = false
        includeInBundle = true
    }
    packaging {
        // bcprov, bcutil and bcpg each ship META-INF/LICENSE.md (same BC MIT text); keep one copy.
        resources { pickFirsts += setOf("META-INF/LICENSE.md") }
    }
    sourceSets {
        getByName("debug").res.directories.add("src/debugNsc/res")
        val nativeKeyDir = if (chatSdkNativeKey) "src/nativekeySdk/java" else "src/nativekeyNone/java"
        getByName("main").let { it.java.directories.add(nativeKeyDir); it.kotlin.directories.add(nativeKeyDir) }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                val storeRel = keystoreProperties.getProperty("storeFile")
                storeFile = androidInitNdefDir.resolve(storeRel)
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "PLAN_N", planN.toString())
            // Debug uses the default Android debug keystore. It does not share the release certificate,
            // so a debug build cannot install over a release-signed install; uninstall first (this erases local data).
        }
        release {
            buildConfigField("boolean", "PLAN_N", "true") // plan N channel in release/store
            // R8：缩小体积 + 生成 mapping；AGP 8.5+ 会将 mapping 打入 AAB，Play 可自动去混淆崩溃栈
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("store") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "PLAN_N", "true") // plan N channel in release/store
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        // Local unit tests call android.util.Log through EmbeddedPwaBundleStore.
        unitTests.isReturnDefaultValues = true
    }
}

/**
 * The shell serves the bundled PWA from the asset-loader root, so the zip must
 * come from `build:embedded` (`PUBLIC_URL=/`). A web build (homepage `/app`)
 * loads `/app/static/...` and shows only a broken icon (2026-11-05 test build).
 * Same rule as EmbeddedPwaBundleStore.indexHtmlUsesEmbeddedAssetPaths and
 * scripts/checkEmbeddedPwaZip.sh.
 */
val verifyEmbeddedPwaZip by tasks.registering {
    group = "verification"
    description = "Fail when assets/SilentPassUI.zip is a web build (/app/ asset paths)"
    val zipFile = layout.projectDirectory.file("src/main/assets/SilentPassUI.zip").asFile
    inputs.file(zipFile).withPropertyName("embeddedPwaZip")
    doLast {
        ZipFile(zipFile).use { zip ->
            val entry = zip.getEntry("index.html")
                ?: throw GradleException("$zipFile has no index.html at the zip root")
            val html = zip.getInputStream(entry).bufferedReader().readText()
            val webBuildRefs = Regex("""\b(?:src|href)\s*=\s*["']?(/app/[^"'\s>]*)""", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.groupValues[1] }.take(3).toList()
            if (webBuildRefs.isNotEmpty()) {
                throw GradleException(
                    "$zipFile is a web build: index.html loads ${webBuildRefs.joinToString()}. " +
                        "Rebuild SilentPassUI with build:embedded (PUBLIC_URL=/).",
                )
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyEmbeddedPwaZip) }

/**
 * Same-SHA build gate: assets/SilentPassUI.zip must equal pwa-embed.lock (zip_sha256, update.json ver),
 * and the lock must equal pwa-freeze-manifest.json when that copy is present. No skip property.
 */
val verifyPwaEmbedLock by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fail unless the embedded PWA zip is the one recorded in pwa-embed.lock"
    val gate = rootProject.file("scripts/verify-android-pwa-embed-lock.sh")
    val appDir = projectDir
    inputs.file(layout.projectDirectory.file("src/main/assets/SilentPassUI.zip"))
    outputs.upToDateWhen { false }
    doFirst {
        if (!gate.isFile) throw GradleException("PWA embed lock gate missing: $gate. Packaging refused.")
        commandLine(gate.path, "--app-dir", appDir.path)
    }
}
tasks.named("preBuild") { dependsOn(verifyPwaEmbedLock) }
// the content constant must exist whenever the lock exists (it is derived only from a ZIP whose every
// byte matches the lock's zip_sha256); otherwise a fast cold start could not seed trust and the build is refused.
val verifyPwaContentConstant by tasks.registering {
    mustRunAfter(verifyPwaEmbedLock)
    doLast {
        if (embeddedPwaZipSha256.isNotEmpty() && embeddedPwaContentSha256.isEmpty()) {
            throw GradleException("PWA_CONTENT_SHA256 missing: src/main/assets/SilentPassUI.zip does not match pwa-embed.lock zip_sha256")
        }
        println("{\"gate\":\"pwa-content-constant\",\"result\":\"PASS\",\"zip_ver\":\"$embeddedPwaZipVer\",\"content_sha256\":\"${embeddedPwaContentSha256.take(8)}\"}")
    }
}
tasks.named("preBuild") { dependsOn(verifyPwaContentConstant) }

/**
 * PWA version gate (since 2026-11-11): the shell must embed the latest
 * released PWA (live https://beamio.ca/app/update.json, same ZIP bytes) or a
 * strictly higher version that is an approved release. Runs scripts/verify-shell-pwa-version.sh on every build;
 * a missing script or any failure stops the build.
 *   Approved higher release: -PpwaApprovedVer=X -PpwaApprovedSha=HEX -PpwaApproval="record"
 *   Delegated formal freeze: app/pwa-freeze-manifest.json, checked by the gate itself.
 *   Test-only properties are refused by verifyShellPwaVersion.
 */
// Refused PWA gate inputs (D29b): the GATE camel-case names of the shared identifier list, plus the freeze input. The
// refusal itself runs at execution in verifyShellPwaVersion; the list must not name an accepted input in a GATE entry.
val identifierListFile = rootProject.file("scripts/qa-identifier-list.json")
val pwaRefusedInputs: List<String> = run {
    val identifierList = JsonSlurper().parse(identifierListFile) as Map<*, *>
    val listed = (identifierList["literal"] as List<*>).map { it as Map<*, *> }
        .filter { (it["class"] as String).substringAfterLast("-") == "GATE" }
        .map { it["token"] as String }
        .filter { Regex("[A-Za-z][A-Za-z0-9]*").matches(it) }
    (listed + "pwaFreezeManifest").distinct().sorted()
}
val pwaFreezeManifest = providers.gradleProperty("pwaFreezeManifest").orNull
// Gate pins (ORDER 2026-11-21T2335Z): the shared PWA gate scripts must be byte-identical to the pinned SHA-256 values in
// scripts/gate-pins.sha256 before any PWA gate runs. A mismatch refuses the build.
val verifyPwaGatePins by tasks.registering {
    group = "verification"
    description = "Fail unless the PWA gate scripts match scripts/gate-pins.sha256"
    doFirst {
        val pins = rootProject.file("scripts/gate-pins.sha256")
        if (!pins.isFile) throw GradleException("gate pins missing: $pins (build refused)")
        var checked = 0
        pins.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size != 2) throw GradleException("bad gate pin line: $line")
            val want = parts[0].lowercase()
            val name = parts[1]
            val f = rootProject.file("scripts/$name")
            if (!f.isFile) throw GradleException("gate script missing: $f (build refused)")
            val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
            if (got != want) throw GradleException("gate script $name sha256 $got is not the pinned $want (build refused)")
            checked++
        }
        if (checked == 0) throw GradleException("gate pins file lists no scripts (build refused)")
    }
}

val verifyShellPwaVersion by tasks.registering {
    dependsOn(verifyPwaGatePins)
    group = "verification"
    description = "Fail unless the embedded PWA is the released one, an approved higher release, or a marked unreleased test"
    val gate = rootProject.file("scripts/verify-shell-pwa-version.sh")
    val appDir = projectDir
    outputs.upToDateWhen { false }
    doFirst {
        if (!gate.isFile) {
            throw GradleException("PWA version gate missing: $gate. Packaging refused (export scripts/verify-shell-pwa-version.sh with the shell).")
        }
        val args = mutableListOf(gate.path, "android-prebuild", "--app-dir", appDir.path)
        val approvedVer = providers.gradleProperty("pwaApprovedVer").orNull
        if (approvedVer != null) {
            args += listOf(
                "--approved-ver", approvedVer,
                "--approved-sha", providers.gradleProperty("pwaApprovedSha").orNull ?: "",
                "--approval", providers.gradleProperty("pwaApproval").orNull ?: "",
            )
        }
        if (pwaRefusedInputs.any { providers.gradleProperty(it).isPresent }) {
            throw GradleException("${pwaRefusedInputs.joinToString(", ") { "-P$it" }} are refused by this build: the PWA gate takes the released ZIP, an approved release (-PpwaApprovedVer) or the delegated freeze manifest only.")
        }
        // Caller contract (ORDER 2026-11-21T2335Z items 2-4): run the gate, run the single-ZIP gate, then let
        // scripts/android-gate-decision.sh decide. Variant comes from the requested tasks; release accepts only exit 0.
        val gateRc = ProcessBuilder(args).directory(rootProject.projectDir).inheritIO().start().waitFor()
        val zipSha = MessageDigest.getInstance("SHA-256").digest(File(appDir, "src/main/assets/SilentPassUI.zip").readBytes())
            .joinToString("") { "%02x".format(it) }
        val singleZipRc = ProcessBuilder(
            rootProject.file("scripts/verify-android-single-zip.sh").path, "prebuild",
            "--app-dir", appDir.path, "--sha256", zipSha,
        ).directory(rootProject.projectDir).inheritIO().start().waitFor()
        val taskNames = gradle.startParameter.taskNames.joinToString(" ")
        val isRelease = listOf("Release", "Store", "Bundle").any { taskNames.contains(it, ignoreCase = true) }
        val variant = when {
            isRelease -> "release"
            else -> "unknown"
        }
        val decision = ProcessBuilder(
            rootProject.file("scripts/android-gate-decision.sh").path,
            "--variant", variant,
            // Frozen wiring (2026-11-22): a frozen input is either -PpwaFreezeManifest (refused above) or the shell-root
            // app/pwa-freeze-manifest.json (delegated freeze).
            "--frozen-requested",
            if (pwaFreezeManifest != null || file("pwa-freeze-manifest.json").isFile) "1" else "0",
            "--gate-rc", gateRc.toString(),
            "--singlezip-rc", singleZipRc.toString(),
        ).directory(rootProject.projectDir).inheritIO().start().waitFor()
        if (decision != 0) {
            throw GradleException("PWA gate refused (gate rc=$gateRc, single-ZIP rc=$singleZipRc, variant=$variant)")
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyShellPwaVersion) }

/**
 * Store gate (ota-integrity-plan.md, plan A): after R8, the `store` dex must hold no update URL,
 * update daemon, update-available event, capability bit or `applyEmbeddedPwaUpdate` bridge method.
 * No skip property: packaging a store APK or AAB always runs it, and a missing tool fails the build.
 */
val verifyStoreNoOta by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fail if the store build dex contains any remote PWA update path"
    val gate = rootProject.file("scripts/verify-android-store-no-ota.sh")
    val dexDir = layout.buildDirectory.dir("intermediates/dex/store/minifyStoreWithR8")
    val sdkDir = androidComponents.sdkComponents.sdkDirectory
    outputs.upToDateWhen { false }
    doFirst {
        if (!gate.isFile) throw GradleException("Store OTA gate missing: $gate. Packaging refused.")
        if (!dexDir.get().asFile.isDirectory) throw GradleException("Store dex not found: ${dexDir.get().asFile}")
        environment("ANDROID_HOME", sdkDir.get().asFile.path)
        commandLine(gate.path, dexDir.get().asFile.path)
    }
}
/**
 * Same no-update gate on the release build: same script and default expectation as the store gate
 * (no OTA markers), applied to the release dex after R8.
 */
val verifyReleaseNoOta by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fail if the release build dex contains any remote PWA update path"
    val gate = rootProject.file("scripts/verify-android-store-no-ota.sh")
    val dexDir = layout.buildDirectory.dir("intermediates/dex/release/minifyReleaseWithR8")
    val sdkDir = androidComponents.sdkComponents.sdkDirectory
    outputs.upToDateWhen { false }
    doFirst {
        if (!gate.isFile) throw GradleException("Release OTA gate missing: $gate. Packaging refused.")
        if (!dexDir.get().asFile.isDirectory) throw GradleException("Release dex not found: ${dexDir.get().asFile}")
        environment("ANDROID_HOME", sdkDir.get().asFile.path)
        commandLine(gate.path, dexDir.get().asFile.path)
    }
}
tasks.configureEach {
    when (name) {
        "minifyStoreWithR8" -> finalizedBy(verifyStoreNoOta)
        "packageStore", "packageStoreBundle", "signStoreBundle" -> dependsOn(verifyStoreNoOta)
        "minifyReleaseWithR8" -> finalizedBy(verifyReleaseNoOta)
        "packageRelease", "packageReleaseBundle", "signReleaseBundle" -> dependsOn(verifyReleaseNoOta)
    }
}
afterEvaluate { verifyStoreNoOta.configure { dependsOn("minifyStoreWithR8") } }
afterEvaluate { verifyReleaseNoOta.configure { dependsOn("minifyReleaseWithR8") } }

/**
 * The resolved chat SDK AAR must have the SHA-256 pinned in app/chat-sdk.lock. Runs before every build; there is
 * no skip property. A non-formal lock (version not plain x.y.z) also blocks packaging a store APK or AAB.
 */
val chatSdkAarCoordinate = "network.conet:chat:$chatSdkVersion@aar"
val chatSdkAarFiles by lazy {
    configurations.detachedConfiguration(dependencies.create(chatSdkAarCoordinate)).apply { isTransitive = false }
}
fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
    .joinToString("") { "%02x".format(it) }
fun verifiedChatSdkAar(): File {
    val aar = chatSdkAarFiles.singleFile
    val sha = sha256(aar)
    if (sha != chatSdkLockedSha) {
        throw GradleException("chat SDK $chatSdkAarCoordinate sha256 $sha != app/chat-sdk.lock $chatSdkLockedSha. Build refused.")
    }
    return aar
}
val verifyChatSdkLock by tasks.registering {
    group = "verification"
    description = "Fail unless the resolved chat SDK AAR matches app/chat-sdk.lock"
    outputs.upToDateWhen { false }
    doLast {
        verifiedChatSdkAar()
        logger.lifecycle("{\"gate\":\"chat-sdk-lock\",\"result\":\"PASS\",\"version\":\"$chatSdkVersion\",\"aar_sha256\":\"$chatSdkLockedSha\"}")
    }
}
val verifyChatSdkFormalForStore by tasks.registering {
    group = "verification"
    description = "Fail packaging a store build whose chat SDK lock is not a formal public pin (plain x.y.z + AAR sha)"
    doLast {
        if (!chatSdkFormalVersion) {
            throw GradleException("app/chat-sdk.lock must pin a formal public chat SDK (plain x.y.z): store packaging refused.")
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyChatSdkLock) }
tasks.configureEach {
    if (name == "packageStore" || name == "packageStoreBundle" || name == "signStoreBundle") dependsOn(verifyChatSdkFormalForStore)
}

// Formal V4 capability binding is deliberately separate from the older test manifest path above.
// The shared freeze verifier currently accepts only the legacy manifest schema: it returns no V4 bit.
// A v2 manifest can become eligible only after the shared verifier and its pin are reviewed separately.
val voiceV4FormalScriptSha = "5a704d7f0ec9a0dbab41d90ce253f8da6d4105492a4018e91d839e8144522713"
// Test-input names the formal checker refuses: the camel-case SWITCH and GATE names of the shared identifier list,
// plus the non-listed names. scripts/voice-v4-formal-binding.py derives the same set.
val voiceV4FormalTestProperties: Set<String> = run {
    val identifierList = JsonSlurper().parse(identifierListFile) as Map<*, *>
    val listed = (identifierList["literal"] as List<*>).map { it as Map<*, *> }
        .filter { (it["class"] as String).substringAfterLast("-") in setOf("SWITCH", "GATE") }
        .map { it["token"] as String }
        .filter { Regex("[A-Za-z][A-Za-z0-9]*").matches(it) }
    listed.toSet() + setOf(
        "pwaFreezeManifest", "chatSdkLocalRepo", "otaManifestUrl", "remotePwaUpdate",
        "pwaApprovedVer", "pwaApprovedSha", "pwaApproval",
    )
}
fun voiceV4TestInputs(): List<String> = voiceV4FormalTestProperties.filter { providers.gradleProperty(it).isPresent }.sorted()
fun voiceV4FormalBinding(): Map<String, Any?> {
    val script = rootProject.file("scripts/voice-v4-formal-binding.py")
    if (!script.isFile) throw GradleException("formal V4 binding checker missing")
    val scriptSha = sha256(script)
    if (scriptSha != voiceV4FormalScriptSha) throw GradleException("formal V4 binding checker pin mismatch")
    val command = mutableListOf("python3", "-I", script.path, "--app-dir", projectDir.path,
        "--resolved-aar", verifiedChatSdkAar().path)
    voiceV4TestInputs().forEach { command += listOf("--test-input", it) }
    val process = ProcessBuilder(command).directory(rootProject.projectDir).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (process.waitFor() != 0) throw GradleException("formal V4 binding refused: ${output.trim()}")
    @Suppress("UNCHECKED_CAST")
    val result = JsonSlurper().parseText(output) as? Map<String, Any?>
        ?: throw GradleException("formal V4 binding checker returned no object")
    if (result["result"] != "PASS" && result["result"] != "NO_V4")
        throw GradleException("formal V4 binding checker did not pass")
    if (result["result"] == "NO_V4" && result["capabilities"] != emptyList<String>())
        throw GradleException("unverified legacy manifest returned capabilities")
    return result
}
val voiceV4FormalResult by lazy { voiceV4FormalBinding() }
fun verifyTerminalPwaInput(mode: String, artifact: File) {
    val script = rootProject.file("scripts/verify-android-formal-packaging-input.py")
    if (!script.isFile || sha256(script) != "c34b339a4b748324a98c1e2a568917dd470719c2ebf025f8eb9f08e7d39933c8") {
        throw GradleException("formal terminal PWA input verifier pin mismatch")
    }
    val process = ProcessBuilder("python3", "-I", script.path, mode, artifact.path, "--sha256", embeddedPwaZipSha256)
        .directory(rootProject.projectDir).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() != 0) throw GradleException("formal terminal PWA input refused: $output")
    logger.lifecycle(output)
}
fun requireVoiceV4FormalBinding() {
    // The formal-binding script rejects the cancelled non-formal lock key.
    // Gradle checks plain x.y.z + commits; the Python checker refuses if that cancelled key is present.
    if (!chatSdkFormalVersion) {
        throw GradleException("formal release/store packaging requires a formal public chat SDK pin (plain x.y.z)")
    }
    val commitId = Regex("[0-9a-f]{40}")
    if (listOf("chat_sdk_source_commit", "chat_sdk_code_commit").any {
            chatSdkLock[it]?.matches(commitId) != true
        }
    ) {
        throw GradleException("formal release/store packaging requires a formal SDK version and source/code commits")
    }
    if (voiceV4TestInputs().isNotEmpty()) throw GradleException("formal release/store packaging refuses test properties: ${voiceV4TestInputs()}")
    if (voiceV4FormalBinding() != voiceV4FormalResult) {
        throw GradleException("formal V4 binding changed during this build")
    }
}
val verifyVoiceV4FormalBinding by tasks.registering {
    group = "verification"
    description = "Reject formal release/store packaging without the same approved V4 binding decision"
    dependsOn(verifyChatSdkLock)
    outputs.upToDateWhen { false }
    doLast { requireVoiceV4FormalBinding() }
}

/**
 * Frozen-source gate for formal builds (release and store only): before the build starts, the frozen-source checker must
 * report zero gated hits on HEAD, and its negative controls must pass. Debug builds never run it.
 */
val verifyFrozenSourceGate by tasks.registering {
    group = "verification"
    description = "Refuse formal release/store builds unless HEAD has zero gated hits and the checker controls pass"
    val checker = rootProject.file("scripts/qa-freeze-check.py")
    val controls = rootProject.file("scripts/test-qa-freeze-check.py")
    val repo = rootProject.projectDir
    outputs.upToDateWhen { false }
    doLast {
        if (!checker.isFile || !controls.isFile) throw GradleException("frozen-source checker or its controls missing: formal build refused")
        val gateRc = ProcessBuilder("python3", "-I", checker.path, "--repo", repo.path, "--commit", "HEAD", "--gate")
            .directory(repo).inheritIO().start().waitFor()
        if (gateRc != 0) throw GradleException("frozen-source check refused: gated hits on HEAD (rc=$gateRc)")
        val controlRc = ProcessBuilder("python3", "-I", controls.path).directory(repo).inheritIO().start().waitFor()
        if (controlRc != 0) throw GradleException("frozen-source negative controls failed (rc=$controlRc)")
    }
}
tasks.matching { it.name == "preReleaseBuild" || it.name == "preStoreBuild" }.configureEach { dependsOn(verifyFrozenSourceGate) }

// AGP 9 creates host unit tests for the test build type only; also run them for `store`
// (testStoreUnitTest proves the update daemon is not on the store classpath).
androidComponents {
    // AGP selects the actual build type; task-name text never authorizes capabilities.
    // Non-public SDKs and any test input leave formal BuildConfig fields empty, including direct
    // generateReleaseBuildConfig/generateStoreBuildConfig and testReleaseUnitTest calls.
    fun formalFields(variant: com.android.build.api.variant.Variant) {
        val buildConfigFields = variant.buildConfigFields
            ?: throw GradleException("formal BuildConfig fields are unavailable for ${variant.name}")
        val caps = providers.provider {
            if (!chatSdkFormalVersion || voiceV4TestInputs().isNotEmpty()) ""
            else {
                val raw = voiceV4FormalResult["capabilities"] as? List<*>
                    ?: throw GradleException("formal V4 binding has no capability list")
                if (raw.any { it != "voice.v4.native-answer-generation" })
                    throw GradleException("formal V4 binding returned an unrecognized capability")
                raw.joinToString(",")
            }
        }
        val capabilityZipSha = caps.map {
            if (it.isEmpty()) "" else voiceV4FormalResult["zip_sha256"]?.toString()
                ?: throw GradleException("formal V4 binding has no ZIP SHA256")
        }
        buildConfigFields.put("PWA_CAPABILITIES", caps.map {
            com.android.build.api.variant.BuildConfigField("String", "\"$it\"", "Formal frozen PWA capabilities")
        })
        buildConfigFields.put("PWA_CAPABILITIES_ZIP_SHA256", capabilityZipSha.map {
            com.android.build.api.variant.BuildConfigField("String", "\"$it\"", "Approved formal ZIP SHA256")
        })

        val variantSuffix = variant.name.replaceFirstChar { it.uppercaseChar() }
        val generatorName = "generate${variantSuffix}BuildConfig"
        val generator = tasks.matching { it.name == generatorName }
        val mergedAssets = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.ASSETS)
        val apkPackage = "package$variantSuffix"
        val bundlePackage = "package${variantSuffix}Bundle"
        val bundleSign = "sign${variantSuffix}Bundle"
        val packagingNames = setOf(apkPackage, bundlePackage, bundleSign)
        val terminalProducers = mapOf(apkPackage to "compress${variantSuffix}Assets", bundleSign to bundlePackage)
        val requiredTasks = listOf(
            generatorName, "merge${variantSuffix}Assets", "verifyChatSdkLock", "verifyPwaEmbedLock",
            "verifyPwaGatePins", "verifyShellPwaVersion", "verifyVoiceV4FormalBinding",
        )
        val taskPrefix = "${project.path}:"
        gradle.taskGraph.whenReady {
            if (packagingNames.any { hasTask(taskPrefix + it) }) {
                val activeProducers = terminalProducers.filterKeys { hasTask(taskPrefix + it) }.values
                val missing = (requiredTasks + activeProducers).distinct().filterNot { hasTask(taskPrefix + it) }
                if (missing.isNotEmpty()) {
                    throw GradleException("formal ${variant.name} packaging requires tasks in the build graph: ${missing.joinToString()}")
                }
            }
        }
        verifyVoiceV4FormalBinding.configure { mustRunAfter(generator) }
        tasks.configureEach {
            if (name in packagingNames) {
                dependsOn(generator, verifyVoiceV4FormalBinding)
                inputs.dir(mergedAssets)
                if (name in terminalProducers) {
                    dependsOn(terminalProducers.getValue(name))
                    outputs.doNotCacheIf("Formal packaging verifies the consumed PWA asset before writing") { true }
                    outputs.upToDateWhen { false }
                }
                doFirst {
                    requireVoiceV4FormalBinding()
                    val config = generator.single().outputs.files.asFileTree.matching { include("**/BuildConfig.java") }.singleFile
                    val lines = config.readLines().map(String::trim).toSet()
                    val requiredFields = mapOf(
                        "PWA_ZIP_SHA256" to embeddedPwaZipSha256,
                        "PWA_CAPABILITIES" to caps.get(),
                        "PWA_CAPABILITIES_ZIP_SHA256" to capabilityZipSha.get(),
                    )
                    if (requiredFields.any { (key, value) -> "public static final String $key = \"$value\";" !in lines }) {
                        throw GradleException("generated ${variant.name} BuildConfig does not match the formal PWA binding")
                    }
                    val assetDir = mergedAssets.get().asFile
                    val expectedZip = assetDir.resolve("SilentPassUI.zip")
                    val zipFiles = assetDir.walkTopDown().filter { it.isFile && it.extension.equals("zip", ignoreCase = true) }.toList()
                    if (zipFiles != listOf(expectedZip) ||
                        sha256(expectedZip) != embeddedPwaZipSha256
                    ) {
                        throw GradleException("merged ${variant.name} assets do not contain exactly the locked PWA ZIP")
                    }
                    when (name) {
                        apkPackage -> {
                            val apk = this as? com.android.build.gradle.tasks.PackageAndroidArtifact
                                ?: throw GradleException("formal APK asset input is unavailable for $path")
                            verifyTerminalPwaInput("apk-compressed-assets", apk.assets.get().asFile)
                        }
                        bundleSign -> {
                            val signer = this as? com.android.build.gradle.internal.tasks.FinalizeBundleTask
                                ?: throw GradleException("formal AAB intermediate input is unavailable for $path")
                            verifyTerminalPwaInput("aab-intermediary", signer.intermediaryBundleFile.get().asFile)
                        }
                    }
                }
            }
        }
    }
    onVariants(selector().withBuildType("release")) { formalFields(it) }
    onVariants(selector().withBuildType("store")) { formalFields(it) }
    // release also gets host unit tests (src/testRelease checks the release build shape).
    beforeVariants(selector().withBuildType("release")) { variant ->
        (variant as? com.android.build.api.variant.HasHostTestsBuilder)
            ?.hostTests?.get(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE)
            ?.enable = true
    }
    beforeVariants(selector().withBuildType("store")) { variant ->
        (variant as? com.android.build.api.variant.HasHostTestsBuilder)
            ?.hostTests?.get(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE)
            ?.enable = true
    }
}

/** Same as run-debug.sh — bypasses stale IDE applicationId (com.beamio.caehtrees). */
tasks.register<Exec>("launchDebug") {
    group = "application"
    description = "Install debug APK and start com.beamio.app.MainActivity"
    dependsOn("installDebug")
    commandLine(
        "adb",
        "shell",
        "am",
        "start",
        "-n",
        "com.beamio.app/com.beamio.app.MainActivity",
    )
}

dependencies {
    // Native Conet Chat module (listen / send / history / presence / hybrid signing).
    // Same role as the SwiftPM `chat-sdk-ios` package: https://github.com/CoNET-project/chat-sdk-android
    // Version pinned in app/chat-sdk.lock; the local maven dir comes from -PchatSdkLocalRepo (settings.gradle.kts).
    // The native-key line also needs -PchatSdkNativeKey=true.
    implementation("network.conet:chat:$chatSdkVersion")
    // Native route-key OpenPGP for call frames/control (off the WebView main thread).
    // BC 1.87 for every BC artifact (store runtime classpath resolves only 1.87; checked in the receipt).
    implementation("org.bouncycastle:bcpg-jdk18on:1.87")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcutil-jdk18on:1.87")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity)
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // In-call video uplink (front camera → JPEG frames, same wire as iOS).
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    // Deferred deep link after Play install (merchant detail after onboarding)
    implementation("com.android.installreferrer:installreferrer:2.2")
    // Offline chat → FCM badge (replace app/google-services.json with Firebase Console export)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    testImplementation(libs.junit)
    // Real org.json for local unit tests (android.jar only ships stubs).
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

