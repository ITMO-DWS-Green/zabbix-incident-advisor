// Бизнес-логика: зависит только от domain; slf4j — только api, биндинг приходит из app.
dependencies {
    api(project(":domain"))
    implementation("org.slf4j:slf4j-api")
    testImplementation(testFixtures(project(":domain")))
}
