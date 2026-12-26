plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val helperDir = layout.buildDirectory.dir("generated/audioHelper")
val nativeSources = layout.projectDirectory.dir("src/main/c")

android {
    namespace = "dev.redstar.phoneasaudio"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "dev.redstar.phoneasaudio"
        minSdk = 29
        targetSdk = 37
        versionCode = 7
        versionName = "1.5.1"
        ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    buildFeatures { compose = true }
    sourceSets["main"].jniLibs.directories.add(helperDir.get().asFile.path)
    // Install a read-only executable in nativeLibraryDir, not a writable copy in app data.
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libphoneaudio.so"
    }
}

// This is a standalone PIE launched via su, NOT a JNI shared library. Build with
// the NDK directly so neither CMake nor a system installation of tinyalsa is needed.
val ndk = androidComponents.sdkComponents.ndkDirectory
val host = System.getProperty("os.name").lowercase()
val hostTag = when {
    host.startsWith("windows") -> "windows-x86_64"
    host.startsWith("mac") -> "darwin-x86_64"
    else -> "linux-x86_64"
}
val helpers = mapOf("arm64-v8a" to "aarch64", "x86_64" to "x86_64").map { (abi, arch) ->
    tasks.register<Exec>("buildAudioHelper_$arch") {
        val bin = helperDir.get().file("$abi/libphoneaudio.so").asFile
        val compiler = if (host.startsWith("windows")) "clang.exe" else "clang"
        inputs.dir(nativeSources)
        inputs.property("ndkVersion", android.ndkVersion!!)
        outputs.file(bin)
        executable(ndk.get().file("toolchains/llvm/prebuilt/$hostTag/bin/$compiler"))
        workingDir(nativeSources)
        args("--target=$arch-linux-android29", "-std=c17", "-Wall", "-Wextra", "-Werror",
            "-O2", "-D_FORTIFY_SOURCE=2", "-fstack-protector-strong", "-fPIE", "-pie",
            "-Wl,--threads=1,-z,relro,-z,now,-z,max-page-size=16384", "-s",
            "bridge.c", "gadget.c", "pcm.c", "-o", bin)
        doFirst { bin.parentFile.mkdirs() }
    }
}
tasks.named("preBuild") { dependsOn(helpers) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle)
    implementation(libs.compose.ui)
    implementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)
    implementation(libs.compose.material3)
    implementation(libs.coroutines)
    testImplementation(libs.junit)
}
