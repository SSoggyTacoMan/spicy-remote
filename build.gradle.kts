plugins {
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.20" apply false
}

val coverageBase = providers.gradleProperty("coverageBase")
    .orElse(providers.environmentVariable("COVERAGE_BASE"))
val coverageHead = providers.gradleProperty("coverageHead")
    .orElse(providers.environmentVariable("COVERAGE_HEAD"))

tasks.register<Exec>("coverageToolingTest") {
    group = "verification"
    description = "Runs the changed-line coverage tool tests."
    inputs.files(
        fileTree("tools") {
            include("diff_coverage.py")
            include("tests/**/*.py")
        }
    )
    outputs.upToDateWhen { false }
    commandLine(
        "python3", "-B", "-m", "unittest", "discover",
        "-s", "tools/tests", "-p", "test_*.py"
    )
}

tasks.register<Exec>("diffCoverage") {
    group = "verification"
    description = "Reports coverage for changed executable production lines."
    dependsOn(":app:jacocoDebugTestReport", ":core:jacocoTestReport")
    inputs.property("coverageBase", coverageBase)
    inputs.property("coverageHead", coverageHead).optional(true)
    inputs.file("tools/diff_coverage.py")
    inputs.files(
        project(":app").layout.buildDirectory.file("reports/jacoco/debug/jacocoDebugTestReport.xml"),
        project(":core").layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml")
    )
    outputs.files(
        layout.buildDirectory.file("coverage/diff-coverage.json"),
        layout.buildDirectory.file("coverage/diff-coverage.md")
    )
    outputs.upToDateWhen { false }
    workingDir = rootDir
    doFirst {
        val base = coverageBase.orNull
            ?: throw GradleException("Set -PcoverageBase=<git-ref> or COVERAGE_BASE.")
        val arguments = mutableListOf(
            "python3", "-B", "tools/diff_coverage.py",
            "--repo", rootDir.absolutePath,
            "--base", base,
            "--json", layout.buildDirectory.file("coverage/diff-coverage.json").get().asFile.absolutePath,
            "--markdown", layout.buildDirectory.file("coverage/diff-coverage.md").get().asFile.absolutePath
        )
        coverageHead.orNull?.let {
            arguments.addAll(listOf("--head", it))
        }
        setCommandLine(arguments)
    }
}
