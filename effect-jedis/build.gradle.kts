plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    `java-library`
    `java-test-fixtures`
    `maven-publish`
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":effect-core"))
    api(libs.jedis)

    testFixturesApi(libs.jedis)
    testImplementation(project(":effect-test"))
}

java {
    withSourcesJar()
}

val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}
