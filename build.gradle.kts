import java.util.Properties

buildscript {
    dependencies {
        constraints {
            // Kover's HTML report renders through FreeMarker; the version it brings is open to
            // GHSA-27j2-h3m2-8237 (path traversal in template loading).
            classpath(libs.freemarker)
        }
    }
}

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.plugin.publish) // Also applies java-gradle-plugin.
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
}

group = "io.github.ahmetsirim"
// Tag-driven at release: the publish pipeline passes VERSION_NAME derived from the git tag;
// local builds fall back to the development version.
version = providers.gradleProperty("VERSION_NAME").getOrElse("0.2.0-SNAPSHOT")

repositories {
    google() // AGP's gradle-api lives on Google's Maven repository.
    mavenCentral()
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.asm)

    // Compiled against, never bundled: the consumer's own AGP provides these classes at runtime.
    // Pinned to the lowest AGP whose Variants API we rely on, so newer API never sneaks in.
    compileOnly(libs.agp.api)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("config/detekt/detekt.yml")
}

gradlePlugin {
    website = "https://github.com/AhmetSIRIM/kot"
    vcsUrl = "https://github.com/AhmetSIRIM/kot"
    plugins {
        create("kot") {
            id = "io.github.ahmetsirim.kot"
            implementationClass = "io.github.ahmetsirim.kot.KotPlugin"
            displayName = "kot"
            description = "Verifies the consumer floors a built AAR or JAR emits (Kotlin metadata version, minCompileSdk, minAndroidGradlePluginVersion, bytecode major) against the declared floors."
            tags = listOf("kotlin-metadata", "aar", "jar", "android", "jvm", "compatibility", "verification", "library")
        }
    }
}

// Holds the TestKit tests, which launch real Gradle builds; src/test holds the plain JVM unit tests.
val functionalTest: SourceSet = sourceSets.create("functionalTest")

// Lets GradleRunner.withPluginClasspath() inject the unpublished plugin into the test builds.
gradlePlugin.testSourceSets(functionalTest)

// The source set is created after the Kotlin DSL generated its typed accessors, so its
// configurations are looked up by name.
val functionalTestImplementation: Configuration = configurations.getByName("functionalTestImplementation")
val functionalTestRuntimeOnly: Configuration = configurations.getByName("functionalTestRuntimeOnly")

dependencies {
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core)
    testRuntimeOnly(libs.junit.platform.launcher) // Gradle does not put the launcher on the runtime classpath itself.

    functionalTestImplementation(gradleTestKit())

    functionalTestImplementation(libs.junit.jupiter)
    functionalTestImplementation(libs.kotest.assertions.core)
    functionalTestRuntimeOnly(libs.junit.platform.launcher)

    functionalTestImplementation(libs.asm) // AarFixture synthesizes the fixture AAR's class files with it.
}

tasks.test {
    useJUnitPlatform()
}

// The Kover agent for the Gradle daemons that the TestKit builds run in; the plugin code runs
// there, not in the test JVM.
val testKitKoverAgent: Configuration = configurations.create("testKitKoverAgent") { isTransitive = false }
dependencies {
    testKitKoverAgent(libs.kover.jvm.agent)
}

val functionalTestCoverage: Provider<RegularFile> = layout.buildDirectory.file("kover/functionalTest.ic")

