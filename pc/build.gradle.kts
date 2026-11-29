import org.jetbrains.compose.desktop.application.dsl.TargetFormat

// 電腦版即時字幕（Windows／Mac，ADR-043）：Compose Desktop。
// Windows 用 WASAPI 播放聲音擷取（JNA），Mac 用 Core Audio 的系統聲音擷取（macos/SystemAudioTap.swift）。
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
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

val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
val libsDir = layout.buildDirectory.dir("sherpa")

val downloadSherpaJar by tasks.registering(DownloadFile::class) {
    url.set(Sherpa.jvmJar.url)
    sha256.set(Sherpa.jvmJar.sha256)
    output.set(libsDir.map { it.file(Sherpa.jvmJar.fileName) })
}

// sherpa-onnx native libraries for the machine that builds the app: each OS (and Mac CPU) gets its own build.
val nativeArtifact = Sherpa.nativeForHost()
val downloadSherpaNative by tasks.registering(DownloadFile::class) {
    url.set(nativeArtifact.url)
    sha256.set(nativeArtifact.sha256)
    output.set(libsDir.map { it.file(nativeArtifact.fileName) })
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation(files(downloadSherpaJar.flatMap { it.output }))
    implementation(files(downloadSherpaNative.flatMap { it.output }))
    implementation("com.github.houbb:opencc4j:1.14.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("net.java.dev.jna:jna-platform:5.15.0")
    implementation("org.json:json:20240303")
    // Azure AI Speech for Java: the jar carries its own Windows / Mac / Linux native libraries.
    implementation("com.microsoft.cognitiveservices.speech:client-sdk:1.49.1@jar")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// The Mac helper that reads what the Mac is playing (Core Audio process tap, macOS 14.2+).
// Built with swiftc only on a Mac and shipped inside the app's resources.
val macResources = layout.buildDirectory.dir("mac-resources")
val buildMacAudioTap by tasks.registering(Exec::class) {
    val src = file("macos/SystemAudioTap.swift")
    val out = macResources.map { it.file("macos/captions-audio-tap") }
    inputs.file(src)
    outputs.file(out)
    onlyIf { isMac }
    doFirst { out.get().asFile.parentFile.mkdirs() }
    commandLine("xcrun", "swiftc", "-O", "-target", "${System.getProperty("os.arch").let { if (it == "aarch64") "arm64" else "x86_64" }}-apple-macos14.2", src.path, "-o", out.get().asFile.path)
}

compose.desktop {
    application {
        mainClass = "tw.captions.pc.MainKt"
        jvmArgs += listOf("-Xmx1g", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8")
        if (isMac) {
            // Skia's Metal renderer changes the window shadow off the main thread, which macOS 27
            // aborts the app for ("Must only be used from the main thread"). Software drawing is
            // plenty for a settings window and a caption bar.
            jvmArgs += listOf("-Dapple.awt.application.appearance=system", "-Dskiko.renderApi=SOFTWARE")
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "Captions"
            packageVersion = providers.gradleProperty("pcVersion").getOrElse("1.0.0") // also the desktop-v tag
            // WiX (MSI) only takes Windows-1252 text here, so names shown by the installer stay in English.
            description = "Live captions"
            vendor = "realtime-captions"
            // Preferences, JNA, the Azure SDK and HTTPS downloads need modules jlink would leave out.
            includeAllModules = true
            if (isMac) appResourcesRootDir.set(macResources)
            windows {
                // Installs for the current user only: no administrator password.
                perUserInstall = true
                menu = true
                shortcut = true
                menuGroup = "Captions"
                upgradeUuid = "6f1c9b52-3d7e-4f0a-9a43-2c1f5d8e7b10"
                iconFile.set(file("icons/captions.ico"))
            }
            macOS {
                bundleID = "tw.captions.pc"
                iconFile.set(file("icons/captions.icns"))
                infoPlist {
                    // Shown by macOS when the app first asks to capture what the Mac is playing.
                    extraKeysRawXml = """
                        <key>NSAudioCaptureUsageDescription</key>
                        <string>即時字幕需要讀取電腦正在播放的聲音，才能把影片的對白轉成字幕。聲音不會被保存或上傳（使用雲端辨識時才會傳到你設定的服務）。</string>
                        <key>NSMicrophoneUsageDescription</key>
                        <string>選擇「麥克風」當聲音來源時，即時字幕需要使用麥克風。</string>
                    """.trimIndent()
                }
            }
        }
    }
}

afterEvaluate {
    // Packaging drops the executable bit of app resources: put it back on the Mac helper.
    tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
        doLast {
            if (isMac) fileTree(layout.buildDirectory.dir("compose/binaries")) { include("**/captions-audio-tap") }.forEach { it.setExecutable(true, false) }
        }
    }
    tasks.matching { it.name in setOf("prepareAppResources", "run", "createDistributable", "packageDmg", "createReleaseDistributable", "packageReleaseDmg") }
        .configureEach { if (isMac) dependsOn(buildMacAudioTap) }
}
