// Plain JVM Kotlin with no Android SDK: the lyrics sources, blends, matching, parsers, models and
// the lyric clock. The Android app depends on it, and a desktop app can too.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    id("org.jetbrains.kotlin.jvm")
    jacoco
}

jacoco {
    toolVersion = "0.8.16"
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions.jvmTarget = JvmTarget.JVM_11
}

dependencies {
    api("com.google.code.gson:gson:2.14.0")
    api("com.squareup.okhttp3:okhttp:5.5.0")
    api("com.squareup.retrofit2:retrofit:3.0.0")
    api("com.squareup.retrofit2:converter-gson:3.0.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("javax.inject:javax.inject:1")
    implementation("com.atilika.kuromoji:kuromoji-ipadic:0.9.0")
    // Android ships the XmlPull API; a desktop app adds kxml2 at runtime.
    compileOnly("xmlpull:xmlpull:1.1.3.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
}

tasks.named<Test>("test") {
    extensions.configure<JacocoTaskExtension> {
        destinationFile = layout.buildDirectory.file("jacoco/test.exec").get().asFile
    }
    finalizedBy("jacocoTestReport")
    doFirst {
        val execution = layout.buildDirectory.file("jacoco/test.exec").get().asFile
        if (execution.exists() && !execution.delete()) {
            throw GradleException("Could not remove stale JaCoCo execution data")
        }
    }
}

val validateJacocoExecutionData = tasks.register("validateJacocoExecutionData") {
    group = "verification"
    description = "Validates JaCoCo execution data from JVM tests."
    dependsOn("test")
    doLast {
        val execution = layout.buildDirectory.file("jacoco/test.exec").get().asFile
        if (!execution.isFile || execution.length() == 0L) {
            throw GradleException("JaCoCo execution data was not produced by :core:test")
        }
    }
}

tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn("test", validateJacocoExecutionData)
    executionData.setFrom(layout.buildDirectory.file("jacoco/test.exec"))
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/test/html"))
    }
}
