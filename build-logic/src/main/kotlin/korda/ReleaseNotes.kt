package korda

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private val releaseVersionPattern = Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")
private val releaseHistoryPaths = arrayOf("build-logic/", "gradle/", "gradlew", "gradlew.bat", "build.gradle.kts",
    "settings.gradle.kts", "gradle.properties", "LICENSE", "THIRD_PARTY_NOTICES.md")

/** Escape repository-controlled text for a release note line. */
private fun releaseMarkdown(text: String): String =
    text.replace(Regex("\\s+"), " ").trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("@", "&#64;").replace(Regex("([\\\\`*_~\\[\\]])")) { "\\${it.value}" }

/** Generate product-scoped release notes from Git and the associated GitHub pull requests. */
internal fun writeReleaseNotes(directory: Path, tag: ReleaseTag, output: Path) {
    val repository = System.getenv("GITHUB_REPOSITORY") ?: error("Missing GitHub repository")
    require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Invalid GitHub repository" }
    val base = "https://github.com/$repository"
    /** Reads the repository's release history in the selected checkout. */
    fun git(vararg args: String): String = releaseCommand(directory, listOf("git", *args))
    /** Queries GitHub release metadata for the selected repository. */
    fun gh(vararg args: String): String = releaseCommand(directory, listOf("gh", *args))
    val published = gh("api", "--paginate", "repos/$repository/releases?per_page=100", "--jq",
        ".[] | select(.draft == false and .prerelease == false) | .tag_name").lineSequence().toSet()
    val versionOrder = compareBy<String>(
        { it.substringAfterLast("/v").split('.')[0].toBigInteger() },
        { it.substringAfterLast("/v").split('.')[1].toBigInteger() },
        { it.substringAfterLast("/v").split('.')[2].toBigInteger() }
    )
    val previous = git("tag", "--merged", tag.commit, "--list", "${tag.product}/v*").lineSequence()
        .filter { it in published && it.startsWith("${tag.product}/v") && releaseVersionPattern.matches(it.substringAfterLast("/v")) }
        .filter { versionOrder.compare(it, tag.name) < 0 }.maxWithOrNull(versionOrder)
    val range = if (previous == null) tag.commit else "refs/tags/$previous..${tag.commit}"
    val included = git("rev-list", range).lineSequence().toSet()
    val modulePath = "modules/${tag.product}/"
    val paths = listOf(modulePath) + releaseHistoryPaths
    val commits = git("log", "--reverse", "--topo-order", "--full-history", "--format=%H",
        range, "--", *paths.toTypedArray()).lineSequence().filter(releaseSha::matches)
    val pullNotes = sortedMapOf<Int, String>()
    val commitNotes = mutableListOf<String>()
    val contributors = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
    commits.forEach { commit ->
        val fields = git("show", "-s", "--format=%P%x00%s%x00%an", commit).split('\u0000')
        require(fields.size == 3) { "Invalid Git history record $commit" }
        val parents = fields[0].split(' ').filter(releaseSha::matches)
        val arguments = if (parents.isEmpty()) listOf("--root", commit) else listOf(parents.first(), commit)
        if (git("diff-tree", "-r", "--no-renames", "--no-commit-id", "--name-only",
                *(arguments + listOf("--") + paths).toTypedArray()).isBlank()) return@forEach
        if (previous == null && git("ls-tree", "--name-only", commit, "--", modulePath.removeSuffix("/")).isBlank()) return@forEach
        val raw = gh("api", "--paginate", "--slurp", "repos/$repository/commits/$commit/pulls?per_page=100")
        val pages = groovy.json.JsonSlurper().parseText(raw) as? List<*> ?: error("Invalid associated pull requests")
        val merged = pages.filterIsInstance<List<*>>().flatMap { it.filterIsInstance<Map<*, *>>() }.filter { pull ->
            pull["merged_at"] != null && pull["merge_commit_sha"] in included &&
                ((pull["base"] as? Map<*, *>)?.get("repo") as? Map<*, *>)?.get("full_name")
                    .toString().equals(repository, ignoreCase = true)
        }
        if (merged.isEmpty()) {
            commitNotes += "- ${releaseMarkdown(fields[1])} ([${commit.take(7)}]($base/commit/$commit))"
            if (fields[2].isNotBlank()) contributors += releaseMarkdown(fields[2])
        }
        for (pull in merged) {
            val number = (pull["number"] as? Number)?.toInt() ?: error("Invalid pull request number")
            val title = releaseMarkdown(pull["title"].toString())
            pullNotes[number] = "- $title ([#$number]($base/pull/$number))"
            val login = (pull["user"] as? Map<*, *>)?.get("login") as? String
            if (login != null && login.matches(Regex("[A-Za-z0-9_-]+(?:\\[bot])?"))) contributors += "@$login"
        }
    }
    val notes = buildList {
        add(if (previous == null) "First published release of ${tag.product}."
            else "Changes since [$previous]($base/releases/tag/$previous).")
        if (pullNotes.isNotEmpty()) addAll(listOf("", "## Pull requests", "") + pullNotes.values)
        if (commitNotes.isNotEmpty()) addAll(listOf("", "## Commits", "") + commitNotes)
        if (contributors.isNotEmpty()) addAll(listOf("", "## Contributors", "", contributors.joinToString(", ")))
        if (pullNotes.isEmpty() && commitNotes.isEmpty()) addAll(listOf("", "No changes to the product or its shared build inputs."))
    }
    output.parent.createDirectories()
    output.writeText(notes.joinToString("\n", postfix = "\n"))
}
