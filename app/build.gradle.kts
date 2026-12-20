import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    id("com.android.application") version "9.1.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

val supportedAbis = setOf("arm64-v8a", "x86_64")
val deviceAbi = providers.gradleProperty("avtoolboxDeviceAbi").orNull
if (deviceAbi != null) {
    require(deviceAbi in supportedAbis) { "Unsupported AVToolbox Android ABI: $deviceAbi" }
    layout.buildDirectory.set(layout.projectDirectory.dir("build/device/$deviceAbi"))
}

android {
    namespace = "com.humga.avtoolbox"
    compileSdk = 36
    ndkVersion = "27.1.12297006"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.humga.avtoolbox"
        minSdk = 24
        targetSdk = 36
        versionCode = 7
        versionName = "0.1.6"
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
        ndk {
            if (deviceAbi == null) {
                abiFilters += supportedAbis
            } else {
                abiFilters.add(deviceAbi)
            }
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
}

@UntrackedTask(because = "The APK needs a fresh timestamp each time it is built.")
abstract class GenerateBuildTimestamp : DefaultTask() {
    @get:OutputDirectory
    abstract val resourceDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC)
            .format(Instant.now())
        val resource = resourceDirectory.file("values/build_timestamp.xml").get().asFile
        resource.parentFile.mkdirs()
        resource.writeText(
            """
            <resources>
                <string name="build_timestamp" translatable="false">$timestamp</string>
            </resources>
            """.trimIndent(),
        )
    }
}

androidComponents.onVariants { variant ->
    val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
    val timestamp = tasks.register<GenerateBuildTimestamp>("generate${variantName}BuildTimestamp")
    variant.sources.res?.addGeneratedSourceDirectory(timestamp, GenerateBuildTimestamp::resourceDirectory)
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation:1.9.4")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.9.4")
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.9")
}
