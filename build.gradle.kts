plugins {
    kotlin("jvm") version "2.0.21"
}

repositories { mavenCentral() }

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}

kotlin { jvmToolchain(21) }
tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "skipped", "failed") }
}
