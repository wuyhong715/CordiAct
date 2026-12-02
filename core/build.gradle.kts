plugins { kotlin("jvm") }

kotlin { jvmToolchain(17) }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.3.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.3.2")
    implementation("org.tomlj:tomlj:1.1.1")
    compileOnly("org.checkerframework:checker-qual:3.21.2")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.0.202609011348-r")
    implementation("com.github.mwiede:jsch:0.2.21")
    testImplementation(kotlin("test"))
    testImplementation("org.eclipse.jgit:org.eclipse.jgit:7.8.0.202609011348-r")
    testImplementation("com.github.mwiede:jsch:0.2.21")
}

tasks.test {
    useJUnitPlatform()
    if (providers.environmentVariable("CORDIACT_NATIVE_REMOTE_KIND").isPresent) {
        testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
