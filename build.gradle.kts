plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.5.0"
    id("com.android.kotlin.multiplatform.library") version "9.5.3"
    id("org.jetbrains.compose") version "1.13.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    `maven-publish`
}

group = "com.haooz.softglass"
version = providers.gradleProperty("softglass.version").getOrElse("0.1.11")

// 必须与 plugins 块里的 Compose 插件版本一致。
val composeVersion = "1.13.0"

kotlin {
    compilerOptions {
        // GlassShaderProgram 是 expect/actual class，Kotlin 仍标 Beta；没有别的关法。
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    android {
        namespace = "com.haooz.softglass"
        // Compose 1.13 的 AAR 元数据要求 compileSdk ≥ 37.1
        compileSdk {
            version = release(37) {
                minorApiLevel = 1
            }
        }
        minSdk = 26
        // commonTest 存在但不声明 host test，AGP 会告警。
        withHostTest {}
    }
    jvm()

    // Web（Wasm）：给 NexioUI 的组件画廊在浏览器里原生绘制用。
    val enableWasm = (project.findProperty("softglass.wasm") as? String)?.toBoolean() ?: true
    if (enableWasm) {
        wasmJs {
            browser()
        }
    }

    // 默认包含 iOS；只编 Android / JVM 时传 -Psoftglass.ios=false。
    val enableIos = (project.findProperty("softglass.ios") as? String)?.toBoolean() ?: true
    if (enableIos) {
        iosArm64()
        iosSimulatorArm64()
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.compose.foundation:foundation:$composeVersion")
            implementation("org.jetbrains.compose.ui:ui:$composeVersion")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.compose.foundation:foundation:$composeVersion")
            implementation("org.jetbrains.compose.ui:ui:$composeVersion")
        }
        jvmTest.dependencies {
            // 显式坐标同样带全平台 skiko 二进制。
            implementation("org.jetbrains.compose.ui:ui:$composeVersion")
            implementation("org.jetbrains.compose.foundation:foundation:$composeVersion")
            // 显式坐标不带 skiko 原生库，测试里只要碰到 Canvas / ColorFilter 就要求
            // 已注册的图形后端，所以单独补上（版本号见 gradle.properties 的 skiko.version）。
            implementation(
                "org.jetbrains.skiko:skiko-awt-runtime-all:" +
                    providers.gradleProperty("skiko.version").get(),
            )
        }

        // jvm 与 iOS 共用 Skiko 后端。
        val skikoMain = create("skikoMain") {
            dependsOn(commonMain.get())
        }
        getByName("jvmMain").dependsOn(skikoMain)
        if (enableWasm) {
            getByName("wasmJsMain").dependsOn(skikoMain)
        }
        if (enableIos) {
            val iosMain = maybeCreate("iosMain").apply { dependsOn(commonMain.get()) }
            iosMain.dependsOn(skikoMain)
            getByName("iosArm64Main").dependsOn(iosMain)
            getByName("iosSimulatorArm64Main").dependsOn(iosMain)
        }
    }
}

// 各 target 的 publication 由 KMP / AGP 注册，这里只补 POM。
// 本地验证：./gradlew publishToMavenLocal
publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("SoftGlass")
            description.set("Compose Multiplatform 的柔光玻璃渲染引擎：采样、折射、7 级模糊金字塔与连续圆角几何")
            url.set("https://github.com/HaoZai000/SoftGlass")
            licenses {
                license {
                    name.set("Apache-2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            scm {
                url.set("https://github.com/HaoZai000/SoftGlass")
                connection.set("scm:git:git://github.com/HaoZai000/SoftGlass.git")
                developerConnection.set("scm:git:ssh://git@github.com/HaoZai000/SoftGlass.git")
            }
            developers {
                developer {
                    id.set("HaoZai000")
                    name.set("Haooz")
                }
            }
        }
    }
}

// skiko 用 System.load 加载本地库；JDK 24+ 不带这个开关会打 restricted method 警告。
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
