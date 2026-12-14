import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.MavenArtifactRepository

/** Redirect only Maven Central reads during a rate-limited retry. Preserve repository filters. */
fun RepositoryHandler.mirrorCentral() {
    withType<MavenArtifactRepository>().configureEach {
        if (url.toString().trimEnd('/') == "https://repo.maven.apache.org/maven2") {
            setUrl("https://maven-central.storage-download.googleapis.com/maven2/")
        }
    }
}

beforeSettings {
    pluginManagement.repositories.mirrorCentral()
    dependencyResolutionManagement.repositories.mirrorCentral()
}

beforeProject {
    repositories.mirrorCentral()
}
