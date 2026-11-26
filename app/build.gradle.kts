import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- private, git-ignored inputs (see README "Private config") ----
val privateDir = rootProject.file("private")
val signing = Properties().apply {
    val f = File(privateDir, "keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val bakedSrc = File(privateDir, "nebula.private.json")   // optional: your settings baked into the APK
val genAssets = layout.buildDirectory.dir("generated/nebulaAssets")

android {
    namespace = "app.nebula.ai"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.nebula.ai"
        minSdk = 29
        targetSdk = 36
        versionCode = 11
        versionName = "1.3.3"
        ndk { abiFilters += "arm64-v8a" }   // phones; the native LLM runtime ships arm64 + x86_64 only
    }

    signingConfigs {
        if (signing.getProperty("storeFile") != null) {
            create("release") {
                storeFile = File(privateDir, signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false   // LiteRT-LM uses reflection (gson, kotlin-reflect); keep classes intact
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].assets.srcDir(genAssets)

    packaging {
        jniLibs { useLegacyPackaging = false }   // .so stay page-aligned and uncompressed: faster load
    }
    androidResources { noCompress += listOf("js", "wasm") }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val generateBaked by tasks.registering {
    description = "Copies private/nebula.private.json into the APK as www/baked.json (or {} when absent)."
    inputs.files(bakedSrc).optional()
    outputs.dir(genAssets)
    doLast {
        val out = genAssets.get().file("www/baked.json").asFile
        out.parentFile.mkdirs()
        out.writeText(if (bakedSrc.exists()) bakedSrc.readText() else "{}")
    }
}
tasks.named("preBuild") { dependsOn(generateBaked) }

dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")   // biometric pulls an old Fragment; ActivityResult APIs need >= 1.3
    testImplementation("junit:junit:4.13.2")
}
