plugins {
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":common"))
    api(libs.coroutines.core)
    implementation(libs.serialization.json)

    testImplementation(project(":agent"))
}
