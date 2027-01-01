import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val rustProjectDir = file("src/main/rust/hoshiepub")
val uniffiOutDir = layout.buildDirectory.dir("generated/source/uniffi/main/kotlin").get().asFile
val rustDebugJniLibsDir = layout.buildDirectory.dir("jniLibs/debug").get().asFile
val rustReleaseJniLibsDir = layout.buildDirectory.dir("jniLibs/release").get().asFile
val verdandiProjectDir = rootProject.file("components/verdandi")
val verdandiDebugJniLibsDir = layout.buildDirectory.dir("verdandi-jniLibs/debug").get().asFile
val verdandiReleaseJniLibsDir = layout.buildDirectory.dir("verdandi-jniLibs/release").get().asFile
val verdandiNativeBuildDir = layout.buildDirectory.dir("verdandi-cmake").get().asFile
val cargo = System.getenv("HOME") + "/.cargo/bin/cargo"
val localProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.isFile) propsFile.inputStream().use { load(it) }
}
val hostExeSuffix = if (System.getProperty("os.name").lowercase().contains("win")) ".exe" else ""
val sdkCandidates = listOfNotNull(
    localProps.getProperty("sdk.dir"),
    System.getenv("ANDROID_HOME"),
    System.getenv("ANDROID_SDK_ROOT"),
).filter { it.isNotBlank() && file(it).isDirectory }
val androidSdkDir = sdkCandidates.firstOrNull { dir ->
    File(dir, "cmake/3.31.6/bin/cmake$hostExeSuffix").isFile &&
        File(dir, "cmake/3.31.6/bin/ninja$hostExeSuffix").isFile &&
        File(dir, "ndk/29.0.14206865/build/cmake/android.toolchain.cmake").isFile
} ?: sdkCandidates.firstOrNull()
val androidNdkHome = System.getenv("ANDROID_NDK_HOME")
    ?.takeIf { it.isNotBlank() && File(it, "build/cmake/android.toolchain.cmake").isFile }
    ?: androidSdkDir?.let { File(it, "ndk/29.0.14206865").absolutePath }
    ?: "/opt/homebrew/share/android-ndk"
val androidCmakeBin = androidSdkDir?.let { File(it, "cmake/3.31.6/bin/cmake$hostExeSuffix").absolutePath }
    ?: "cmake$hostExeSuffix"
val androidNinjaBin = androidSdkDir?.let { File(it, "cmake/3.31.6/bin/ninja$hostExeSuffix").absolutePath }
    ?: "ninja$hostExeSuffix"
