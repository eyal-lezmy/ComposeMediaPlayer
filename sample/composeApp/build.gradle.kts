@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpackConfig

plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose)
}


kotlin {
    jvmToolchain(17)

    // No Android target since AGP 9: an Android app can no longer be a kotlin.multiplatform module,
    // and this sample is not worth a separate androidApp module in this fork (desktop/web/iOS only).
    jvm()
    js {
        outputModuleName.set("composeApp")
        browser {
            val rootDirPath = project.rootDir.path
            val projectDirPath = project.projectDir.path
            commonWebpackConfig {
                outputFileName = "composeApp.js"
                devServer = (devServer ?: KotlinWebpackConfig.DevServer()).apply {
                    // Serve sources to debug inside browser
                    static(rootDirPath)
                    static(projectDirPath)
                }
            }
        }
        binaries.executable()
    }
    wasmJs {
        outputModuleName.set("composeApp")
        browser {
            val rootDirPath = project.rootDir.path
            val projectDirPath = project.projectDir.path
            commonWebpackConfig {
                outputFileName = "composeApp.js"
                devServer = (devServer ?: KotlinWebpackConfig.DevServer()).apply {
                    // Serve sources to debug inside browser
                    static(rootDirPath)
                    static(projectDirPath)
                }
            }
        }
        binaries.executable()
    }
    listOf(
        iosX64(),
        iosArm64(),
        iosSimulatorArm64()
    ).forEach {
        it.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.ui.tooling.preview)
            implementation(project(":mediaplayer"))
            implementation(libs.compose.material.icons.extended)
            implementation(libs.filekit.dialogs.compose)
            implementation(libs.platformtools.darkmodedetector)
        }


        // No jvmMain `compose.desktop.currentOs` (deprecated in CMP 1.13): `compose.ui`, through
        // the mediaplayer, brings skiko-awt-runtime-all.
        webMain.dependencies {
            implementation(libs.kotlinx.browser)

        }
    }
}


compose.desktop {
    application {
        mainClass = "sample.app.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "sample"
            packageVersion = "1.0.0"
            linux {
                modules("jdk.security.auth")
            }
            macOS {
                jvmArgs(
                    "-Dapple.awt.application.appearance=system"
                )
                // Provide a custom Info.plist that sets NSAllowsArbitraryLoads = true
                // so plain HTTP streams (e.g. IPTV/HLS over HTTP) are not blocked by ATS
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSAppTransportSecurity</key>
                        <dict>
                            <key>NSAllowsArbitraryLoads</key>
                            <true/>
                        </dict>
                    """.trimIndent()
                }
            }
        }
    }
}

// Task to run the iOS app
tasks.register<Exec>("runIos") {
    group = "run"
    description = "Run the iOS app in a simulator"

    // Set the working directory to the iosApp directory
    workingDir = file("${project.rootDir}/sample/iosApp")

    // Command to execute the run_ios.sh script
    commandLine("bash", "./run_ios.sh")

    // Make the task depend on building the iOS framework
    dependsOn(tasks.named("linkDebugFrameworkIosSimulatorArm64"))

    doFirst {
        println("Running iOS app in simulator...")
    }
}

