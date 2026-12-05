plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":core:model"))
    api(project(":core:common"))
    implementation(libs.javax.inject)

    testImplementation(project(":core:testing"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The local material (game screenshots and what the device recorded of them)
// is never committed, so a clean checkout has none and the replay tests skip
// (`GameCorpusReplayTest`). A plain String and a file tree as inputs: nothing
// here reads the project at execution time, so the configuration cache holds.
val materialSample = rootProject.layout.projectDirectory.dir("material-sample")
val materialPath = providers.systemProperty("babel.material").orElse(materialSample.asFile.absolutePath)

tasks.test {
    systemProperty("babel.material", materialPath.get())
    inputs.files(
        materialSample.asFileTree.matching {
            include("game-record/**/*.rec", "game-record/**/*.png", "game-record/device-*.log")
            include("game-corpus/*.png", "game-corpus/*.expect")
        },
    ).withPropertyName("gameMaterial").withPathSensitivity(PathSensitivity.RELATIVE)
}
