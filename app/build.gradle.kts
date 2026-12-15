import java.net.URL
import java.util.Properties
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ncnnVersion = "20261020"
val ncnnRootDir = rootProject.file(".ncnn-vulkan/$ncnnVersion-shared")
val ncnnJniLibsDir = layout.buildDirectory.dir("generated/ncnnJniLibs")

val ensureNcnnVulkan by tasks.registering {
    val marker = File(ncnnRootDir, "arm64-v8a/lib/cmake/ncnn/ncnnConfig.cmake")
    val jniOut = ncnnJniLibsDir.get().asFile
    outputs.file(marker)
    outputs.dir(jniOut)
    doLast {
        if (!marker.exists()) {
            ncnnRootDir.mkdirs()
            val url = URL("https://github.com/Tencent/ncnn/releases/download/$ncnnVersion/ncnn-$ncnnVersion-android-vulkan-shared.zip")
            logger.lifecycle("Downloading ncnn-$ncnnVersion-android-vulkan-shared.zip ...")
            val tmpZip = File(ncnnRootDir.parentFile, "ncnn-$ncnnVersion-android-vulkan-shared.zip")
            url.openStream().use { input -> tmpZip.outputStream().use { input.copyTo(it) } }
            ZipInputStream(tmpZip.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                val prefix = "ncnn-$ncnnVersion-android-vulkan-shared/"
                while (entry != null) {
                    val rel = entry.name.removePrefix(prefix)
                    if (rel.startsWith("arm64-v8a/")) {
                        val outFile = File(ncnnRootDir, rel)
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { zis.copyTo(it) }
                        }
                    }
                    entry = zis.nextEntry
                }
            }
            tmpZip.delete()
        }
        val armOut = File(jniOut, "arm64-v8a").apply { mkdirs() }
        File(ncnnRootDir, "arm64-v8a/lib").listFiles { f -> f.isFile && f.name.endsWith(".so") }
            ?.forEach { so -> so.copyTo(File(armOut, so.name), overwrite = true) }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("merge") && name.contains("JniLib") || name == "preBuild") {
        dependsOn(ensureNcnnVulkan)
    }
}

val keystoreProperties = Properties().apply {
    val propFile = rootProject.file("keystore.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

// Use the existing example photograph only for the on-device Debug replay.
abstract class PrepareReplayImages : DefaultTask() {
    @get:InputFile abstract val photo: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun copyFixture() {
        photo.get().asFile.copyTo(output.file("tracking_camera.jpg").get().asFile, overwrite = true)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    val images = tasks.register<PrepareReplayImages>("prepareReplayImages") {
        photo.set(rootProject.layout.projectDirectory.file("docs/images/tracking_camera.jpg"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(images, PrepareReplayImages::output)
}

fun signingProp(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProperties.getProperty(propKey)?.takeIf { it.isNotBlank() }

android {
    namespace = "com.liu233.omtracker"
    compileSdk = 37
    compileSdkMinor = 0
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.liu233.omtracker"
        minSdk = 29
        targetSdk = 35
        versionCode = 14
        versionName = "1.3.5"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DNCNN_ROOT=${ncnnRootDir.absolutePath.replace("\\", "/")}"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(ncnnJniLibsDir)
        }
    }

    signingConfigs {
        create("release") {
            val storePath = signingProp("KEYSTORE_FILE", "storeFile")
            if (storePath != null) {
                storeFile = file(storePath)
                storePassword = signingProp("KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingProp("KEY_ALIAS", "keyAlias")
                keyPassword = signingProp("KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            val replayOnly = providers.gradleProperty("omReplayOnly").orNull == "true"
            applicationIdSuffix = if (replayOnly) ".replay" else ".debug"
            manifestPlaceholders["appLabel"] = if (replayOnly) "OM Replay" else "OM Tracker Debug"
            manifestPlaceholders["launcherEnabled"] = (!replayOnly).toString()
        }
        release {
            manifestPlaceholders["appLabel"] = "OM Tracker"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val hasReleaseKey = signingConfigs.getByName("release").storeFile?.exists() == true
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/androidx/**",
                "kotlin/**",
                "DebugProbesKt.bin"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.14.2")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.navigationevent:navigationevent-compose:1.0.2")
    implementation("top.yukonga.miuix.kmp:miuix-android:0.8.8")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
}
