// 影片／音檔轉逐字稿的指令列工具（ADR-047）：用電腦版的離線引擎（或 Azure）把整個檔案轉成 txt／SRT／JSON，
// 給 Claude 的其他工作階段讀沒有字幕的影片。Windows、Mac、Linux 都能跑，不需要畫面。
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The desktop app's engines, model downloads and Taiwan-phrasing converter, built from pc/'s own
// sources so the window toolkit (Compose, Skia, androidx from Google's Maven) is not needed.
sourceSets.main {
    kotlin.srcDir("../pc/src/main/kotlin")
    kotlin.include(
        "tw/captions/transcribe/**",
        "tw/captions/pc/engine/**",
        "tw/captions/pc/OpenCcTaiwan.kt",
        "tw/captions/pc/audio/AudioBasics.kt",
    )
}

val libsDir = layout.buildDirectory.dir("sherpa")

val downloadSherpaJar by tasks.registering(DownloadFile::class) {
    url.set(Sherpa.jvmJar.url)
    sha256.set(Sherpa.jvmJar.sha256)
    output.set(libsDir.map { it.file(Sherpa.jvmJar.fileName) })
}

// sherpa-onnx native libraries for the machine that builds the tool (Windows x64, Linux x64, Mac).
val nativeArtifact = Sherpa.nativeForHost()
val downloadSherpaNative by tasks.registering(DownloadFile::class) {
    url.set(nativeArtifact.url)
    sha256.set(nativeArtifact.sha256)
    output.set(libsDir.map { it.file(nativeArtifact.fileName) })
}

dependencies {
    implementation(project(":core"))
    implementation(files(downloadSherpaJar.flatMap { it.output }))
    implementation(files(downloadSherpaNative.flatMap { it.output }))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.github.houbb:opencc4j:1.14.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.json:json:20240303")
    // Azure AI Speech for Java: the jar carries its own Windows / Mac / Linux native libraries.
    implementation("com.microsoft.cognitiveservices.speech:client-sdk:1.49.1@jar")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("tw.captions.transcribe.MainKt")
    applicationName = "captions-transcribe"
    applicationDefaultJvmArgs = listOf("-Xmx2g", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

tasks.test {
    useJUnitPlatform()
}
