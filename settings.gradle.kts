pluginManagement {
    // gradle-conventions has no release yet, and its plugins refuse a checkout without the tag of their version. So this
    // fetches the pinned commit into the ignored .gradle folder, and sets the tag only there.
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
    if (git("rev-parse", "HEAD", version) != "$commit\n$commit") {
        git("init", "-q")
        git("fetch", "-q", "--depth=1", "https://github.com/pcold/gradle-conventions.git", commit)
        git("checkout", "-q", "--detach", commit)
        git("tag", "-f", version)
    }
    includeBuild(checkout.path)
}

plugins { id("conventions.settings") }

rootProject.name = "dispatch"