val functionalTestTask: TaskProvider<Test> = tasks.register<Test>("functionalTest") {
    group = "verification"
    description = "Runs the Gradle TestKit functional tests."
    testClassesDirs = functionalTest.output.classesDirs
    classpath = functionalTest.runtimeClasspath
    useJUnitPlatform()

    // TestKit reads its directory from this property, and the gradle.properties in that directory
    // reaches every daemon it starts. Through it each daemon loads the Kover agent, which writes
    // the coverage of the plugin code when the daemon exits.
    val testKitDirectory: Provider<Directory> = layout.buildDirectory.dir("functional-test-kit")
    val agentArguments: Provider<RegularFile> = layout.buildDirectory.file("kover/functional-test-agent.args")
    val agentJar: FileCollection = testKitKoverAgent
    val coverageFile: Provider<RegularFile> = functionalTestCoverage
    inputs.files(agentJar).withPropertyName("testKitKoverAgent")
    outputs.file(coverageFile).withPropertyName("functionalTestCoverage")
    systemProperty("org.gradle.testkit.dir", testKitDirectory.get().asFile.absolutePath)
    // Before Gradle 9.7, a build with the configuration cache rejects a Java agent under TestKit.
    // Builds on such a Gradle that use the cache run from this directory, which loads no agent.
    systemProperty(
        "kot.functionalTest.agentFreeTestKitDir",
        layout.buildDirectory.dir("functional-test-kit-agent-free").get().asFile.absolutePath,
    )

    doFirst {
        val coverage: File = coverageFile.get().asFile
        coverage.delete() // The agent appends; a report from an earlier run must not add to this one.
        agentArguments.get().asFile.apply {
            parentFile.mkdirs()
            writeText("report.file=${coverage.absolutePath}\nreport.append=true\ninclude=io.github.ahmetsirim.kot.*\n")
        }
        testKitDirectory.get().asFile.apply {
            mkdirs()
            // Gradle's default daemon heap and metaspace, which a jvmargs line replaces, plus the agent.
            // The quotes keep a path with spaces in one argument; Properties escapes the backslashes
            // of a Windows path.
            val agentOption = "-javaagent:${agentJar.singleFile.absolutePath}=file:${agentArguments.get().asFile.absolutePath}"
            val daemonProperties = Properties().apply {
                setProperty("org.gradle.jvmargs", "-Xmx512m -XX:MaxMetaspaceSize=384m \"$agentOption\"")
            }
            resolve("gradle.properties").writer().use { writer -> daemonProperties.store(writer, null) }
        }
    }
}

tasks.check {
    dependsOn(functionalTestTask)
}

kover {
    currentProject {
        // Kover counts every source set other than test as code under test; the fixtures of the
        // functional tests are not.
        sources {
            includedSourceSets.add(SourceSet.MAIN_SOURCE_SET_NAME)
        }
        instrumentation {
            // The test JVM of this task only drives TestKit; its coverage comes from the daemons.
            disabledForTestTasks.add(functionalTestTask.name)
        }
    }
    reports {
        total {
            // Derived from the task, so every Kover report runs the functional tests first.
            additionalBinaryReports.add(functionalTestTask.map { functionalTestCoverage.get().asFile })
            // Branches show the untested paths that a fully covered line can still hide.
            log {
                coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.BRANCH
                format = "Branch coverage of the unit and functional tests: <value>%"
            }
        }
    }
}

// The body of the GitHub Release: the CHANGELOG.md section of the version being built. Fails when
// the changelog has no section for that version, so a release cannot go out without its entry.
tasks.register("releaseNotes") {
    group = "publishing"
    description = "Writes the changelog section of the current version to build/release-notes.md."

    val changelog: RegularFile = layout.projectDirectory.file("CHANGELOG.md")
    val releaseNotes: Provider<RegularFile> = layout.buildDirectory.file("release-notes.md")
    val versionName: String = project.version.toString()
    inputs.file(changelog)
    inputs.property("versionName", versionName)
    outputs.file(releaseNotes)

    doLast {
        val lines: List<String> = changelog.asFile.readLines()
        val headingIndex: Int = lines.indexOfFirst { line: String -> line.startsWith("## [$versionName]") }
        if (headingIndex < 0) throw GradleException("CHANGELOG.md has no section for version $versionName.")

        // A section ends at the next version heading or at the link references that close the file.
        val linkReference = Regex("""^\[[^\]]+]: .*""")
        val section: String = lines
            .drop(headingIndex + 1)
            .takeWhile { line: String -> !line.startsWith("## [") && !linkReference.matches(line) }
            .joinToString(separator = "\n")
            .trim()
        if (section.isEmpty()) throw GradleException("The CHANGELOG.md section for version $versionName is empty.")

        releaseNotes.get().asFile.writeText(section + "\n")
    }
}
