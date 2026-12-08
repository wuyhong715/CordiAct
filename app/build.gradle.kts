plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Dedicated beta identity keeps the existing debug app and its database intact.
val betaBuild = providers.gradleProperty("cordiactBeta").orNull == "true"
val betaCode = providers.gradleProperty("cordiactBetaVersionCode").orNull
val betaName = providers.gradleProperty("cordiactBetaVersionName").orNull
val linuxBundle = providers.gradleProperty("cordiactLinuxBundle").orNull?.let(::file)

android { namespace = "com.cordiact.app"; compileSdk = 36
    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets.named("androidTest") {
        assets.srcDir(file("build/generated/androidTest/plugin-fixtures"))
    }
    linuxBundle?.let { bundle ->
        for (artifact in listOf("publisher.der", "revocations", "revocations.sig")) {
            check(bundle.resolve("assets/linux/rootfs/$artifact").isFile) { "Linux bundle is missing $artifact" }
        }
        for (abi in listOf("arm64-v8a", "x86_64")) {
            for (artifact in listOf("libcordiact_proot.so", "libcordiact_proot_loader.so", "libcordiact_proot_offline.so")) {
                check(bundle.resolve("jniLibs/$abi/$artifact").isFile) { "Linux bundle is missing $abi/$artifact" }
            }
        }
        sourceSets.named("main") {
            assets.srcDir(bundle.resolve("assets"))
            jniLibs.srcDir(bundle.resolve("jniLibs"))
        }
        // The PRoot launch chain contains executables started by path.
        packaging.jniLibs.useLegacyPackaging = true
        packaging.jniLibs.keepDebugSymbols.add("**/libcordiact_proot*.so")
        androidResources.noCompress.add("tar.gz")
    }
    buildFeatures {
        compose = true
        aidl = true
    }
    defaultConfig {
        applicationId = "com.cordiact.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        if (betaBuild) {
            applicationId = "com.cordiact.app.beta"
            versionCode = requireNotNull(betaCode?.toIntOrNull()?.takeIf { it in 2..2_100_000_000 }) {
                "cordiactBetaVersionCode must be in 2..2100000000"
            }
            versionName = requireNotNull(betaName?.takeIf { it.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+-beta[.][0-9]+")) }) {
                "cordiactBetaVersionName must look like 0.1.0-beta.1"
            }
            manifestPlaceholders["cordiactLabel"] = "CordiAct Beta"
        } else {
            manifestPlaceholders["cordiactLabel"] = "CordiAct"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
    }
    signingConfigs {
        if (betaBuild) create("beta") {
            fun requiredEnv(name: String): String = requireNotNull(providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }) {
                "Missing $name for CordiAct beta signing"
            }
            storeFile = file(requiredEnv("CORDIACT_BETA_KEYSTORE_FILE")).also { check(it.isFile) { "Beta keystore missing" } }
            storePassword = requiredEnv("CORDIACT_BETA_STORE_PASSWORD")
            keyAlias = requiredEnv("CORDIACT_BETA_KEY_ALIAS")
            keyPassword = requiredEnv("CORDIACT_BETA_KEY_PASSWORD")
        }
        // Checked-in debug key so CI builds keep one signature across runs and
        // `adb install -r` upgrades the app instead of demanding an uninstall.
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            if (betaBuild) signingConfig = signingConfigs.getByName("beta")
        }
    }

    testOptions { unitTests.isIncludeAndroidResources = true }
}

tasks.withType<Test>().configureEach {
    // Robolectric resolves its Android SDK jars separately from Gradle's repositories.
    val repositoryProperty = "robolectric.dependency.repo.url"
    systemProperty(repositoryProperty, providers.systemProperty(repositoryProperty)
        .getOrElse("https://repo.maven.apache.org/maven2"))
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation(project(":interaction"))
    implementation(project(":model-providers"))
    implementation(project(":search-providers"))
    implementation(project(":mcp-client"))
    implementation(project(":subagent"))
    // Unregistered read-only follow factory; no startup or UI integration.
    implementation(project(":deepseek-harness"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui:1.7.6")
    // Background sampling + progressive blur (not foreground Modifier.blur).
    implementation("dev.chrisbanes.haze:haze:1.6.10")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.6")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.compose.material3:material3:1.3.1")
    // No image/network/HTML plugin: returned Markdown cannot silently fetch external resources.
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.work:work-runtime-ktx:2.10.0")
    // Shizuku client: the privileged channel binds a user service running as the shell uid.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.7.6")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.7.6")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.7.6")
}
