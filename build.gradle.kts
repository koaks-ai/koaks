import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.maven.publish) apply false
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    dependencies {
        "testImplementation"(platform(rootProject.libs.junit.bom))
        "testImplementation"(rootProject.libs.kotlin.test)
        "testRuntimeOnly"(rootProject.libs.junit.engine)
        "testRuntimeOnly"(rootProject.libs.junit.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}

configure(subprojects - project(":examples")) {
    apply(plugin = "java-library")
    apply(plugin = "com.vanniktech.maven.publish")

    extensions.configure<MavenPublishBaseExtension> {
        publishToMavenCentral()
        signAllPublications()
        pom {
            name.set(project.name)
            description.set("Koaks agent framework for Kotlin/JVM")
            url.set("https://github.com/koaks-ai/koaks")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("gmjneko")
                    name.set("GMJneko")
                }
            }
            scm {
                url.set("https://github.com/koaks-ai/koaks")
                connection.set("scm:git:https://github.com/koaks-ai/koaks.git")
            }
        }
    }
}
