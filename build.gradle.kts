buildscript {
    dependencies {
        // Match GeckoView 162's kotlin-stdlib 2.4.21 metadata (AGP 9.5 defaults to KGP 2.2.10).
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
