import java.io.DataOutputStream
import java.security.MessageDigest
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val split = providers.gradleProperty("splitAbi").orNull=="true"
val legacy = rootProject.file("app")
val shared = tasks.register<Sync>("sharedTransport") {
    from(legacy.resolve("src/main/java/com/vlesscardvpn")) {
        include("core/LocalSecrets.kt","core/Bg.kt","core/CancellableProbe.kt","core/ProbeCancellation.kt",
            "core/NetworkHandoff.kt","core/NetworkObservation.kt","core/NetworkPath.kt","core/NetworkIdentity.kt",
            "core/Net.kt","core/TProxyService.kt","core/LinkStabilityPolicy.kt","core/TelegramProbe.kt",
            "core/DnsPolicy.kt","core/KaringRuData.kt","model/Base64.kt",
            "field/FieldSession.kt","field/FieldState.kt","field/FieldSearch.kt","field/FieldContinuity.kt",
            "field/FieldCatalog.kt","field/FieldVpn.kt","field/Rhythm.kt")
    }
    into(layout.buildDirectory.dir("shared"))
}
val assets = tasks.register<Sync>("liteAssets") {
    inputs.file(legacy.resolve("build/generated/tor-geo-assets/geoip"))
    from(legacy.resolve("src/main/assets")) { include("licenses/*") }
    into(layout.buildDirectory.dir("liteAssets"))
    doLast {
        val geo=legacy.resolve("build/generated/tor-geo-assets/geoip").readBytes()
        check(MessageDigest.getInstance("SHA-256").digest(geo).joinToString("") { "%02x".format(it) } ==
            "5f0ebc505ad5a5b219f9c053ce6228c837669364349a1a70c236192dd99a1c3d")
        DataOutputStream(destinationDir.resolve("ranges.bin").outputStream().buffered()).use { out ->
            var last=-1L
            geo.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() && it[0] in '0'..'9' }.forEach { line ->
                val (a,b,cc)=line.split(',')
                val start=a.toLong()
                val end=b.toLong()
                require(start>last && start<=end && end<=0xffffffffL && cc.length==2)
                out.writeInt(start.toInt())
                out.writeInt(end.toInt())
                out.writeBytes(cc)
                last=end
            }
        }
    }
}
android {
    namespace="com.vlesscardvpn"
    compileSdk=34
    defaultConfig {
        applicationId="com.vlesscardvpn.preview600"
        minSdk=24
        targetSdk=34
        versionCode=600
        versionName="3.0.0-preview"
    }
    splits.abi {
        isEnable=split
        reset()
        include("arm64-v8a","armeabi-v7a","x86","x86_64")
        isUniversalApk=true
    }
    androidResources.ignoreAssetsPattern="*.dat"
    buildFeatures { buildConfig=true }
    buildTypes {
        release {
            isMinifyEnabled=true
            isShrinkResources=true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),"lite.pro")
        }
    }
    compileOptions {
        sourceCompatibility=JavaVersion.VERSION_1_8
        targetCompatibility=JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget="1.8" }
    sourceSets["main"].java.srcDir(layout.buildDirectory.dir("shared"))
    sourceSets["main"].jniLibs.srcDir(legacy.resolve("build/generated/hev"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("liteAssets"))
    packaging.jniLibs.useLegacyPackaging=true
    testOptions.unitTests.isReturnDefaultValues=true
}
tasks.named("preBuild").configure { dependsOn(shared,assets,":app:buildHev",":app:fetchXray") }
dependencies {
    implementation(files(legacy.resolve("build/xray/libv2ray-v26.10.31.aar")).builtBy(":app:fetchXray"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
