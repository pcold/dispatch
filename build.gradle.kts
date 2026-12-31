plugins {
    alias(conventions.plugins.kotlin.jvm)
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

kotlinLint { detektConfig.from("detekt.yml") }

// Gradle generates the wrapper.
diffSize { testGlobs = listOf("**/src/test/**", "tests/**", "gradlew*", "gradle/wrapper/**") }

// It would write to the git config that all worktrees of a clone share, and replace the hooks of a dispatcher.
tasks.installGitHooks { enabled = false }

tasks.startScripts {
    // As in dispatch.sh. The JVM cannot set it, and the commands that it starts must inherit it.
    doLast { unixScript.writeText(unixScript.readText().replaceFirst("#!/bin/sh\n", "#!/bin/sh\numask 077\n")) }
}

tasks.test {
    inputs.files(tasks.installDist)
    systemProperty("launcher", tasks.installDist.get().destinationDir.resolve("bin/dispatch").path)
}

val testMap =
    tasks.register<JavaExec>("testMap") {
        description = "Checks that Kotlin tests which ran and passed replace each ported bash test."
        dependsOn(tasks.test)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass = "dev.pmcb.dispatch.testmap.TestMapKt"
        args(tasks.test.get().reports.junitXml.outputLocation.get().asFile.path)
    }

tasks.check { dependsOn(testMap) }
