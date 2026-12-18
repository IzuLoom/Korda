plugins {
    id("korda.library")
}

kordaLibrary {
    consumerMainClass = "consumer.HarnessAdkConsumer"
    integrationMainClass = "consumer.HarnessAdkIntegration"
    exportedPackages = setOf("io.github.izuloom.korda.harness.adk")
}

dependencies {
    api("io.github.izuloom.korda:harness-api:0.1.0")
    api("io.github.izuloom.korda:skills:0.1.0")

    implementation("com.google.adk:google-adk:2.0.0") {
        // Exclude unused optional third-party/provider toolsets and executors never registered by harness-adk
        // (linkage, startup, and behavior requalified across unit, consumer, integration, and aiJvmTest suites).
        exclude(group = "com.anthropic", module = "anthropic-java")
        exclude(group = "com.anthropic", module = "anthropic-java-vertex")
        exclude(group = "com.github.docker-java", module = "docker-java")
        exclude(group = "com.github.docker-java", module = "docker-java-transport-httpclient5")
        exclude(group = "com.google.cloud", module = "google-cloud-bigquery")
        exclude(group = "com.google.cloud", module = "google-cloud-speech")
        exclude(group = "com.google.cloud", module = "google-cloud-storage")
        exclude(group = "com.google.cloud", module = "google-cloud-aiplatform")
        exclude(group = "org.apache.arrow", module = "arrow-vector")
        exclude(group = "org.apache.arrow", module = "arrow-memory-core")
        exclude(group = "org.apache.arrow", module = "arrow-memory-netty")
        exclude(group = "io.modelcontextprotocol.sdk", module = "mcp")
        // Exclude duplicated or skewed transitives aligned explicitly below so strict failOnVersionConflict consumers pass.
        exclude(group = "com.google.genai", module = "google-genai")
        exclude(group = "com.google.auth", module = "google-auth-library-oauth2-http")
        exclude(group = "com.squareup.okhttp3", module = "okhttp")
        exclude(group = "com.squareup.okhttp3", module = "okhttp-jvm")
        exclude(group = "com.google.guava", module = "guava")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
        exclude(group = "com.google.protobuf", module = "protobuf-java")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("com.google.genai:google-genai:2.7.0") {
        // Align Jackson 2.20.2 / annotations 2.20 and shared Google transitives with google-adk 2.0.0 (G0 profile).
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-core")
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-databind")
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-annotations")
        exclude(group = "com.fasterxml.jackson.datatype", module = "jackson-datatype-jdk8")
        exclude(group = "com.fasterxml.jackson.datatype", module = "jackson-datatype-jsr310")
        exclude(group = "com.google.auth", module = "google-auth-library-oauth2-http")
        exclude(group = "com.google.api", module = "api-common")
        exclude(group = "com.google.guava", module = "guava")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
        exclude(group = "com.squareup.okhttp3", module = "okhttp")
        exclude(group = "com.google.protobuf", module = "protobuf-java")
        exclude(group = "commons-codec", module = "commons-codec")
        exclude(group = "io.grpc", module = "grpc-context")
        exclude(group = "com.google.code.gson", module = "gson")
    }
    implementation("io.reactivex.rxjava3:rxjava:3.1.12")
    implementation("com.google.auth:google-auth-library-oauth2-http:1.42.1") {
        exclude(group = "com.google.guava", module = "guava")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
        exclude(group = "commons-codec", module = "commons-codec")
        exclude(group = "io.grpc", module = "grpc-context")
        exclude(group = "com.google.code.gson", module = "gson")
    }
    implementation("com.fasterxml.jackson.core:jackson-core:2.20.2")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.20.2")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.20.2")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.20.2")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.20")
    // Single-version pins for shared transitives across google-adk, google-genai, and google-auth.
    // Use pure JVM variants okhttp-jvm / okio-jvm directly so Maven POM and Gradle Module Metadata
    // resolve identical artifact sets without Kotlin Multiplatform redirection skew.
    implementation("com.squareup.okhttp3:okhttp-jvm:5.3.2") {
        exclude(group = "com.squareup.okio", module = "okio")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("com.squareup.okio:okio-jvm:3.16.4") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("com.google.guava:guava:33.4.0-jre") {
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
    }
    implementation("com.google.api:api-common:2.53.0") {
        exclude(group = "com.google.guava", module = "guava")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
    }
    implementation("com.google.code.gson:gson:2.12.1") {
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }
    implementation("com.google.errorprone:error_prone_annotations:2.47.0")
    implementation("com.google.j2objc:j2objc-annotations:3.1")
    implementation("com.google.protobuf:protobuf-java:4.33.5")
    implementation("commons-codec:commons-codec:1.18.0")
    implementation("io.grpc:grpc-context:1.70.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation("org.xerial:sqlite-jdbc:3.51.1.0")
}
