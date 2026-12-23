plugins {
    kotlin("jvm") version "2.0.21"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("org.postgresql:postgresql:42.7.2")
    implementation("com.zaxxer:HikariCP:2.7.9")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.14.0")
    implementation("org.bitbucket.b_c:jose4j:0.7.12")
    implementation("org.slf4j:slf4j-api:1.7.32")
    runtimeOnly("org.slf4j:slf4j-simple:1.7.32")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}

kotlin { jvmToolchain(21) }
application { mainClass = "griddemand.MainKt" }
tasks.test {
    useJUnitPlatform()
    // The integration tests use a database Gradle cannot see, so never reuse old results.
    outputs.upToDateWhen { false }
    testLogging { events("passed", "skipped", "failed") }
}
