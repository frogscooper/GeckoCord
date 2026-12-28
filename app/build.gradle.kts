plugins {
    id("com.android.application")
}

android {
    namespace = "dev.geckocord"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.geckocord"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.mozilla.geckoview:geckoview:128.0.20240725162350")
}
