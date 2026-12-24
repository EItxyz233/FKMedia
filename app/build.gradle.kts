import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 发布签名：keystore 与密码放在仓库根目录的 keystore.properties（不入库）。
// 没有这个文件（例如 CI 或别人克隆）就跳过签名，仍可出 unsigned 包。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().also { p ->
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { p.load(it) }
}

android {
    namespace = "fkmedia.coloros"
    compileSdk = 37

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "FKMedia.coloros"
        minSdk = 33
        targetSdk = 37
        versionCode = 14
        versionName = "1.5.0"
    }

    buildTypes {
        release {
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // libxposed API（运行时由 LSPosed 框架提供）
    compileOnly("io.github.libxposed:api:102.0.0")

    // COUI（ColorOS 17 组件库）
    val coui = "2.3.0"
    implementation("io.github.suqi8.coui.kmp:coui-ui-android:$coui")
    implementation("io.github.suqi8.coui.kmp:coui-preference-android:$coui")
    implementation("io.github.suqi8.coui.kmp:coui-blur-android:$coui")
    implementation("io.github.suqi8.coui.kmp:coui-icons-android:$coui")
    implementation("io.github.suqi8.coui.kmp:coui-nav-android:$coui")

    implementation("androidx.activity:activity-compose:1.13.0")
}
