plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("com.github.mwiede:jsch:0.2.21")
    api("org.bouncycastle:bcprov-jdk18on:1.79")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // Pass CREWD and CREW_SSH_* through for integration tests against a real crewd/sshd.
    listOf("CREWD", "CREW_SSH_TEST", "CREW_SSH_AUTHORIZED_KEYS", "CREW_SSH_COMMAND").forEach { key ->
        System.getenv(key)?.let { environment(key, it) }
    }
}
