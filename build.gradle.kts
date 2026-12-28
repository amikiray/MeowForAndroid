@file:Suppress("UNUSED_VARIABLE")

import com.android.build.gradle.AppExtension
import com.android.build.gradle.BaseExtension
import java.net.URL
import java.util.*

buildscript {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases") {
            content {
                includeGroup("com.github.kr328.kaidl")
                includeGroup("dev.rikka.rikkax.preference")
            }
        }
    }
    dependencies {
        classpath(libs.build.android)
        classpath(libs.build.kotlin.common)
        classpath(libs.build.kotlin.serialization)
        classpath(libs.build.ksp)
    }
}

subprojects {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases") {
            content {
                includeGroup("com.github.kr328.kaidl")
                includeGroup("dev.rikka.rikkax.preference")
            }
        }
    }

    val isApp = name == "app"

    apply(plugin = if (isApp) "com.android.application" else "com.android.library")

    extensions.configure<BaseExtension> {
        defaultConfig {
            if (isApp) {
                applicationId = "io.github.meow.android"
            }

            minSdk = 21
            targetSdk = 34

            val defaultVersionName = "3.0.3"
            val defaultVersionCode = 300003
            versionName = (rootProject.findProperty("VERSION_NAME") as? String)
                ?.takeIf { it.isNotBlank() }
                ?: defaultVersionName
            versionCode = (rootProject.findProperty("VERSION_CODE") as? String)
                ?.toIntOrNull()
                ?: defaultVersionCode

            resValue("string", "release_name", "v$versionName")
            resValue("integer", "release_code", "$versionCode")

            if (!isApp) {
                consumerProguardFiles("consumer-rules.pro")
            } else {
                setProperty("archivesBaseName", "meow-$versionName")
            }
        }

        compileSdkVersion(defaultConfig.targetSdk!!)

        if (isApp) {
            packagingOptions {
                resources {
                    excludes.add("DebugProbesKt.bin")
                }
            }
        }

        productFlavors {
            flavorDimensions("feature")

            create("foss") {
                isDefault = true
                dimension = flavorDimensionList[0]

                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
            }
            create("premium") {
                dimension = flavorDimensionList[0]
                versionNameSuffix = ".premium"

                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"true\")")
            }
        }

        signingConfigs {
            val keystore = rootProject.file("signing.properties")
            if (keystore.exists()) {
                create("release") {
                    val prop = Properties().apply {
                        keystore.inputStream().use(this::load)
                    }

                    storeFile = rootProject.file(prop.getProperty("keystore.path")!!)
                    storePassword = prop.getProperty("keystore.password")!!
                    keyAlias = prop.getProperty("key.alias")!!
                    keyPassword = prop.getProperty("key.password")!!
                }
            }
        }

        buildTypes {
            named("release") {
                isMinifyEnabled = isApp
                isShrinkResources = isApp
                signingConfig = signingConfigs.findByName("release")
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            named("debug") {
                versionNameSuffix = ".debug"
            }
        }

        buildFeatures.apply {
            dataBinding {
                isEnabled = name != "hideapi"
            }
        }

        variantFilter {
            // meow-rs provides all features (including rule-providers) in the single foss flavor.
            ignore = name.startsWith("premium")
        }

        if (isApp) {
            this as AppExtension

            splits {
                abi {
                    isEnable = true
                    reset()
                    include("arm64-v8a", "x86_64")
                    isUniversalApk = true
                }
            }
        }
    }
}

task("clean", type = Delete::class) {
    delete(rootProject.buildDir)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL

    doLast {
        val sha256 = URL("$distributionUrl.sha256").openStream()
            .use { it.reader().readText().trim() }

        val propsFile = file("gradle/wrapper/gradle-wrapper.properties")
        val lines = propsFile.readLines().filterNot { it.startsWith("distributionSha256Sum=") }
        propsFile.writeText((lines + "distributionSha256Sum=$sha256").joinToString("\n") + "\n")
    }
}