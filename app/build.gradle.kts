import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// These client values are public and extractable from every APK. Privileged keys
// must never be accepted here. Local overrides remain ignored by Git.
val publicConfig = Properties().apply {
    rootProject.file("supabase.properties").inputStream().use { load(it) }
}
val secretsFile = rootProject.file("secrets.properties")
val secretsProperties = Properties()
if (secretsFile.exists()) {
    secretsFile.inputStream().use { secretsProperties.load(it) }
}
fun clientSetting(name: String): String =
    (System.getenv(name) ?: secretsProperties.getProperty(name) ?: publicConfig.getProperty(name) ?: "").trim()
fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

val supabaseUrl = clientSetting("SUPABASE_URL")
val supabasePublishableKey = clientSetting("SUPABASE_PUBLISHABLE_KEY")
require(supabaseUrl.startsWith("https://") && supabasePublishableKey.startsWith("sb_publishable_")) {
    "A Supabase HTTPS URL and publishable client key are required. Never use privileged keys."
}
val releaseSigningFile = rootProject.file("release-signing.properties")
val releaseSigning = Properties()
if (releaseSigningFile.exists()) {
    releaseSigningFile.inputStream().use { releaseSigning.load(it) }
}

android {
    namespace = "com.farmeraccounts"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.farmeraccounts"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "SUPABASE_URL", "\"${escapeBuildConfigString(supabaseUrl)}\"")
        buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", "\"${escapeBuildConfigString(supabasePublishableKey)}\"")
    }

    buildTypes {
        release {
            if (releaseSigningFile.exists()) {
                signingConfig = signingConfigs.create("localRelease") {
                    storeFile = rootProject.file(requireNotNull(releaseSigning.getProperty("RELEASE_STORE_FILE")))
                    storePassword = requireNotNull(releaseSigning.getProperty("RELEASE_STORE_PASSWORD"))
                    keyAlias = requireNotNull(releaseSigning.getProperty("RELEASE_KEY_ALIAS"))
                    keyPassword = requireNotNull(releaseSigning.getProperty("RELEASE_KEY_PASSWORD"))
                }
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                val robolectricConfigDir = layout.buildDirectory.dir("generated/robolectricConfig").get().asFile
                it.classpath += files(robolectricConfigDir)
                it.doFirst {
                    robolectricConfigDir.mkdirs()
                    File(robolectricConfigDir, "robolectric.properties").writeText("sdk=34\n")
                }
            }
        }
    }

    ksp {
        arg("room.schemaLocation", "$rootDir/schemas")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)

    // Room SQLite local storage
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Supabase & Networking
    implementation(platform(libs.supabase.bom))
    implementation(libs.supabase.auth)
    implementation(libs.supabase.postgrest)
    implementation(libs.ktor.client.android)
    implementation(libs.kotlinx.serialization.json)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

