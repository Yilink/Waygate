plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.yilink.waygate"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.yilink.waygate"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("zh", "zh-rCN", "en")
    }

    val ciKeystoreFile = file("release.jks")
    val globalStoreFilePath = providers.gradleProperty("RELEASE_STORE_FILE").orNull
    val globalKeystoreFile = globalStoreFilePath?.takeIf { it.isNotBlank() }?.let { file(it) }
    val globalStorePwd = providers.gradleProperty("RELEASE_STORE_PASSWORD").orNull
    val globalAlias = providers.gradleProperty("RELEASE_KEY_ALIAS").orNull
    val globalKeyPwd = providers.gradleProperty("RELEASE_KEY_PASSWORD").orNull
    val hasGlobalSigning = globalKeystoreFile != null &&
        globalKeystoreFile.exists() &&
        !globalStorePwd.isNullOrBlank() &&
        !globalAlias.isNullOrBlank() &&
        !globalKeyPwd.isNullOrBlank()

    signingConfigs {
        create("release") {
            if (ciKeystoreFile.exists()) {
                storeFile = ciKeystoreFile
                storePassword = providers.environmentVariable("KEYSTORE_PASSWORD").orNull.orEmpty()
                keyAlias = providers.environmentVariable("ALIAS").orNull.orEmpty()
                keyPassword = providers.environmentVariable("KEY_PASSWORD").orNull.orEmpty()
            } else if (hasGlobalSigning) {
                storeFile = globalKeystoreFile
                storePassword = globalStorePwd
                keyAlias = globalAlias
                keyPassword = globalKeyPwd
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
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
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.recyclerview)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    val ciKeystoreFile = layout.projectDirectory.file("release.jks").asFile
    val requireSigning = providers.environmentVariable("REQUIRE_RELEASE_SIGNING").orNull == "true" ||
        providers.gradleProperty("requireReleaseSigning").orNull == "true"
    val ciStorePwd = providers.environmentVariable("KEYSTORE_PASSWORD").orNull
    val ciAlias = providers.environmentVariable("ALIAS").orNull
    val ciKeyPwd = providers.environmentVariable("KEY_PASSWORD").orNull

    val globalStoreFilePath = providers.gradleProperty("RELEASE_STORE_FILE").orNull
    val globalFile = globalStoreFilePath?.takeIf { it.isNotBlank() }?.let { file(it) }
    val globalStorePwd = providers.gradleProperty("RELEASE_STORE_PASSWORD").orNull
    val globalAlias = providers.gradleProperty("RELEASE_KEY_ALIAS").orNull
    val globalKeyPwd = providers.gradleProperty("RELEASE_KEY_PASSWORD").orNull

    doLast {
        if (!requireSigning) return@doLast
        val ciValid = ciKeystoreFile.exists() &&
            !ciStorePwd.isNullOrBlank() &&
            !ciAlias.isNullOrBlank() &&
            !ciKeyPwd.isNullOrBlank()
        val globalValid = globalFile != null &&
            globalFile.exists() &&
            !globalStorePwd.isNullOrBlank() &&
            !globalAlias.isNullOrBlank() &&
            !globalKeyPwd.isNullOrBlank()
        if (!ciValid && !globalValid) {
            throw GradleException(
                "已要求正式签名（requireReleaseSigning），但未检测到有效的 CI 签名（app/release.jks + 环境变量）或本地全局签名（~/.gradle/gradle.properties 中的 RELEASE_*），拒绝回退到 debug 签名。"
            )
        }
    }
}

tasks.matching { it.name == "preReleaseBuild" || it.name == "validateSigningRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}
