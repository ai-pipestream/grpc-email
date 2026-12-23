plugins {
    application
}

dependencies {
    implementation(project(":email-api"))
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services)
    implementation(libs.angus.mail)
    implementation(libs.poi)
    implementation(libs.poi.scratchpad)
    runtimeOnly(libs.log4j.core)

    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "ai.pipestream.email.server.GrpcEmailServer"
}

// The same tests in a JVM whose default charset is not UTF-8. What a message
// says must not depend on how the server's JVM is configured, so nothing may
// decode or encode with the default charset.
val testLatin1Default by tasks.registering(Test::class) {
    description = "Runs the tests with ISO-8859-1 as the default charset."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    defaultCharacterEncoding = "ISO-8859-1"
    // Written out here, not read back from the line above, so that
    // DefaultCharsetTest fails when that line is lost.
    systemProperty("test.expectedDefaultCharset", "ISO-8859-1")
}

tasks.test {
    defaultCharacterEncoding = "UTF-8"
    systemProperty("test.expectedDefaultCharset", "UTF-8")
}

tasks.check {
    dependsOn(testLatin1Default)
}
