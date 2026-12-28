plugins {
    application
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":agent"))
}

application {
    mainClass.set("examples.QuickStartKt")
}

tasks.register<JavaExec>("runAgentEvents") {
    group = "application"
    description = "Print the live AgentEvent stream for an inventory lookup."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("examples.AgentEventsKt")
}
