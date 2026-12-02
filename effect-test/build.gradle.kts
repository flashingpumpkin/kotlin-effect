plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    `java-library`
    alias(libs.plugins.maven.publish)
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":effect-core"))
}
