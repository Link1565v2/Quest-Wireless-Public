import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

// The release key is kept outside the project. Without it, a release build comes out unsigned.
val keyFolder = File(System.getProperty("user.home"), ".questwireless")
val signing = File(keyFolder, "signing.properties").takeIf { it.exists() }?.let { file ->
  Properties().apply { file.inputStream().use(::load) }
}

android {
  namespace = "local.questwireless"
  compileSdk = 34

  defaultConfig {
    applicationId = "local.questwireless"
    minSdk = 33
    targetSdk = 34
    versionCode = 4
    versionName = "1.3"
  }

  if (signing != null) {
    signingConfigs.create("release") {
      storeFile = File(keyFolder, signing.getProperty("storeFile"))
      storePassword = signing.getProperty("password")
      keyAlias = signing.getProperty("keyAlias")
      keyPassword = signing.getProperty("password")
    }
    buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  lint { checkReleaseBuilds = false }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies { testImplementation("junit:junit:4.13.2") }
