import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.time.Duration
import java.util.Locale

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
}

val geoipUrls = listOf(
    "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/country.mmdb",
    "https://github.com/MetaCubeX/meta-rules-dat/releases/latest/download/country.mmdb",
)
val geoipInvalidate = Duration.ofDays(7)!!
val generatedAssetsDir = buildDir.resolve("generated/assets/geox")
val rustCrateDir = file("src/main/rust/bridge")
val rustTargetDir = buildDir.resolve("intermediates/rust_target")
val rustJniLibsRoot = buildDir.resolve("intermediates/rust_jni_libs")

// 64-bit Android ABIs only. Override with -PTARGET_ABI=arm64-v8a for faster local iteration.
val abiToRustTarget = linkedMapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "x86_64" to "x86_64-linux-android",
)
val requestedAbi = findProperty("TARGET_ABI")?.toString()
val activeAbis = if (requestedAbi != null) {
    abiToRustTarget.filterKeys { it == requestedAbi }
        .ifEmpty { throw GradleException("Unsupported TARGET_ABI=$requestedAbi (supported: ${abiToRustTarget.keys})") }
} else {
    abiToRustTarget
}

android {
    sourceSets {
        getByName("main") {
            assets.srcDir(generatedAssetsDir)
        }
        getByName("debug") {
            jniLibs.srcDir(rustJniLibsRoot.resolve("debug"))
        }
        getByName("release") {
            jniLibs.srcDir(rustJniLibsRoot.resolve("release"))
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}

fun resolveAndroidNdk(sdkDir: File): File {
    val envNdk = System.getenv("ANDROID_NDK_HOME") ?: System.getenv("ANDROID_NDK_ROOT")
    if (!envNdk.isNullOrBlank()) {
        val dir = File(envNdk)
        if (dir.isDirectory) return dir
    }
    val ndkRoot = sdkDir.resolve("ndk")
    val best = ndkRoot.listFiles()
        ?.filter { it.isDirectory && it.resolve("toolchains/llvm/prebuilt").isDirectory }
        ?.maxByOrNull { it.name }
    if (best != null) return best
    return android.ndkDirectory
}

fun resolveSdkCmake(sdkDir: File): File? {
    val cmakeRoot = sdkDir.resolve("cmake")
    val candidates = cmakeRoot.listFiles()
        ?.filter { dir ->
            dir.name.startsWith("3.") &&
                listOf("bin/cmake", "bin/cmake.exe").any { dir.resolve(it).exists() }
        }
        ?.maxByOrNull { it.name }
        ?: return null
    return listOf("bin/cmake", "bin/cmake.exe")
        .map { candidates.resolve(it) }
        .firstOrNull { it.exists() }
}

fun ndkHostTag(ndkDir: File): String {
    val prebuilt = ndkDir.resolve("toolchains/llvm/prebuilt")
    val hostDirs = prebuilt.listFiles()?.filter { it.isDirectory } ?: emptyList()
    val os = System.getProperty("os.name").toLowerCase(Locale.ROOT)
    val preferred = when {
        os.contains("mac") -> listOf("darwin-x86_64", "darwin-arm64")
        os.contains("linux") -> listOf("linux-x86_64", "linux-aarch64")
        os.contains("win") -> listOf("windows-x86_64")
        else -> emptyList()
    }
    return preferred.firstOrNull { prebuilt.resolve(it).isDirectory }
        ?: hostDirs.firstOrNull()?.name
        ?: throw GradleException("Cannot locate LLVM prebuilt host toolchain in ${prebuilt.absolutePath}")
}

fun registerCargoBuildTask(profileName: String, release: Boolean) {
    val taskName = "cargoBuild${profileName.capitalize(Locale.ROOT)}"
    val outDir = rustJniLibsRoot.resolve(profileName)

    tasks.register(taskName) {
        inputs.dir(rustCrateDir.resolve("src"))
        inputs.file(rustCrateDir.resolve("Cargo.toml"))
        inputs.file(rustCrateDir.resolve("build.rs"))
        if (rustCrateDir.resolve("Cargo.lock").exists()) {
            inputs.file(rustCrateDir.resolve("Cargo.lock"))
        }
        outputs.dir(outDir)

        doLast {
            val sdkDir = android.sdkDirectory
            val ndkDir = resolveAndroidNdk(sdkDir)
            val hostTag = ndkHostTag(ndkDir)
            val llvmBin = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag/bin")
            val sysroot = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag/sysroot")
            val ndkToolchainFile = ndkDir.resolve("build/cmake/android.toolchain.cmake")
            val minSdk = android.defaultConfig.minSdk ?: 21
            val sdkCmake = resolveSdkCmake(sdkDir)
            val cmakeWrappersDir = buildDir.resolve("intermediates/rust_cmake_toolchains")
            cmakeWrappersDir.mkdirs()

            val cargoBin = System.getenv("CARGO")
                ?: File(System.getProperty("user.home"), ".cargo/bin/cargo")
                    .takeIf { it.exists() }?.absolutePath
                ?: "cargo"

            val envMap = mutableMapOf<String, String>()
            envMap["ANDROID_NDK_HOME"] = ndkDir.absolutePath
            // Static libc++ avoids shipping libc++_shared.so (BoringSSL builds with -fno-exceptions/-fno-rtti).
            envMap["BORING_BSSL_RUST_CPPLIB"] = "c++_static"
            // Avoid Homebrew CMake 4.x Apple host-flag leakage on macOS by preferring SDK CMake 3.x.
            if (sdkCmake != null) {
                envMap["CMAKE"] = sdkCmake.absolutePath
            }
            // Ensure cargo uses our deterministic target-dir regardless of global CARGO_TARGET_DIR.
            envMap["CARGO_TARGET_DIR"] = rustTargetDir.absolutePath
            // Disable sccache wrapper when invoking from Gradle if absent/unreachable.
            if (System.getenv("GRADLE_KEEP_RUSTC_WRAPPER") != "1") {
                envMap["RUSTC_WRAPPER"] = ""
            }

            // Pre-generate per-target CMake wrapper files so boring-sys does not lose ANDROID_ABI.
            activeAbis.forEach { (abi, triple) ->
                val wrapper = cmakeWrappersDir.resolve("$triple.cmake")
                wrapper.writeText(
                    """
                    set(ANDROID_ABI $abi)
                    set(ANDROID_PLATFORM android-$minSdk)
                    include("${ndkToolchainFile.invariantSeparatorsPath}")
                    """.trimIndent() + "\n"
                )
                val clangPrefix = "$triple$minSdk"
                val cc = llvmBin.resolve("$clangPrefix-clang").absolutePath
                val cxx = llvmBin.resolve("$clangPrefix-clang++").absolutePath
                val ar = llvmBin.resolve("llvm-ar").absolutePath
                val ranlib = llvmBin.resolve("llvm-ranlib").absolutePath
                val envTripleUpper = triple.toUpperCase(Locale.ROOT).replace('-', '_')
                val envTripleUnderscore = triple.replace('-', '_')

                envMap["CMAKE_TOOLCHAIN_FILE_$triple"] = wrapper.absolutePath
                envMap["CMAKE_TOOLCHAIN_FILE_$envTripleUnderscore"] = wrapper.absolutePath
                envMap["CC_$envTripleUnderscore"] = cc
                envMap["CXX_$envTripleUnderscore"] = cxx
                envMap["AR_$envTripleUnderscore"] = ar
                envMap["RANLIB_$envTripleUnderscore"] = ranlib
                envMap["CARGO_TARGET_${envTripleUpper}_LINKER"] = cc
                envMap["CARGO_TARGET_${envTripleUpper}_AR"] = ar
                envMap["CARGO_TARGET_${envTripleUpper}_RUSTFLAGS"] =
                    "-C link-arg=-Wl,-z,max-page-size=16384"
                envMap["BINDGEN_EXTRA_CLANG_ARGS_$envTripleUnderscore"] =
                    "--sysroot=${sysroot.absolutePath} --target=$clangPrefix"
            }

            activeAbis.forEach { (abi, triple) ->
                val args = mutableListOf(
                    "build",
                    "--manifest-path", rustCrateDir.resolve("Cargo.toml").absolutePath,
                    "--target", triple,
                )
                if (release) {
                    args.add("--release")
                }

                logger.lifecycle("Building Rust bridge ($profileName) for $abi ($triple)...")
                exec {
                    executable = cargoBin
                    setArgs(args)
                    environment(envMap)
                }

                val builtSo = rustTargetDir.resolve("$triple/$profileName/libbridge.so")
                if (!builtSo.exists()) {
                    throw GradleException("Expected Rust library missing: ${builtSo.absolutePath}")
                }
                val destDir = outDir.resolve(abi)
                destDir.mkdirs()
                builtSo.copyTo(destDir.resolve("libbridge.so"), overwrite = true)
            }
        }
    }
}

registerCargoBuildTask("debug", release = false)
registerCargoBuildTask("release", release = true)

val downloadGeoipDatabase = tasks.register("downloadGeoipDatabase") {
    val databaseFile = generatedAssetsDir.resolve("Country.mmdb")
    outputs.dir(generatedAssetsDir)

    onlyIf {
        !databaseFile.exists() ||
            databaseFile.length() == 0L ||
            System.currentTimeMillis() - databaseFile.lastModified() > geoipInvalidate.toMillis()
    }

    doLast {
        generatedAssetsDir.mkdirs()
        var lastError: Exception? = null
        for (url in geoipUrls) {
            try {
                logger.lifecycle("Downloading Country.mmdb from $url")
                URL(url).openConnection().apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                }.getInputStream().use { input ->
                    val tmp = generatedAssetsDir.resolve("Country.mmdb.tmp")
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    if (tmp.length() > 0) {
                        tmp.renameTo(databaseFile)
                        return@doLast
                    }
                }
            } catch (e: Exception) {
                lastError = e
                logger.warn("Failed to download Country.mmdb from $url: ${e.message}")
            }
        }
        throw GradleException("Failed to download Country.mmdb from all mirrors", lastError)
    }
}

tasks.whenTaskAdded {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        if (name.contains("Release")) {
            dependsOn("cargoBuildRelease")
        } else {
            dependsOn("cargoBuildDebug")
        }
    }
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(downloadGeoipDatabase)
    }
    if (name.startsWith("package") && name.endsWith("Assets")) {
        dependsOn(downloadGeoipDatabase)
    }
}
