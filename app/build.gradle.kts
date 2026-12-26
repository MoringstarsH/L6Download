import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

evaluationDependsOn(":car-helper")

abstract class EmbedCarHelperApkTask : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceApkDir: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:Input
    abstract val expectedPackageName: Property<String>

    @get:Input
    abstract val expectedVersionName: Property<String>

    @get:Input
    abstract val expectedVersionCode: Property<Int>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val sourceDirProp = sourceApkDir.get()
        val sourceDir = sourceDirProp.asFile
        val builtArtifacts = builtArtifactsLoader.get().load(sourceDirProp)
            ?: throw GradleException(
                "No AGP BuiltArtifacts metadata found in ${sourceDir.absolutePath}. " +
                    "Ensure :car-helper assemble task produced output-metadata.json and a single variant APK."
            )

        val elements = builtArtifacts.elements.toList()
        if (elements.size != 1) {
            throw GradleException(
                "Expected exactly 1 deterministic :car-helper APK artifact in ${sourceDir.absolutePath}, " +
                    "found ${elements.size}: ${elements.map { it.outputFile }}"
            )
        }
        val element = elements.single()
        val apkFile = File(element.outputFile)
        if (!apkFile.isFile) {
            throw GradleException("Car-helper APK artifact file does not exist: ${apkFile.absolutePath}")
        }
        if (builtArtifacts.applicationId != expectedPackageName.get()) {
            throw GradleException(
                "Car-helper applicationId mismatch: expected=${expectedPackageName.get()}, actual=${builtArtifacts.applicationId}"
            )
        }
        val actualVersionName = element.versionName?.takeIf { it.isNotBlank() }
            ?: throw GradleException(
                "Car-helper APK artifact metadata is missing versionName in ${sourceDir.absolutePath}"
            )
        if (actualVersionName != expectedVersionName.get()) {
            throw GradleException(
                "Car-helper versionName mismatch: expected=${expectedVersionName.get()}, actual=$actualVersionName"
            )
        }
        val actualVersionCode = element.versionCode
            ?: throw GradleException(
                "Car-helper APK artifact metadata is missing versionCode in ${sourceDir.absolutePath}"
            )
        if (actualVersionCode != expectedVersionCode.get()) {
            throw GradleException(
                "Car-helper versionCode mismatch: expected=${expectedVersionCode.get()}, actual=$actualVersionCode"
            )
        }

        val embeddedDir = File(outputDir.get().asFile, "embedded")
        if (embeddedDir.exists()) {
            embeddedDir.deleteRecursively()
        }
        embeddedDir.mkdirs()

        val targetApk = File(embeddedDir, "l6helper.apk")
        apkFile.copyTo(targetApk, overwrite = true)

        val digest = MessageDigest.getInstance("SHA-256")
        targetApk.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val sizeBytes = targetApk.length()

        val metaJson = buildString {
            appendLine("{")
            appendLine("  \"packageName\": \"${expectedPackageName.get()}\",")
            appendLine("  \"versionName\": \"${expectedVersionName.get()}\",")
            appendLine("  \"versionCode\": ${expectedVersionCode.get()},")
            appendLine("  \"sha256\": \"$sha256\",")
            appendLine("  \"sizeBytes\": $sizeBytes")
            appendLine("}")
        }
        File(embeddedDir, "l6helper-meta.json").writeText(metaJson, Charsets.UTF_8)

        logger.lifecycle(
            "[L6Download] Embedded car-helper APK: ${apkFile.name} -> assets/embedded/l6helper.apk " +
                "(v${expectedVersionName.get()}/${expectedVersionCode.get()}, $sizeBytes bytes, sha256=${sha256.take(12)}...)"
        )
    }
}

val releaseStoreFilePath = (project.findProperty("RELEASE_STORE_FILE") as String?)
    ?: System.getenv("RELEASE_STORE_FILE")
val releaseStorePassword = (project.findProperty("RELEASE_STORE_PASSWORD") as String?)
    ?: System.getenv("RELEASE_STORE_PASSWORD")
val releaseKeyAlias = (project.findProperty("RELEASE_KEY_ALIAS") as String?)
    ?: System.getenv("RELEASE_KEY_ALIAS")
val releaseKeyPassword = (project.findProperty("RELEASE_KEY_PASSWORD") as String?)
    ?: System.getenv("RELEASE_KEY_PASSWORD")

val hasReleaseSigning = !releaseStoreFilePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

val carHelperProject = project(":car-helper")
val carHelperAndroid = carHelperProject.extensions.getByType(ApplicationExtension::class.java)
val carHelperPackageName = carHelperAndroid.defaultConfig.applicationId?.takeIf { it.isNotBlank() }
    ?: throw GradleException(":car-helper defaultConfig.applicationId is missing")
val carHelperVersionName = carHelperAndroid.defaultConfig.versionName?.takeIf { it.isNotBlank() }
    ?: throw GradleException(":car-helper defaultConfig.versionName is missing")
val carHelperVersionCode = carHelperAndroid.defaultConfig.versionCode
    ?: throw GradleException(":car-helper defaultConfig.versionCode is missing")

android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
    buildFeatures { buildConfig = true }
    namespace = "com.flymeauto.apkinstaller"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.flymeauto.apkinstaller"
        minSdk = 24
        targetSdk = 34
        versionCode = 15
        versionName = "1.7.1"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        val isRelease = variant.buildType == "release"
        val helperBuildType = if (isRelease && hasReleaseSigning) "release" else "debug"
        val helperTaskName = ":car-helper:assemble${helperBuildType.replaceFirstChar { it.uppercase() }}"
        val capVariant = variant.name.replaceFirstChar { it.uppercase() }

        val embedTask = tasks.register<EmbedCarHelperApkTask>("embedCarHelper${capVariant}Apk") {
            dependsOn(helperTaskName)
            sourceApkDir.set(carHelperProject.layout.buildDirectory.dir("outputs/apk/$helperBuildType"))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
            expectedPackageName.set(carHelperPackageName)
            expectedVersionName.set(carHelperVersionName)
            expectedVersionCode.set(carHelperVersionCode)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(embedTask, EmbedCarHelperApkTask::outputDir)
    }
}

gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any { task ->
        task.path.startsWith(":app:") &&
            (task.name.contains("Release", ignoreCase = false)) &&
            (task.name.startsWith("assemble") || task.name.startsWith("bundle") || task.name.startsWith("package"))
    }
    if (wantsRelease && !hasReleaseSigning) {
        throw GradleException(
            "Release build requires explicit signing credentials " +
                "(RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD). " +
                "Silent fallback to debug signing is disabled. Use :app:assembleDebug for local builds."
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("dev.mobile:dadb:1.2.10")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    testImplementation("org.json:json:20231013")
}
