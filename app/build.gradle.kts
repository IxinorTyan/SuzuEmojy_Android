plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

val lanSyncTestOnly = providers.gradleProperty("lanSyncTestOnly").orNull == "true"
val wechatPackageIdentityTest = providers.gradleProperty("wechatPackageIdentityTest").orNull == "true"

android {
    namespace = "com.suzu.test"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tencent.qqpinyin.suzu"
        minSdk = 26
        targetSdk = 34
        versionCode = 100043
        versionName = "1.10.0"
        // App strings are Chinese by default. Limit translations bundled by dependencies.
        resourceConfigurations += listOf("zh", "zh-rCN", "zh-rTW", "zh-rHK", "en", "en-rAU", "en-rCA", "en-rGB", "en-rIN")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "FILE_PROVIDER_AUTHORITY", "\"com.tencent.qqpinyin.suzu.provider\"")
        buildConfigField("boolean", "WECHAT_SEND_EXPERIMENT", "false")
        buildConfigField("boolean", "WECHAT_NATIVE_CONSOLE_DIAGNOSTICS", "false")

        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    buildTypes {
        // Both standard APK tasks use the validated shrinking configuration.
        configureEach {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            proguardFiles("proguard-wechat-token.pro")
        }
        release {
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            if (lanSyncTestOnly) {
                applicationIdSuffix = ".lansynctest"
                buildConfigField("String", "FILE_PROVIDER_AUTHORITY", "\"com.tencent.qqpinyin.suzu.lansynctest.provider\"")
                isMinifyEnabled = false
                isShrinkResources = false
            }
        }
        create("wechatExperiment") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".wxexperiment"
            versionNameSuffix = "-wx-probe.9"
            buildConfigField("boolean", "WECHAT_SEND_EXPERIMENT", "true")
            buildConfigField("boolean", "WECHAT_NATIVE_CONSOLE_DIAGNOSTICS",
                (providers.gradleProperty("wechatNativeConsoleDiagnostics").orNull == "true").toString())
            val probeAuthority = if (wechatPackageIdentityTest) "com.tencent.wetype.provider" else "com.tencent.qqpinyin.suzu.wxexperiment.provider"
            buildConfigField("String", "FILE_PROVIDER_AUTHORITY", "\"$probeAuthority\"")
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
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
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    // Token runtime is versioned in src/main/jniLibs; no external source APK is needed.

    // Compress WeChat's native dependencies; Android extracts them once at installation.
    packaging.jniLibs.useLegacyPackaging = true
    sourceSets.getByName("main").jniLibs.srcDir("src/resize/jniLibs")

    // Run this device-only sender check without compiling unrelated experimental tests.
    if (lanSyncTestOnly) {
        sourceSets.getByName("androidTest").java.setSrcDirs(listOf("src/lanSyncAndroidTest/java", "src/refurbishAndroidTest/java"))
        // Isolated UI/database tests do not exercise WeChat native authentication.
        // Keep them installable on x86 emulators; normal builds keep all runtime libraries.
        sourceSets.getByName("main").jniLibs.setSrcDirs(listOf("src/resize/jniLibs", "src/resizeTest/jniLibs"))
    } else if (providers.gradleProperty("ownImeOverlayTestOnly").orNull == "true") {
        sourceSets.getByName("androidTest").java.setSrcDirs(listOf("src/overlayAndroidTest/java"))
    } else {
        sourceSets.getByName("androidTest").java.srcDir("src/refurbishAndroidTest/java")
    }
}

androidComponents {
    onVariants(selector().withBuildType("wechatExperiment")) { variant ->
        variant.outputs.forEach { it.versionCode.set(100043) }
        if (wechatPackageIdentityTest) {
            variant.applicationId.set("com.tencent.wetype")
        }
    }
}

dependencies {
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.0.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Room
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Unit Test
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.1")

    // AndroidTest
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.room:room-testing:$roomVersion")
}
