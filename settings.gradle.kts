pluginManagement {
    // gradle-conventions has no release yet, and refuses a checkout without the tag of its version. So this sets it there.
    val checkout = file(".gradle/gradle-conventions")
    val commit = providers.gradleProperty("conventions.commit").get()
    val version = providers.gradleProperty("conventions.version").get()

    fun git(vararg arguments: String) =
        providers.exec {
            // A git hook sets variables such as GIT_DIR, which would point these commands at this repository.
            environment = environment.filterKeys { !it.startsWith("GIT_") }
            commandLine("git", "-C", checkout.path, *arguments)
            isIgnoreExitValue = arguments.first() == "rev-parse"
        }.standardOutput.asText.get().trim()
    checkout.mkdirs()
    // The size check must count the same lines with every git configuration, so this patch names the diff algorithm.
    val patch = file("gradle/diff-algorithm.patch")
    val patched = "refs/patched/" + git("hash-object", patch.path)
    val ids = git("rev-parse", "HEAD^", "HEAD", version, patched).lines()
    if (ids.first() != commit || ids.size != 4 || ids.drop(1).distinct().size != 1) {
        git("init", "-q")
        git("fetch", "-q", "--depth=1", "https://github.com/pcold/gradle-conventions.git", commit)
        git("checkout", "-q", "--force", "--detach", commit)
        git("apply", "--index", patch.path)
        val author = arrayOf("-c", "user.name=dispatch", "-c", "user.email=dispatch@localhost")
        val plain = arrayOf("-c", "commit.gpgSign=false", "-c", "core.hooksPath=/dev/null")
        git(*author, *plain, "commit", "-q", "-m", "Pin the diff algorithm")
        listOf("refs/tags/$version", patched).forEach { git("update-ref", it, "HEAD") }
    }
    includeBuild(checkout.path)
}

plugins { id("dev.pmcb.conventions.settings") }

rootProject.name = "dispatch"
