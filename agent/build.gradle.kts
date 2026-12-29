plugins {
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":common"))
    api(project(":framework"))
    api(project(":runtime"))
    api(libs.serialization.json)
}

mavenPublishing {
    coordinates(artifactId = "koaks")
}
