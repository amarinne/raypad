package com.ez.flipperremote

import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.nfc.RootNfcUidController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Mechanical checks enforcing core project boundaries:
 * - Side-by-side applicationId (`com.ez.raypad`)
 * - Zero telemetry, analytics, GMS, or Sentry dependencies
 * - Opt-in root (`su`) isolation, non-root startup path, and 1-tap stock rollback
 * - Offline phone IR & HCE independence from Official Flipper bridge and network/BLE
 * - Standard Flipper library extensions and folder layout
 * - License guard (no LGPL or IRremoteESP8266 source imports)
 * - Gitignore guard for private captures, dumps, and keystores
 * - Release APK asset packaging verifier (`assets/irdb-index.json`)
 */
class ProjectInvariantsTest {

    private val appDir: File = File(".").canonicalFile
    private val repoRoot: File = appDir.parentFile ?: error("Expected :app module under repo root")

    @Test
    fun repositoryPassesAllMechanicalInvariants() {
        assertEquals("com.ez.raypad", BuildConfig.APPLICATION_ID)
        assertTrue(
            "Side-by-side applicationId check failed: ${checkApplicationId(File(appDir, "build.gradle.kts").readText())}",
            checkApplicationId(File(appDir, "build.gradle.kts").readText()).isEmpty(),
        )

        val gradleFiles = listOf(
            File(appDir, "build.gradle.kts"),
            File(repoRoot, "build.gradle.kts"),
            File(repoRoot, "settings.gradle.kts"),
        )
        val telemetryViolations = checkZeroTelemetry(
            gradleFiles = gradleFiles,
            kotlinFiles = kotlinMainSources(appDir),
        )
        assertTrue("Telemetry/GMS violations: $telemetryViolations", telemetryViolations.isEmpty())

        val rootViolations = checkOptInRootIsolation(appDir)
        assertTrue("Opt-in root violations: $rootViolations", rootViolations.isEmpty())

        val hasRollback = RootNfcUidController::class.java.declaredMethods.any {
            it.name == "restoreStockConfig" || it.name.startsWith("restoreStockConfig-")
        }
        assertTrue("RootNfcUidController must provide restoreStockConfig() rollback", hasRollback)

        val offlineViolations = checkOfflineIrAndHceIndependence(appDir)
        assertTrue("Offline IR/HCE independence violations: $offlineViolations", offlineViolations.isEmpty())

        val storageViolations = checkFlipperLibraryContract(
            kinds = ItemKind.entries,
            repositorySource = File(appDir, "src/main/java/com/ez/flipperremote/storage/LibraryRepository.kt").readText(),
        )
        assertTrue("Flipper library storage violations: $storageViolations", storageViolations.isEmpty())

        val licenseViolations = checkRestrictedLicenses(kotlinMainSources(appDir))
        assertTrue("Restricted license violations: $licenseViolations", licenseViolations.isEmpty())

        val gitignoreViolations = checkGitignoreRules(File(repoRoot, ".gitignore").readText())
        assertTrue("Gitignore violations: $gitignoreViolations", gitignoreViolations.isEmpty())

        val manifestText = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml <queries> must declare Mi Remote for Android 11+ package visibility",
            manifestText.contains("""android:name="com.duokan.phone.remotecontroller""""),
        )
    }

