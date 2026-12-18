// A successful Gradle invocation may contain a disabled, excluded or NO-SOURCE selector.
// Check execution after the requested tasks without adding dependencies that could mask omissions.
gradle.projectsEvaluated {
    if (parent != null) return@projectsEvaluated
    val gate = "verifyLibraryTaskExecution"
    val requested = startParameter.taskNames.filter { it != ":$gate" }
    require(requested.isNotEmpty() && requested.distinct() == requested) { "Missing or duplicated library selector" }
    val selectors = requested.map { path ->
        require(Regex(":[a-z][a-z0-9-]*:[A-Za-z]+").matches(path)) { "Invalid library selector $path" }
        rootProject.tasks.getByPath(path)
    }
    val required = selectors.toMutableList()
    for (task in selectors) {
        if (task.name == "check" && task.project.plugins.hasPlugin("java")) {
            required += task.project.tasks.getByName("test")
            required += task.project.tasks.getByName("testFloor")
            if (task.project.plugins.hasPlugin("java-gradle-plugin")) {
                required += task.project.tasks.getByName("validatePlugins")
                required += task.project.tasks.getByName("functionalTest")
            }
        }
    }
    rootProject.tasks.register(gate) {
        mustRunAfter(required)
        doLast {
            for (task in required) {
                val result = task.state
                check(result.executed && !result.skipped && result.failure == null) {
                    "Missing library task execution: ${task.path} (${result.skipMessage ?: "not executed"})"
                }
            }
        }
    }
}
