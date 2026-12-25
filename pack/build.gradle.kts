import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application")
}

extensions.configure<ApplicationExtension> {
    namespace = "com.mochyy.mochymusic.pack.smoothlyrics"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.mochyy.mochymusic.pack.smoothlyrics"
        minSdk = 26
        targetSdk = 37
        versionCode = 13
        versionName = "3.5.1"
    }

    signingConfigs {
        getByName("debug") {
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storePassword = "android"
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
}

kotlin {
    jvmToolchain(21)
}

val packCompiler by configurations.creating

dependencies {
    implementation(project(":modules:api"))
    implementation(project(":modules:bridge"))
    implementation(project(":modules:smooth-lyrics"))
    packCompiler(project(":modules:pack"))
}

tasks.register<JavaExec>("compileMochyPackDebug") {
    group = "mochy"
    description = "Builds and compiles the standalone Smooth Lyrics .mochypck (debug)"
    dependsOn("assembleDebug", ":modules:pack:jar")
    classpath = packCompiler
    mainClass.set("com.mochyy.mochymusic.pack.PackCli")
    val apkFile = layout.buildDirectory.file("outputs/apk/debug/smooth-lyrics-pack-debug.apk")
    val outFile = layout.buildDirectory.file("outputs/mochy-smooth-lyrics.mochypck")
    doFirst {
        args = listOf(
            "--spec", file("pack.json").absolutePath,
            "--apk", apkFile.get().asFile.absolutePath,
            "--out", outFile.get().asFile.absolutePath,
            "--signed",
        )
    }
}