    @Test
    fun applicationIdGuardRejectsCollisionAndAcceptsSideBySideId() {
        assertTrue(checkApplicationId("""applicationId = "com.ez.raypad"""").isEmpty())
        val bad = checkApplicationId("""applicationId = "com.flipperdevices.app"""")
        assertFalse("Expected collision to be rejected", bad.isEmpty())
    }

    @Test
    fun zeroTelemetryGuardRejectsForbiddenDepsAndAcceptsCleanGradle() {
        val tmp = Files.createTempDirectory("inv-telemetry-").toFile()
        try {
            val cleanGradle = File(tmp, "clean.gradle.kts").apply {
                writeText("""implementation("androidx.compose.material3:material3:1.4.0")""")
            }
            val cleanKt = File(tmp, "Clean.kt").apply {
                writeText("package com.ez.flipperremote\nclass Clean")
            }
            assertTrue(checkZeroTelemetry(listOf(cleanGradle), listOf(cleanKt)).isEmpty())

            val badGradle = File(tmp, "bad.gradle.kts").apply {
                writeText(
                    """
                    implementation("io.sentry:sentry-android:7.14.0")
                    implementation("com.google.android.gms:play-services-base:18.5.0")
                    """.trimIndent(),
                )
            }
            val badKt = File(tmp, "BadTelemetry.kt").apply {
                writeText("package com.ez.flipperremote\nimport io.sentry.Sentry\nclass BadTelemetry")
            }
            val violations = checkZeroTelemetry(listOf(badGradle), listOf(cleanKt, badKt))
            assertTrue("Expected sentry, gms, and kotlin import violations, got $violations", violations.size >= 3)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun optInRootGuardRejectsStartupSuAndAcceptsAllowlistedControllers() {
        val tmp = Files.createTempDirectory("inv-root-").toFile()
        try {
            val mainJava = File(tmp, "src/main/java/com/ez/flipperremote").apply { mkdirs() }
            File(mainJava, "FlipperRemoteApp.kt").writeText("class FlipperRemoteApp { fun onCreate() {} }")
            File(mainJava, "MainActivity.kt").writeText("class MainActivity { fun onCreate() {} }")
            val uiDir = File(mainJava, "ui").apply { mkdirs() }
            File(uiDir, "MainViewModel.kt").writeText(
                """
                class MainViewModel {
                    init { loadLibrary() }
                    fun refreshEnvironment() { checkStatus() }
                }
                """.trimIndent(),
            )
            val nfcDir = File(mainJava, "nfc").apply { mkdirs() }
            File(nfcDir, "RootNfcUidController.kt").writeText(
                """
                class RootNfcUidController {
                    fun run() { ProcessBuilder("su", "-c", "id") }
                }
                """.trimIndent(),
            )
            assertTrue(checkOptInRootIsolation(tmp).isEmpty())

            // Violation 1: unallowlisted file calls su
            File(mainJava, "Rogues.kt").writeText("""class Rogues { fun bad() = ProcessBuilder("su", "-c", "id") }""")
            // Violation 2: startup path invokes root action
            File(mainJava, "MainActivity.kt").writeText("class MainActivity { fun onCreate() { applyStaticUid() } }")
            val violations = checkOptInRootIsolation(tmp)
            assertTrue("Expected at least 2 root isolation violations, got $violations", violations.size >= 2)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun offlineIrAndHceGuardRejectsBridgeOrNetworkImports() {
        val tmp = Files.createTempDirectory("inv-offline-").toFile()
        try {
            val irDir = File(tmp, "src/main/java/com/ez/flipperremote/ir").apply { mkdirs() }
            val nfcDir = File(tmp, "src/main/java/com/ez/flipperremote/nfc").apply { mkdirs() }
            File(irDir, "PhoneIrTransmitter.kt").writeText("package com.ez.flipperremote.ir\nimport android.hardware.ConsumerIrManager")
            File(irDir, "IrProtocolEncoder.kt").writeText("package com.ez.flipperremote.ir\nobject IrProtocolEncoder")
            File(irDir, "IrSignal.kt").writeText("package com.ez.flipperremote.ir\nobject IrFileCodec")
            File(irDir, "IrPrimarySignalSelector.kt").writeText("package com.ez.flipperremote.ir\nobject IrPrimarySignalSelector")
            File(nfcDir, "FlipperHostApduService.kt").writeText("package com.ez.flipperremote.nfc\nimport android.nfc.cardemulation.HostApduService")
            File(nfcDir, "Type4NdefApduProcessor.kt").writeText("package com.ez.flipperremote.nfc\nobject Type4NdefApduProcessor")
            assertTrue(checkOfflineIrAndHceIndependence(tmp).isEmpty())

            File(irDir, "PhoneIrTransmitter.kt").writeText(
                "package com.ez.flipperremote.ir\nimport com.ez.flipperremote.flipper.OfficialFlipperBridge\nimport java.net.HttpURLConnection",
            )
            val violations = checkOfflineIrAndHceIndependence(tmp)
            assertTrue("Expected offline boundary violations, got $violations", violations.size >= 2)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun flipperLibraryContractRejectsBrokenFoldersAndAcceptsStandardLayout() {
        val goodRepo = """private val libraryRoot = File(context.filesDir, "library").apply { mkdirs() }"""
        assertTrue(checkFlipperLibraryContract(ItemKind.entries, goodRepo).isEmpty())

        val badRepo = """private val libraryRoot = File(context.filesDir, "custom_db")"""
        assertFalse(checkFlipperLibraryContract(ItemKind.entries, badRepo).isEmpty())
    }

    @Test
    fun restrictedLicenseGuardRejectsLgplSourceAndAcceptsCleanKotlin() {
        val tmp = Files.createTempDirectory("inv-license-").toFile()
        try {
            val clean = File(tmp, "CleanAc.kt").apply { writeText("package com.ez.flipperremote.ac\nobject CleanAc") }
            assertTrue(checkRestrictedLicenses(listOf(clean)).isEmpty())

            val bad = File(tmp, "CopiedAc.kt").apply {
                writeText("// Ported from IRremoteESP8266 under GNU Lesser General Public License\nobject CopiedAc")
            }
            assertFalse(checkRestrictedLicenses(listOf(bad)).isEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun gitignoreGuardRejectsMissingPrivatePathsAndAcceptsCompleteRules() {
        val good = "/local/\n*.apk\n*.jks\n*.keystore\n"
        assertTrue(checkGitignoreRules(good).isEmpty())

        val bad = "*.apk\n"
        val violations = checkGitignoreRules(bad)
        assertTrue("Expected missing /local/, *.jks, *.keystore, got $violations", violations.size == 3)
    }

    @Test
    fun apkAssetVerifierRejectsMissingIndexAndAcceptsValidApkZip() {
        val tmp = Files.createTempDirectory("inv-apk-").toFile()
        try {
            val badApk = File(tmp, "bad.apk")
            ZipOutputStream(badApk.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write("manifest".toByteArray())
                zos.closeEntry()
            }
            assertFalse(checkApkHasBundledIrdbIndex(badApk).isEmpty())

            val goodApk = File(tmp, "good.apk")
            ZipOutputStream(goodApk.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("assets/irdb-index.json"))
                zos.write("""{"schema":3,"entries":[]}""".toByteArray())
                zos.closeEntry()
            }
            assertTrue(checkApkHasBundledIrdbIndex(goodApk, minBytes = 10L).isEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    companion object {
        private val FORBIDDEN_GRADLE_TELEMETRY_TOKENS = listOf(
            "firebase",
            "crashlytics",
            "sentry",
            "analytics",
            "com.google.android.gms",
            "play-services",
            "mixpanel",
            "amplitude",
            "bugsnag",
            "appcenter",
            "flurry",
        )

        private val FORBIDDEN_KOTLIN_IMPORT_PREFIXES = listOf(
            "com.google.firebase",
            "io.sentry",
            "com.google.android.gms",
            "com.mixpanel",
            "com.amplitude",
            "com.bugsnag",
            "com.microsoft.appcenter",
            "com.flurry",
            "com.google.analytics",
        )

        private val ALLOWLISTED_SU_FILES = setOf(
            "RootNfcUidController.kt",
            "OfficialFlipperBridge.kt",
            "MiRemoteImporter.kt",
            "HyperOsLockScreenShortcut.kt",
        )

        private val STARTUP_FORBIDDEN_CALLS = listOf(
            "applyStaticUid(",
            "pullFromOfficialFlipper(",
            "importMiRemote(",
            "pinLockScreenShortcut(",
            """ProcessBuilder("su"""",
        )

        private val OFFLINE_CORE_FILES = listOf(
            "src/main/java/com/ez/flipperremote/ir/PhoneIrTransmitter.kt",
            "src/main/java/com/ez/flipperremote/ir/IrProtocolEncoder.kt",
            "src/main/java/com/ez/flipperremote/ir/IrSignal.kt",
            "src/main/java/com/ez/flipperremote/ir/IrPrimarySignalSelector.kt",
            "src/main/java/com/ez/flipperremote/nfc/FlipperHostApduService.kt",
            "src/main/java/com/ez/flipperremote/nfc/Type4NdefApduProcessor.kt",
        )

        private val EXPECTED_FLIPPER_FOLDERS = mapOf(
            "ir" to "infrared",
            "nfc" to "nfc",
            "sub" to "subghz",
            "rfid" to "lfrfid",
            "ibtn" to "ibutton",
        )

        fun kotlinMainSources(appDir: File): List<File> =
            File(appDir, "src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()

        fun checkApplicationId(appGradleText: String): List<String> {
            val expected = """applicationId = "com.ez.raypad""""
            return if (appGradleText.contains(expected)) emptyList() else listOf("Missing $expected")
        }

        fun checkZeroTelemetry(gradleFiles: List<File>, kotlinFiles: List<File>): List<String> {
            val violations = mutableListOf<String>()
            for (file in gradleFiles) {
                if (!file.isFile) continue
                val lower = file.readText().lowercase()
                for (token in FORBIDDEN_GRADLE_TELEMETRY_TOKENS) {
                    if (lower.contains(token)) {
                        violations.add("${file.name} references forbidden dependency token '$token'")
                    }
                }
            }
            for (file in kotlinFiles) {
                if (!file.isFile) continue
                val imports = file.readLines().map { it.trim() }.filter { it.startsWith("import ") }
                for (line in imports) {
                    val pkg = line.removePrefix("import ").trim().lowercase()
                    for (prefix in FORBIDDEN_KOTLIN_IMPORT_PREFIXES) {
                        if (pkg.startsWith(prefix)) {
                            violations.add("${file.name} imports forbidden SDK '$prefix'")
                        }
                    }
                }
            }
            return violations
        }

        fun checkOptInRootIsolation(appDir: File): List<String> {
            val violations = mutableListOf<String>()
            val suPattern = Regex("""ProcessBuilder\(\s*"su"|exec\(\s*"su"""")
            for (file in kotlinMainSources(appDir)) {
                val text = file.readText()
                if (suPattern.containsMatchIn(text) && file.name !in ALLOWLISTED_SU_FILES) {
                    violations.add("${file.name} invokes su outside allowlisted opt-in controllers")
                }
            }

            val startupFiles = listOf(
                File(appDir, "src/main/java/com/ez/flipperremote/FlipperRemoteApp.kt"),
                File(appDir, "src/main/java/com/ez/flipperremote/MainActivity.kt"),
            )
            for (file in startupFiles) {
                if (!file.isFile) continue
                val text = file.readText()
                for (forbidden in STARTUP_FORBIDDEN_CALLS) {
                    if (text.contains(forbidden)) {
                        violations.add("${file.name} invokes root action '$forbidden' during startup")
                    }
                }
            }

            val uiDir = File(appDir, "src/main/java/com/ez/flipperremote/ui")
            val startupControllers = buildList {
                File(uiDir, "MainViewModel.kt").takeIf { it.isFile }?.let(::add)
                uiDir.listFiles()
                    ?.filter { it.isFile && (it.name.endsWith("Coordinator.kt") || it.name.endsWith("Controller.kt")) }
                    ?.sortedBy { it.name }
                    ?.forEach(::add)
            }
            for (controllerFile in startupControllers) {
                val text = controllerFile.readText()
                val baseName = controllerFile.nameWithoutExtension
                val initBlock = extractBalancedBlock(text, "init {")
                val refreshBlock = extractBalancedBlock(text, "fun refreshEnvironment()")
                for ((label, block) in listOf("$baseName.init" to initBlock, "$baseName.refreshEnvironment" to refreshBlock)) {
                    for (forbidden in STARTUP_FORBIDDEN_CALLS) {
                        if (block.contains(forbidden)) {
                            violations.add("$label invokes root action '$forbidden'")
                        }
                    }
                }
            }
            return violations
        }

        fun checkOfflineIrAndHceIndependence(appDir: File): List<String> {
            val violations = mutableListOf<String>()
            val forbiddenImports = listOf(
                "com.ez.flipperremote.flipper.",
                "java.net.",
                "android.bluetooth.",
            )
            for (rel in OFFLINE_CORE_FILES) {
                val file = File(appDir, rel)
                if (!file.isFile) {
                    violations.add("Missing offline core file: $rel")
                    continue
                }
                val imports = file.readLines().filter { it.trimStart().startsWith("import ") }
                for (line in imports) {
                    for (forbidden in forbiddenImports) {
                        if (line.contains(forbidden)) {
                            violations.add("${file.name} imports forbidden dependency '$forbidden'")
                        }
                    }
                }
            }
            return violations
        }

        fun checkFlipperLibraryContract(kinds: List<ItemKind>, repositorySource: String): List<String> {
            val violations = mutableListOf<String>()
            val actual = kinds.associate { it.extension to it.folder }
            if (actual != EXPECTED_FLIPPER_FOLDERS) {
                violations.add("ItemKind mapping mismatch: expected=$EXPECTED_FLIPPER_FOLDERS actual=$actual")
            }
            if (!repositorySource.contains("""File(context.filesDir, "library")""")) {
                violations.add("""LibraryRepository must store files under File(context.filesDir, "library")""")
            }
            return violations
        }

        fun checkRestrictedLicenses(kotlinFiles: List<File>): List<String> {
            val violations = mutableListOf<String>()
            val pattern = Regex("""(?i)\b(irremoteesp8266|crankyoldgit|gnu\s+lesser\s+general\s+public\s+license|lgpl)\b""")
            for (file in kotlinFiles) {
                if (!file.isFile) continue
                val match = pattern.find(file.readText())
                if (match != null) {
                    violations.add("${file.name} contains restricted license/source reference '${match.value}'")
                }
            }
            return violations
        }

        fun checkGitignoreRules(gitignoreText: String): List<String> {
            val lines = gitignoreText.lines().map { it.trim() }.toSet()
            val required = listOf("/local/", "*.apk", "*.jks", "*.keystore")
            return required.filterNot { it in lines }.map { ".gitignore missing required pattern '$it'" }
        }

        fun checkApkHasBundledIrdbIndex(apkFile: File, minBytes: Long = 1_000_000L): List<String> {
            if (!apkFile.isFile) return listOf("APK missing: ${apkFile.absolutePath}")
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry("assets/irdb-index.json")
                    ?: return listOf("APK missing assets/irdb-index.json")
                if (entry.size < minBytes) {
                    return listOf("assets/irdb-index.json too small (${entry.size} < $minBytes)")
                }
            }
            return emptyList()
        }

        private fun extractBalancedBlock(source: String, marker: String): String {
            val start = source.indexOf(marker)
            if (start < 0) return ""
            val braceStart = source.indexOf('{', start)
            if (braceStart < 0) return ""
            var depth = 0
            for (i in braceStart until source.length) {
                when (source[i]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return source.substring(start, i + 1)
                    }
                }
            }
            return source.substring(start)
        }
    }
}
