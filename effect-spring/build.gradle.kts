plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    `java-library`
    `maven-publish`
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":effect-core"))
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.autoconfigure)

    compileOnly(platform(libs.spring.boot.bom))
    compileOnly(libs.slf4j.api)
    compileOnly(libs.micrometer.context.propagation)
    compileOnly(libs.spring.security.core)
    compileOnly(libs.spring.tx)

    testImplementation(libs.spring.boot.test)
    testImplementation(libs.assertj.core)
    testImplementation(libs.slf4j.api)
    testImplementation(libs.micrometer.context.propagation)
    testImplementation(libs.spring.security.core)
    testImplementation(libs.spring.tx)
    testImplementation(libs.spring.jdbc)
    testImplementation(libs.spring.boot.jdbc)
    testRuntimeOnly(libs.logback.classic)
    testRuntimeOnly(libs.h2)
}

java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}
