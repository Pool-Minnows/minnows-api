plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "minnows-api"

// Develop against the rating-engine checkout next to this repo.
// Later, CI can depend on a published version instead.
includeBuild("../rating-engine") {
    dependencySubstitution {
        substitute(module("com.poolminnows:rating-engine")).using(project(":lib"))
    }
}
