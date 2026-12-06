plugins {
    alias(libs.plugins.android.application)
    id("dev.mantikafasi.manticord.plugin")
}

manticordPlugin {
    id.set("dev.mantikafasi.manticord.translate")
    entrypoint.set("dev.mantikafasi.manticord.translate.TranslatePlugin")
    description.set("Translates messages and sends translated text")
    // Message decorators and async slash commands.
    manticordVersionMinimum.set(2)
    manticordVersionMaximumExclusive.set(3)
    async()
}

android {
    namespace = "dev.mantikafasi.manticord.translate"
    compileSdk {
        version = release(36) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "dev.mantikafasi.manticord.translate"
        minSdk = 23
        targetSdk = 36
        versionCode = 4
        versionName = "1.3"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    compileOnly(rootProject.extra["microcordSdk"]!!)
    compileOnly(libs.rxjava)
    // Renders translations through the app's message parser, onto its drawee text views.
    compileOnly(libs.androidx.appcompat)
    compileOnly(libs.fresco.drawee.span)
    compileOnly(libs.fresco)
}
