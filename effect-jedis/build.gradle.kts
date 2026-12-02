plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    `java-library`
    `java-test-fixtures`
    alias(libs.plugins.maven.publish)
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

// The test fixtures serve this module's own tests and are not published. The publishing plugin adds the
// sources variant after this script runs, hence afterEvaluate.
afterEvaluate {
    val javaComponent = components["java"] as AdhocComponentWithVariants
    listOf("testFixturesApiElements", "testFixturesRuntimeElements", "testFixturesSourcesElements").forEach {
        javaComponent.withVariantsFromConfiguration(configurations[it]) { skip() }
    }
}
