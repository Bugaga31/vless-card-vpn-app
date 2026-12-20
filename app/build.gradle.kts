import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Build 111 = «1.2.0», 112 = 1.2.1, …; 101-110 = 1.1.0-1.1.9; up to 100 — 1.0.<n>. The workflow names the tag the same way.
// v2: build 500 = «2.0.0», 501 = 2.0.1, …; 111-499 keep the 1.x mapping for old tags.
fun versionOf(n: Int) = if (n >= 500) "2.0.${n - 500}" else if (n > 110) "1.2.${n - 111}" else if (n > 100) "1.1.${n - 101}" else "1.0.$n"
val standalonePreview = providers.gradleProperty("standalonePreview").orNull == "true"
val ruField = providers.gradleProperty("ruField").orNull == "true"
require(!ruField || standalonePreview) { "Field builds require a dedicated standalone package" }
val releaseNumber = if (ruField) 507 else if (standalonePreview) 505 else providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 505
val betaPreview = providers.gradleProperty("betaPreview").orNull == "true"
// Release universal APK must run native x86 on CI, not translate Go/ARM system-register instructions.
// Dedicated arm64 split stays small. Legacy ARM-only builds remain available explicitly.
val armOnly = (betaPreview && providers.gradleProperty("emulatorAbis").orNull != "true") || providers.gradleProperty("armOnly").orNull == "true"
// -PsplitAbi=true: besides the universal APK, also build one APK per ABI (arm64 is ~2x smaller to download).
val splitAbi = providers.gradleProperty("splitAbi").orNull == "true"
val targetAbis = if (armOnly) listOf("arm64-v8a", "armeabi-v7a") else listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

