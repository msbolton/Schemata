plugins { id("buildsrc.convention.kotlin-jvm") }

dependencies {
    api(project(":schemata-target-sql"))
    api(project(":schemata-evolution"))
    implementation(project(":schemata-import-api"))
    testImplementation(project(":schemata-testkit"))
}
