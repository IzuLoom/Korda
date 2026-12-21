import java.net.URI

// The warmup may have resolved some inputs from Google after a Central 429.
// Keep both cache identities visible without issuing new repository requests.
if (gradle.startParameter.isOffline) {
    val mirrorUrl = URI("https://maven-central.storage-download.googleapis.com/maven2/")
    beforeSettings {
        pluginManagement.repositories.maven {
            url = mirrorUrl
            content {
                excludeGroupAndSubgroups("org.gradle.toolchains")
                excludeModule("org.gradle.kotlin.kotlin-dsl", "org.gradle.kotlin.kotlin-dsl.gradle.plugin")
                excludeModule("org.gradle.kotlin", "gradle-kotlin-dsl-plugins")
            }
        }
        dependencyResolutionManagement.repositories.maven {
            url = mirrorUrl
        }
    }
    beforeProject {
        afterEvaluate {
            if (repositories.isNotEmpty()) {
                repositories.maven {
                    url = mirrorUrl
                }
            }
        }
    }
}
