// 配置用途：配置主 Android App 的 Compose、序列化、测试与发布构建依赖。
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.aiauto.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.aiauto.android"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 配置用途：C 端随身 Agent 需要列出全部可启动应用供用户勾选授权，
    // 因此使用 QUERY_ALL_PACKAGES；本项目为本地自动化工具，非应用商店分发，
    // 抑制该 lint 检查。
    lint {
        disable += "QueryAllPackagesPermission"
    }

    // 发布签名只从环境变量读取（CI 由 GitHub Secrets 注入），仓库内不存 keystore 或口令。
    // 四项缺任何一项时不配置签名：本地 assembleRelease 产出 app-release-unsigned.apk 供裁剪与
    // 零测试入口扫描使用；正式发布由 scripts/releasebundles 预先检查四项齐全，缺失即失败，
    // 绝不回退成调试签名，避免用户升级时撞上签名不一致。
    val releaseSigning = listOf(
        "AAA_RELEASE_KEYSTORE_FILE",
        "AAA_RELEASE_KEYSTORE_PASSWORD",
        "AAA_RELEASE_KEY_ALIAS",
        "AAA_RELEASE_KEY_PASSWORD",
    ).associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }
    if (releaseSigning.values.all { it != null }) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseSigning.getValue("AAA_RELEASE_KEYSTORE_FILE")!!)
                storePassword = releaseSigning.getValue("AAA_RELEASE_KEYSTORE_PASSWORD")
                keyAlias = releaseSigning.getValue("AAA_RELEASE_KEY_ALIAS")
                keyPassword = releaseSigning.getValue("AAA_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8 裁剪代码、资源裁剪去掉未引用资源；material-icons-extended 中未用到的图标也随之移除。
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        // Shizuku 用户服务以 AIDL 描述固定的查询、启动、停止三个方法。
        aidl = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// 把同次构建的 displayd APK 放进 assets，手机端启动时使用；它不安装，只作 app_process 的 CLASSPATH。
abstract class PackageDisplaydHelper : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val helper: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun copyHelper() {
        val apk = helper.asFileTree.matching { include("*.apk") }.singleFile
        val target = outputDirectory.file("displayd/aactl-displayd.apk").get().asFile
        target.parentFile.mkdirs()
        apk.copyTo(target, overwrite = true)
    }
}

val displaydHelper = configurations.dependencyScope("displaydHelper")
val displaydHelperFiles = configurations.resolvable("displaydHelperFiles") { extendsFrom(displaydHelper.get()) }
androidComponents {
    onVariants { variant ->
        val task = tasks.register<PackageDisplaydHelper>("package${variant.name.replaceFirstChar(Char::uppercase)}DisplaydHelper") {
            helper.from(displaydHelperFiles)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, PackageDisplaydHelper::outputDirectory)
    }
}

dependencies {
    displaydHelper(project(path = ":displayd", configuration = "helperApk"))
    // 只用于手机端启动 displayd；没有安装或没有授权 Shizuku 时其余功能不受影响。
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    // 内置扫码仅在本地 CameraX 帧中使用 ZXing 解码，不上传或保存相机图像。
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    // Android 11 缺少平台 X25519 provider；Tink 只作为同一 RFC 7748 字节契约的回退。
    implementation(libs.tink)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)
    // 仅 debug/androidTest 可引用控制面内核，release 依赖图必须保持零测试入口。
    debugImplementation(project(":test-control-core"))

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(project(":test-control-core"))
}