// Xray-core for Android (2dust/AndroidLibXrayLite), pinned by version and SHA-256.
val xrayVersion = "v26.10.31"
val xraySha256 = "2efdf731b1ed624eb1cb0d5a4d0aa95c0672e89f9702226d1ba2dc90308630b6"
val xrayAar = layout.buildDirectory.file("xray/libv2ray-$xrayVersion.aar")
val torVersion = "16.0"
val torApks = mapOf(
    "arm64-v8a" to Triple("tor-browser-android-aarch64", "2e24d41a54161ee3791477ba021de847844f224231055b2651f93930a0a7573f", listOf("libTor.so", "libLyrebird.so", "libConjure.so")),
    "armeabi-v7a" to Triple("tor-browser-android-armv7", "b55982271cae356dd89e6eea34ec06ca78764078dc03af2bd975ddac34bfc66e", listOf("libTor.so", "libLyrebird.so", "libConjure.so")),
    "x86_64" to Triple("tor-browser-android-x86_64", "f9e79971bc2245f98da6d661915f30a5bd6552a2cf72a9fab6f371d999876df1", listOf("libTor.so", "libLyrebird.so")),
)
val fetchXray by tasks.registering {
    outputs.file(xrayAar)
    doLast {
        val dest = xrayAar.get().asFile
        fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (dest.isFile && sha(dest) == xraySha256) return@doLast
        dest.parentFile.mkdirs()
        val tmp = File(dest.path + ".part")
        val url = "https://github.com/2dust/AndroidLibXrayLite/releases/download/$xrayVersion/libv2ray.aar"
        uri(url).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
        check(sha(tmp) == xraySha256) { "libv2ray.aar checksum mismatch" }
        tmp.renameTo(dest)
    }
}
val fetchTor by tasks.registering {
    outputs.dir(layout.buildDirectory.dir("generated/tor"))
    outputs.dir(layout.buildDirectory.dir("generated/tor-pins"))
    doLast {
        val out = layout.buildDirectory.dir("generated/tor").get().asFile
        fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        // Libraries extracted from an older pinned APK must not survive a version bump: the marker (outside jniLibs)
        // names the APK hash they came from.
        val pins = layout.buildDirectory.dir("generated/tor-pins").get().asFile
        fun valid(abi: String, libs: List<String>, want: String) = File(pins, "$abi.sha256").let { it.isFile && it.readText() == want } &&
            libs.all { l ->
            val f = File(out, "$abi/$l"); f.isFile && f.length() > 1_000_000 &&
                f.readBytes().copyOfRange(0, 4).contentEquals(byteArrayOf(0x7f.toByte(), 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        }
        for ((abi, spec) in torApks) {
            val (name, want, libs) = spec
            if (valid(abi, libs, want)) continue
            val tmp = File(out, "$abi.apk.part"); tmp.parentFile.mkdirs()
            // Older pinned versions leave dist; the official archive retains identical bytes.
            // Never drop pinning, substitute a newer version, or continue on checksum failure.
            val urls = listOf(
                "https://dist.torproject.org/torbrowser/$torVersion/$name-$torVersion.apk",
                "https://archive.torproject.org/tor-package-archive/torbrowser/$torVersion/$name-$torVersion.apk")
            for ((index, url) in urls.withIndex()) {
                try {
                    uri(url).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                } catch (error: java.io.IOException) {
                    tmp.delete()
                    if (index == urls.lastIndex) throw error
                    continue
                }
                check(sha(tmp) == want) { "Tor Browser APK checksum mismatch for $abi" }
                break
            }
            check(sha(tmp) == want) { "Tor Browser APK checksum mismatch for $abi" }
            val dir = File(out, abi); dir.mkdirs()
            ZipFile(tmp).use { z ->
                for (l in libs) {
                    val e = z.getEntry("lib/$abi/$l") ?: if (l == "libConjure.so") continue else error("$l missing in $abi APK")
                    z.getInputStream(e).use { input -> File(dir, l).outputStream().use { input.copyTo(it) } }
                }
            }
            pins.mkdirs(); File(pins, "$abi.sha256").writeText(want)
            tmp.delete()
        }
    }
}

// GeoIP country selectors are ineffective without a loaded database. Pinned upstream data,
// bundled at build time: the phone never downloads a country database during connection.
val fetchTorGeo by tasks.registering {
    val target=layout.buildDirectory.dir("generated/tor-geo-assets")
    outputs.dir(target)
    doLast {
        val root=target.get().asFile;root.mkdirs()
        val hashes=mapOf("geoip" to "5f0ebc505ad5a5b219f9c053ce6228c837669364349a1a70c236192dd99a1c3d",
            "geoip6" to "d6bc775efb8f970afacbb702ea0c80dbf9e2add32232afcfe3f376a972503b56")
        for((name,want) in hashes) {
            val file=File(root,name)
            fun valid()=file.isFile && MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {"%02x".format(it)}==want
            if(valid()) continue
            val tmp=File(root,"$name.part")
            uri("https://gitlab.torproject.org/api/v4/projects/tpo%2Fcore%2Ftor/repository/files/src%2Fconfig%2F$name/raw?ref=a0062a3e3e623c4e81af96b2d744de635356b565").toURL().openStream().use {input->tmp.outputStream().use {input.copyTo(it)}}
            check(tmp.renameTo(file)) {"Cannot install Tor GeoIP asset"}
            check(valid()) {"Tor GeoIP checksum mismatch"}
        }
    }
}

android {
    namespace = "com.vlesscardvpn"
    compileSdk = 34
    defaultConfig {
        applicationId = if (ruField) "com.vlesscardvpn.preview507" else if (standalonePreview) "com.vlesscardvpn.preview505" else if (betaPreview) "com.vlesscardvpn.beta2" else "com.vlesscardvpn"
        manifestPlaceholders["vpnAppLabel"] = if (ruField) "VLESS Card · RU 2.0.7" else if (standalonePreview) "VLESS Card 2.0.5" else if (betaPreview) "VLESS Card · Beta" else "VLESS Card"
        minSdk = 24
        targetSdk = 34
        versionCode = releaseNumber
        versionName = versionOf(releaseNumber) + if (standalonePreview) "-preview" else ""
        buildConfigField("boolean", "STANDALONE_PREVIEW", standalonePreview.toString())
        // No shared privileged credential in distributable APKs. Reports need a future server-side intake.
        buildConfigField("String", "REPORT_KEY", "\"\"")
        // AGP forbids ndk.abiFilters together with ABI splits, so the split block carries the same list.
        if (!splitAbi) ndk { abiFilters.addAll(targetAbis) }
    }
    splits {
        abi {
            isEnable = splitAbi
            reset()
            include(*targetAbis.toTypedArray())
            isUniversalApk = true
        }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    buildTypes {
        release {
            // R8: drops unused code (mostly material-icons-extended) — classes.dex was ~32 MB.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
    buildFeatures { compose = true; buildConfig = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libbyedpi.so"; keepDebugSymbols += "**/libtpws.so" }
        // With ABI splits ndk.abiFilters is off, so drop the x86 libgojni.so that libv2ray.aar ships.
        if (splitAbi && armOnly) jniLibs { excludes += "lib/x86/**"; excludes += "lib/x86_64/**" }
    }
    if (ruField) sourceSets["main"].manifest.srcFile("src/ruField/AndroidManifest.xml")
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/byedpi"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/hev"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/tor"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/tor-geo-assets"))
}


tasks.withType<Test> {
    testLogging {
        events("failed", "standard_out")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
dependencies {
    implementation(files(xrayAar).builtBy(fetchXray))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.google.zxing:core:3.5.3") // QR codes of server links (no camera, no Play services)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

fun sdkDir(): String = System.getenv("ANDROID_HOME") ?: Properties().apply {
    rootProject.file("local.properties").inputStream().use { load(it) }
}.getProperty("sdk.dir")

// Reproducible source builds; install NDK 27.2.12479018 before building.
val buildByeDpi by tasks.registering(Exec::class) {
    inputs.dir(rootProject.file("native/byedpi"))
    inputs.dir(rootProject.file("native/tpws"))
    inputs.file(rootProject.file("native/build-byedpi.sh"))
    inputs.file(rootProject.file("native/launcher.c"))
    inputs.property("armOnly", armOnly)
    inputs.file(rootProject.file("native/cached-build.py"))
    inputs.property("ndkVersion", "27.2.12479018")
    outputs.dir(layout.buildDirectory.dir("generated/byedpi"))
    outputs.file(layout.buildDirectory.file("generated/byedpi-cache.json"))
    commandLine("python3", rootProject.file("native/cached-build.py").absolutePath, "build-byedpi.sh",
        "${sdkDir()}/ndk/27.2.12479018", layout.buildDirectory.dir("generated/byedpi").get().asFile.absolutePath,
        if (armOnly) "arm" else "all")
}
val buildHev by tasks.registering(Exec::class) {
    inputs.dir(rootProject.file("native/hev-socks5-tunnel"))
    inputs.file(rootProject.file("native/build-hev.sh"))
    inputs.property("armOnly", armOnly)
    inputs.file(rootProject.file("native/cached-build.py"))
    inputs.property("ndkVersion", "27.2.12479018")
    outputs.dir(layout.buildDirectory.dir("generated/hev"))
    outputs.file(layout.buildDirectory.file("generated/hev-cache.json"))
    commandLine("python3", rootProject.file("native/cached-build.py").absolutePath, "build-hev.sh",
        "${sdkDir()}/ndk/27.2.12479018", layout.buildDirectory.dir("generated/hev").get().asFile.absolutePath,
        if (armOnly) "arm" else "all")
}
tasks.named("preBuild").configure { dependsOn(buildByeDpi, buildHev, fetchXray, fetchTor, fetchTorGeo) }

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    if (System.getenv("GITHUB_ACTIONS") == "true") {
        addTestListener(object : org.gradle.api.tasks.testing.TestListener {
            override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
            override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}
            override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
                if (result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE)
                    println("::error title=JVM test::${test.className}.${test.name}")
            }
            override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {}
        })
    }
}
