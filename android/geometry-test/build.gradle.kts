plugins { id("org.jetbrains.kotlin.jvm") }

// Test the exact mapper source against desktop native OpenCV. This artifact never enters the APK.
kotlin.sourceSets.named("main") {
    kotlin.srcDir("../app/src/main/java")
    kotlin.include("**/SparseMapper.kt", "**/GeometryBenchmark.kt")
}

tasks.register<JavaExec>("checkPhotos") {
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.shijing.capture.GeometryBenchmarkKt"
}

dependencies {
    implementation("org.openpnp:opencv:4.9.0-0")
    testImplementation("junit:junit:4.13.2")
}
