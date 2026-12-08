plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val syncRuntimeGuides by tasks.registering(Sync::class) {
    from(rootProject.file("docs")) {
        include("ai-guide.md", "tv-guide.md", "drag-guide.md", "openapi.yaml")
    }
    into(layout.buildDirectory.dir("generated/assets/guides"))
}

android {
    namespace = "site.gwghome.aicontrol"
    compileSdk = 35

    defaultConfig {
        applicationId = "site.gwghome.aicontrol"
        minSdk = 22
        targetSdk = 35
        versionCode = 59
        versionName = "0.1.58"

        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
    }

    sourceSets["main"].assets.srcDir(syncRuntimeGuides.map { it.destinationDir })
    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }

    lint {
        abortOnError = true
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

tasks.named("preBuild") {
    dependsOn(syncRuntimeGuides)
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")

    testImplementation("junit:junit:4.13.2")
    androidTestCompileOnly(files(androidComponents.sdkComponents.sdkDirectory.map {
        it.file("platforms/android-${android.compileSdk}/optional/android.test.base.jar")
    }))
}
