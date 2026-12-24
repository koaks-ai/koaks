plugins {
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.coroutines.core)
    implementation(libs.serialization.json)

    testImplementation(project(":agent"))
}
