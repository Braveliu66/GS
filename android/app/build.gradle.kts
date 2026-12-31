plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val mobilePage = rootProject.file("../viewer/dist/mobile.html")
val playerLicense = rootProject.file("../viewer/dist/PLAYCANVAS-LICENSE.txt")
val playerAssets = layout.buildDirectory.dir("generated/assets/mobile")
val bundleMobilePlayer = tasks.register<Sync>("bundleMobilePlayer") {
    from(mobilePage, playerLicense)
    into(playerAssets)
}

android {
    namespace = "com.shijing.capture"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.shijing.capture"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].assets.srcDir(playerAssets)
}

tasks.named("preBuild") {
    dependsOn(bundleMobilePlayer)
    doFirst {
        check(mobilePage.isFile && playerLicense.isFile) {
            "Mobile viewer is missing. Use android/build.ps1 or run npm ci and npm run build inside viewer."
        }
    }
}

dependencies {
    implementation("org.opencv:opencv:4.13.0")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
