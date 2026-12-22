plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    // Android supplies its own native builds; desktop builds make the same code testable on a JVM.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    compileOnly("org.openpnp:opencv:4.9.0-0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation("org.openpnp:opencv:4.9.0-0")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // Raw captures are private: the real-room test only runs when a local path is supplied.
    environment("ARHOME_PRIVATE_MAP", System.getenv("ARHOME_PRIVATE_MAP") ?: "")
    inputs.property("privateMap", System.getenv("ARHOME_PRIVATE_MAP") ?: "")
    environment("ARHOME_DIAGNOSTIC", System.getenv("ARHOME_DIAGNOSTIC") ?: "")
    inputs.property("diagnostic", System.getenv("ARHOME_DIAGNOSTIC") ?: "")
    maxHeapSize = "2g"
    testLogging { showStandardStreams = true }
}
