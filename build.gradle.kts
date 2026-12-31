plugins {
    alias(conventions.plugins.kotlin.jvm)
    alias(conventions.plugins.kotlin.serialization) apply false
    alias(conventions.plugins.detekt)
    alias(conventions.plugins.ktlint)
    application
    id("conventions.kotlin-jvm")
    id("conventions.kotlin-lint")
    id("conventions.no-comments")
    id("conventions.testing")
    id("conventions.diff-size")
}

group = "dev.pmcb"

application { mainClass = "dev.pmcb.dispatch.MainKt" }

kotlinJvm { serialization() }

dependencies { implementation(conventions.kotlinx.serialization.json) }

kotlinLint { detektConfig.from("detekt.yml") }

// Gradle generates the wrapper.
diffSize { testGlobs = listOf("**/src/test/**", "tests/**", "gradlew*", "gradle/wrapper/**") }

// It would write to the git config that all worktrees of a clone share, and replace the hooks of a dispatcher.
tasks.installGitHooks { enabled = false }

tasks.startScripts {
    // The JVM cannot set the umask of dispatch.sh, and reads and prints file names in the encoding of the locale.
    val setup = "umask 077\n[ \"$(locale charmap 2>/dev/null)\" = UTF-8 ] || export LC_ALL=C.UTF-8\n"
    doLast { unixScript.writeText(unixScript.readText().replaceFirst("\n", "\n$setup")) }
}

tasks.test {
    environment("LC_ALL", "C.UTF-8")
    inputs.files(tasks.installDist, "tests/run.sh", ".dispatch/config.sh", "example/config.sh", "example/machine.sh")
    systemProperty("launcher", tasks.installDist.get().destinationDir.resolve("bin/dispatch").path)
}

tasks.register<JavaExec>("testMap") {
    description = "Checks that Kotlin tests which ran and passed replace each ported bash test."
    dependsOn(tasks.test)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.pmcb.dispatch.testmap.TestMapKt"
    args(tasks.test.get().reports.junitXml.outputLocation.get().asFile.path)
}

tasks.check { dependsOn("testMap") }
