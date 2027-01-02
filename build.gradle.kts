plugins {
    alias(conventions.plugins.kotlin.jvm)
    alias(conventions.plugins.kotlin.serialization)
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

dependencies {
    implementation(conventions.kotlinx.serialization.json)
    testImplementation("com.graphql-java:graphql-java:26.2")
}

application { mainClass = "dev.pmcb.dispatch.MainKt" }

kotlinLint { detektConfig.from("detekt.yml") }

// Gradle generates the wrapper.
diffSize {
    testGlobs = listOf("**/src/test/**", "tests/**", "gradlew*", "gradle/wrapper/**")
    // A person approved a larger change for this branch only. CI checks out no branch, so its name is in the environment.
    val local = providers.exec { commandLine("git", "branch", "--show-current") }.standardOutput.asText
    val branch = providers.environmentVariable("GITHUB_HEAD_REF").orElse(local).get().trim()
    if (branch == "disp/sca-477-dispatch-port-local-review-and-review-ca") cap = 500
}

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
    inputs.files("README.md")
    inputs.files("tests/linear.graphql", "transitions.txt", "git-hook.sh")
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
