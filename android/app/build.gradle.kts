plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.linkme.androidbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.linkme.androidbridge"
        minSdk = 29
        targetSdk = 35
        versionCode = 17
        versionName = "3.1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.rikka.shizuku.api)
    implementation(libs.rikka.shizuku.provider)

    testImplementation(libs.junit)
}

// ---------------------------------------------------------------------------
// Google Play Protect "Enhanced Fraud Protection" anti-regression guardrail.
//
// Play Protect hard-blocks sideloaded APKs (installed from Downloads / Chrome) that declare
// sensitive-data access such as BIND_NOTIFICATION_LISTENER_SERVICE or BIND_ACCESSIBILITY_SERVICE,
// even when correctly signed. This task reads the MERGED manifest of every variant (so a transitive
// AAR cannot smuggle a permission back in) and fails the build on any trigger.
//
// Wired to :app:assembleRelease and run explicitly by CI, so no dependency bump, refactor or AI
// agent session can ever publish a blocked APK again.
// ---------------------------------------------------------------------------
val playProtectForbiddenMarkers = listOf(
    "BIND_NOTIFICATION_LISTENER_SERVICE",
    "BIND_ACCESSIBILITY_SERVICE",
    "BIND_DEVICE_ADMIN",
    "REQUEST_INSTALL_PACKAGES",
    "SYSTEM_ALERT_WINDOW",
    "QUERY_ALL_PACKAGES",
    "RECEIVE_SMS",
    "READ_SMS",
    "READ_CALL_LOG",
    "READ_CONTACTS",
    "READ_EXTERNAL_STORAGE",
    "WRITE_EXTERNAL_STORAGE",
    "READ_MEDIA_IMAGES",
    "READ_MEDIA_VIDEO",
    "READ_MEDIA_AUDIO",
)

// Non-sensitive service bindings: SystemUI needs the tile permission to bind a Quick Settings tile,
// and androidx.work's JobScheduler service needs the job permission. Neither is a Play Protect trigger.
val playProtectAllowedServicePermissions = setOf("BIND_QUICK_SETTINGS_TILE", "BIND_JOB_SERVICE")

// Transitive AARs may reintroduce a forbidden <uses-permission>; the manifest strips them with
// tools:node="remove", and this task verifies the strip actually happened.
val playProtectForbiddenUsesPermissionMarkers = listOf(
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO",
    "android.permission.READ_MEDIA_AUDIO",
    "android.permission.QUERY_ALL_PACKAGES",
)

val mergedManifestRoot = layout.buildDirectory.dir("intermediates/merged_manifests")

val verifyPlayProtectCompliance = tasks.register("verifyPlayProtectCompliance") {
    group = "verification"
    description = "Fails if any merged :app manifest re-introduces a Google Play Protect fraud-protection trigger."

    doLast {
        val root = mergedManifestRoot.get().asFile
        val manifests = if (root.isDirectory) {
            root.walkTopDown()
                .filter { it.isFile && it.name == "AndroidManifest.xml" }
                .sortedBy { it.path }
                .toList()
        } else {
            emptyList()
        }
        if (manifests.isEmpty()) {
            throw GradleException(
                "verifyPlayProtectCompliance: no merged manifest found under ${root.path}.\n" +
                    "Run :app:assembleDebug or :app:assembleRelease first so AGP produces one."
            )
        }

        val servicePermissionPattern = Regex("android:permission=\"android\\.permission\\.(BIND_[A-Z0-9_]+)\"")
        val violations = sortedSetOf<String>()

        val commentPattern = Regex("(?s)<!--.*?-->")

        manifests.forEach { manifest ->
            // Strip XML comments so policy documentation can never trip (or mask) the check.
            val text = manifest.readText().replace(commentPattern, "")
            val variant = manifest.parentFile.name

            playProtectForbiddenMarkers.forEach { marker ->
                if (text.contains(marker)) {
                    violations += "$variant: forbidden marker '$marker'"
                }
            }
            playProtectForbiddenUsesPermissionMarkers.forEach { permission ->
                if (text.contains("android:name=\"$permission\"")) {
                    violations += "$variant: forbidden uses-permission '$permission' survived manifest merge"
                }
            }
            servicePermissionPattern.findAll(text)
                .map { it.groupValues[1] }
                .filterNot { it in playProtectAllowedServicePermissions }
                .distinct()
                .forEach { permission ->
                    violations += "$variant: service binding permission 'android.permission.$permission'"
                }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Play Protect compliance FAILED — this APK would be blocked on install.")
                    appendLine("Forbidden manifest entries detected:")
                    violations.forEach { appendLine("  - $it") }
                    appendLine()
                    appendLine("The AndroidBridge APK must stay free of BIND_NOTIFICATION_LISTENER_SERVICE,")
                    appendLine("BIND_ACCESSIBILITY_SERVICE, BIND_DEVICE_ADMIN, REQUEST_INSTALL_PACKAGES,")
                    appendLine("SYSTEM_ALERT_WINDOW, QUERY_ALL_PACKAGES, SMS/CALL_LOG/CONTACTS reads and legacy")
                    appendLine("storage/media permissions. Use Shizuku for notification and input automation")
                    appendLine("instead of a manifest service. See AGENTS.md §0.")
                }
            )
        }

        logger.lifecycle(
            "Play Protect compliance verified across ${manifests.size} merged manifest(s): " +
                manifests.joinToString(", ") { it.parentFile.name }
        )
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(verifyPlayProtectCompliance)
}
