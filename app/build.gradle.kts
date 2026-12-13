plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val moqEnabled = providers.gradleProperty("moq").map(String::toBoolean).orElse(false).get()
val moqAssets = layout.buildDirectory.dir("generated/assets/moq")
val moqJni = layout.buildDirectory.dir("generated/jni/moq")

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
        versionCode = 91
        versionName = "0.1.90"
        buildConfigField("boolean", "MOQ_ENABLED", moqEnabled.toString())
        if (moqEnabled) ndk.abiFilters += "arm64-v8a"

        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
    }

    sourceSets["main"].assets.srcDir(syncRuntimeGuides.map { it.destinationDir })
    if (moqEnabled) {
        sourceSets["main"].assets.srcDir(moqAssets)
        sourceSets["main"].jniLibs.srcDir(moqJni)
    }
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

if (moqEnabled) {
    val sdkDirectory = androidComponents.sdkComponents.sdkDirectory
    val buildMoqNative by tasks.registering(Exec::class) {
        val native = rootProject.file("moq/native")
        val cargoTarget = layout.buildDirectory.dir("intermediates/moq-cargo")
        inputs.files(native.resolve("Cargo.toml"), native.resolve("Cargo.lock"), native.resolve("src"))
        inputs.files(rootProject.file("moq/build-android.sh"),
            rootProject.file("moq/prepare-deps.py"), rootProject.file("moq/patches"))
        val output = moqJni.map { it.file("arm64-v8a/libai_control_moq.so") }
        outputs.file(output)
        workingDir(native)
        doFirst {
            commandLine("sh", rootProject.file("moq/build-android.sh"),
                sdkDirectory.get().asFile.absolutePath, cargoTarget.get().asFile.absolutePath,
                output.get().asFile.absolutePath)
        }
    }
    val buildMoqWeb by tasks.registering(Exec::class) {
        val web = rootProject.file("moq/web")
        inputs.files(fileTree(web) { exclude("node_modules/**") })
        val output = moqAssets.map { it.file("moq.js") }
        outputs.dir(moqAssets)
        workingDir(web)
        doFirst {
            commandLine("sh", "-c", "npm ci --no-audit --no-fund && node build.mjs \"\$1\"",
                "build-moq-web", output.get().asFile.absolutePath)
        }
    }
    tasks.named("preBuild") { dependsOn(buildMoqNative, buildMoqWeb) }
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
