plugins {
    id("com.android.application")
}

android {
    namespace = "jeeptrack.driver"
    compileSdk = 36
    defaultConfig {
        applicationId = "jeeptrack.driver"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        // The wire codec lives in protocol/kotlin; compile it straight into the app instead of copying it.
        getByName("main").kotlin.directories.add("../../../protocol/kotlin/src/main/kotlin")
    }
    packaging { resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties") }
}

dependencies {
    implementation("org.eclipse.paho:org.eclipse.paho.mqttv5.client:1.2.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

// The dev CA (public cert, not a secret) is bundled so the app can verify the broker. Never copy ca.key.
val copyDevCa = tasks.register<Copy>("copyDevCa") {
    val ca = file("../../../infra/certs/ca.crt")
    from(ca)
    into("src/main/res/raw")
    rename { "dev_ca.crt" }
    doFirst { require(ca.exists()) { "infra/certs/ca.crt not found - run: bash infra/gen-certs.sh" } }
}
tasks.named("preBuild") { dependsOn(copyDevCa) }
