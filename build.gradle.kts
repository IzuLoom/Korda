plugins { base }

// IDE task selectors often use the absolute path, e.g. :build.
for (phase in listOf("clean", "assemble", "check")) {
    tasks.named(phase) {
        dependsOn(subprojects.map { "${it.path}:$phase" })
    }
}
tasks.check { dependsOn(gradle.includedBuild("build-logic").task(":test")) }

tasks.register("checkAll") {
    group = "verification"
    description = "Run all checks available on the current host for every product."
    dependsOn(tasks.check)
    dependsOn(subprojects.map { "${it.path}:checkAll" })
}