val secrets = Properties().apply {
    val secretsFile = rootProject.file("secrets.properties")
    if (secretsFile.isFile) secretsFile.inputStream().use { load(it) }
}
val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_FILE").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
val releaseAbi = providers.gradleProperty("releaseAbi").getOrElse("arm64-v8a")
require(releaseAbi in listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull
val releaseVersionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull()
val belldandyApplicationId = "misaka.dorothy1210.belldandy"
val forkApplicationId = providers.gradleProperty("forkApplicationId").orNull?.trim().orEmpty()
val forkApplicationIdSuffix = providers.gradleProperty("forkApplicationIdSuffix").orNull?.trim().orEmpty()
require(forkApplicationId.isEmpty() || forkApplicationIdSuffix.isEmpty()) {
    "Set only one of forkApplicationId and forkApplicationIdSuffix."
}
require(forkApplicationId.isEmpty() || forkApplicationId.matches(Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$"""))) {
    "forkApplicationId must be empty or a full lowercase application ID such as $belldandyApplicationId."
}
require(
    forkApplicationIdSuffix.isEmpty() ||
        forkApplicationIdSuffix.matches(Regex("\\.[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*"))
) {
    "forkApplicationIdSuffix must be empty or a dot-prefixed package suffix such as .en"
}
val forkAppLabel = providers.gradleProperty("forkAppLabel").orNull?.trim().orEmpty()
val forkRepositoryUrl = providers.gradleProperty("forkRepositoryUrl").orNull?.trim().orEmpty()
    .ifEmpty { "https://github.com/HuangAntimony/Hoshi-Reader-Android" }
require('"' !in forkRepositoryUrl && '\\' !in forkRepositoryUrl) {
    "forkRepositoryUrl must not contain quotes or backslashes."
}
val disableUpstreamAppUpdates = providers.gradleProperty("disableUpstreamAppUpdates").orNull?.toBooleanStrictOrNull()
    ?: (forkApplicationId.isNotEmpty() || forkApplicationIdSuffix.isNotEmpty())
val forkIcon = providers.gradleProperty("forkIcon").orNull?.trim().orEmpty().ifEmpty { "default" }
require(forkIcon in setOf("default", "belldandy")) {
    "forkIcon must be 'default' or 'belldandy'."
}
val buildCommitSha = providers.gradleProperty("buildCommitSha").orElse(
    if (rootProject.file(".git").exists()) {
        providers.exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.map { it.trim() }
    } else {
        providers.provider { "" }
    }
).get()
require(buildCommitSha.isEmpty() || buildCommitSha.matches(Regex("[0-9a-f]{40}"))) {
    "buildCommitSha must be a full lowercase Git commit SHA."
}
if (providers.gradleProperty("releaseVersionCode").isPresent && releaseVersionCode == null) {
    throw GradleException("releaseVersionCode must be an integer.")
}
val releaseSigningValues = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val isReleaseSigningRequested = releaseSigningValues.any { !it.isNullOrBlank() }
val isReleaseSigningConfigured = releaseSigningValues.all { !it.isNullOrBlank() } &&
    releaseKeystorePath?.let { file(it).isFile } == true

if (isReleaseSigningRequested && !isReleaseSigningConfigured) {
    throw GradleException(
        "Release signing requires ANDROID_KEYSTORE_FILE, ANDROID_KEYSTORE_PASSWORD, " +
            "ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD, and the keystore file must exist."
    )
}

val hostLibExtension = when {
    System.getProperty("os.name").lowercase().contains("mac") -> "dylib"
    System.getProperty("os.name").lowercase().contains("win") -> "dll"
    else -> "so"
}

android {
    namespace = "moe.antimony.hoshi"
    ndkVersion = "29.0.14206865"
    buildToolsVersion = "37.0.0"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "moe.antimony.hoshi"
        minSdk = 26
        targetSdk = 36
        versionCode = 10600
        versionName = "1.6.0"
        releaseVersionCode?.let { versionCode = it }
        releaseVersionName?.let { versionName = it }
        buildConfigField("String", "BUILD_COMMIT_SHA", "\"$buildCommitSha\"")
        buildConfigField("String", "BUILD_REPOSITORY_URL", "\"$forkRepositoryUrl\"")
        buildConfigField("boolean", "UPSTREAM_APP_UPDATES_ENABLED", (!disableUpstreamAppUpdates).toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                targets += listOf("hoshidicts_jni", "hoshilocalaudio_jni")
            }
        }
    }

    if (isReleaseSigningConfigured) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                if (releaseKeystorePath.endsWith(".p12", ignoreCase = true) ||
                    releaseKeystorePath.endsWith(".pkcs12", ignoreCase = true)
                ) {
                    storeType = "PKCS12"
                }
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        configureEach {
            val key = "HOSHI_GOOGLE_CLIENT_ID_${name.uppercase()}"
            val clientId = providers.environmentVariable(key).getOrElse(secrets.getProperty(key, "")).trim()
            buildConfigField("String", "HOSHI_GOOGLE_CLIENT_ID", "\"$clientId\"")
            val suffix = if (name == "release") forkApplicationIdSuffix else ""
            manifestPlaceholders["googleOAuthRedirectScheme"] = clientId.split('.').reversed().joinToString(".")
                .ifEmpty {
                    if (name == "release" && forkApplicationId.isNotEmpty()) "$forkApplicationId.$name.oauth"
                    else "moe.antimony.hoshi$suffix.$name.oauth"
                }
        }
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Hoshi Debug"
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (forkApplicationIdSuffix.isNotEmpty()) {
                applicationIdSuffix = forkApplicationIdSuffix
            }
            manifestPlaceholders["appLabel"] = forkAppLabel.ifEmpty { "Hoshi Reader" }
            ndk {
                // Each release APK targets one ABI. CI publishes ARM builds, and debug also supports x86_64.
                //noinspection ChromeOsAbiSupport
                abiFilters += listOf(releaseAbi)
            }
            if (isReleaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        generateLocaleConfig = true
    }
    lint {
        disable += "DirectSystemCurrentTimeMillisUsage"
        warningsAsErrors = true
        // External releases should trigger a planned upgrade, not break a previously green build.
        informational += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    sourceSets["main"].java.directories.add(uniffiOutDir.absolutePath)
    sourceSets["debug"].jniLibs.directories.add(rustDebugJniLibsDir.absolutePath)
    sourceSets["debug"].jniLibs.directories.add(verdandiDebugJniLibsDir.absolutePath)
    sourceSets["release"].jniLibs.directories.add(rustReleaseJniLibsDir.absolutePath)
    sourceSets["release"].jniLibs.directories.add(verdandiReleaseJniLibsDir.absolutePath)
    if (forkIcon == "belldandy") {
        require(forkApplicationId == belldandyApplicationId || forkApplicationId == "moe.antimony.hoshi.en" ||
            forkApplicationIdSuffix == ".en") {
            "forkIcon=belldandy requires $belldandyApplicationId or the legacy moe.antimony.hoshi.en package."
        }
        sourceSets["release"].res.directories.add("src/forkIcon/res")
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        if (forkApplicationId.isNotEmpty()) {
            variant.applicationId.set(forkApplicationId)
        }
        if (forkApplicationId == belldandyApplicationId) {
            variant.outputs.forEach { output ->
                if (releaseVersionCode == null) output.versionCode.set(10000)
                if (releaseVersionName == null) output.versionName.set("1.0.0")
            }
        }
    }
}

dependencies {
    implementation(libs.google.play.services.auth)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.androidx.browser)
    implementation(libs.jsoup)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.compose.material3)
    implementation(libs.material.color.utilities)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.coil.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.work)
    implementation(libs.ankidroid.api)
    implementation(libs.google.dagger.hilt.android)
    implementation(libs.re2j)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.protobuf)
    implementation(variantOf(libs.jna) { artifactType("aar") })
    ksp(libs.androidx.hilt.compiler)
    ksp(libs.google.dagger.hilt.android.compiler)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(variantOf(libs.jna) { artifactType("jar") })
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

val buildRustHost by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    outputs.file(rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension"))

    commandLine(cargo, "build", "--lib")
}

val generateUniffiKotlin by tasks.registering(Exec::class) {
    dependsOn(buildRustHost)
    workingDir = rustProjectDir

    val hostLibPath = rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension")

    inputs.file(hostLibPath)
    inputs.file(rustProjectDir.resolve("uniffi.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.lock"))
    outputs.dir(uniffiOutDir)

    commandLine(
        cargo,
        "run",
        "--features",
        "bindgen",
        "--bin",
        "uniffi-bindgen",
        "--",
        "generate",
        "--library",
        hostLibPath.absolutePath,
        "--config",
        rustProjectDir.resolve("uniffi.toml").absolutePath,
        "--language",
        "kotlin",
        "--out-dir",
        uniffiOutDir.absolutePath,
        "--no-format",
    )
}

val buildRustAndroidDebug by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.property("androidNdkHome", androidNdkHome)
    outputs.files(
        rustDebugJniLibsDir.resolve("arm64-v8a/libhoshiepub.so"),
        rustDebugJniLibsDir.resolve("x86_64/libhoshiepub.so"),
    )

    commandLine(
        cargo,
        "ndk",
        "-t",
        "arm64-v8a",
        "-t",
        "x86_64",
        "-o",
        rustDebugJniLibsDir.absolutePath,
        "build",
        "--lib",
    )
}

val buildRustAndroidRelease by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.property("androidNdkHome", androidNdkHome)
    inputs.property("releaseAbi", releaseAbi)
    outputs.file(rustReleaseJniLibsDir.resolve("$releaseAbi/libhoshiepub.so"))

    commandLine(
        cargo,
        "ndk",
        "-t",
        releaseAbi,
        "-o",
        rustReleaseJniLibsDir.absolutePath,
        "build",
        "--lib",
        "--release",
    )
}

tasks.named("preBuild") {
    dependsOn(generateUniffiKotlin)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(generateUniffiKotlin)
    source(uniffiOutDir)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(buildRustHost)
    systemProperty("jna.library.path", rustProjectDir.resolve("target/debug").absolutePath)
}

abstract class BuildVerdandiTask : DefaultTask() {
    @get:javax.inject.Inject
    abstract val execOperations: org.gradle.process.ExecOperations

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val variantTag: Property<String>

    @get:Input
    abstract val ndkHome: Property<String>

    @get:Input
    abstract val cmakeBin: Property<String>

    @get:Input
    abstract val ninjaBin: Property<String>

    @get:Internal
    abstract val nativeBuildRoot: DirectoryProperty

    @get:OutputDirectory
    abstract val outputJniLibsDir: DirectoryProperty

    @TaskAction
    fun run() {
        val toolchain = File(ndkHome.get(), "build/cmake/android.toolchain.cmake")
        require(toolchain.isFile) { "Missing Android NDK CMake toolchain at ${toolchain.absolutePath}" }
        val src = sourceDir.get().asFile
        val outRoot = outputJniLibsDir.get().asFile
        val variant = variantTag.get()
        for (abi in abis.get()) {
            val buildDir = File(nativeBuildRoot.get().asFile, "$variant/$abi").apply { mkdirs() }
            execOperations.exec {
                commandLine(
                    cmakeBin.get(),
                    "--fresh",
                    "-S", src.absolutePath,
                    "-B", buildDir.absolutePath,
                    "-G", "Ninja",
                    "-DCMAKE_TOOLCHAIN_FILE=${toolchain.absolutePath}",
                    "-DCMAKE_MAKE_PROGRAM=${ninjaBin.get()}",
                    "-DANDROID_ABI=$abi",
                    "-DANDROID_PLATFORM=android-26",
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
            }
            execOperations.exec {
                commandLine(cmakeBin.get(), "--build", buildDir.absolutePath)
            }
            val builtSo = File(buildDir, "libverdandi.so")
            require(builtSo.isFile) { "Missing compiled Verdandi library: ${builtSo.absolutePath}" }
            val dstDir = File(outRoot, abi).apply { mkdirs() }
            builtSo.copyTo(File(dstDir, "libverdandi.so"), overwrite = true)
        }
    }
}

val buildVerdandiAndroidDebug by tasks.registering(BuildVerdandiTask::class) {
    sourceDir.set(verdandiProjectDir)
    abis.set(listOf("arm64-v8a", "x86_64"))
    variantTag.set("debug")
    ndkHome.set(androidNdkHome)
    cmakeBin.set(androidCmakeBin)
    ninjaBin.set(androidNinjaBin)
    nativeBuildRoot.set(verdandiNativeBuildDir)
    outputJniLibsDir.set(verdandiDebugJniLibsDir)
}

val buildVerdandiAndroidRelease by tasks.registering(BuildVerdandiTask::class) {
    sourceDir.set(verdandiProjectDir)
    abis.set(listOf(releaseAbi))
    variantTag.set("release")
    ndkHome.set(androidNdkHome)
    cmakeBin.set(androidCmakeBin)
    ninjaBin.set(androidNinjaBin)
    nativeBuildRoot.set(verdandiNativeBuildDir)
    outputJniLibsDir.set(verdandiReleaseJniLibsDir)
}

afterEvaluate {
    tasks.named("preDebugBuild") {
        dependsOn(buildRustAndroidDebug, buildVerdandiAndroidDebug)
    }
    tasks.named("preReleaseBuild") {
        dependsOn(buildRustAndroidRelease, buildVerdandiAndroidRelease)
    }
}
