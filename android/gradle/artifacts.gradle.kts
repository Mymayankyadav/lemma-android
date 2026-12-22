import groovy.json.JsonSlurper

val androidProject = rootProject.layout.projectDirectory
val lockFile = androidProject.file("artifacts.lock")
val prepareScript = androidProject.file("buildSrc/lemma-artifacts.mjs")
val savedRecords = androidProject.dir("attestations")
val output = layout.buildDirectory.dir("lemma-artifacts")
val capacitorAssets = layout.projectDirectory.dir("src/main/assets")

val lock = JsonSlurper().parse(lockFile.asFile) as Map<*, *>
check(lock.keys == setOf("schemaVersion", "sourceRevision", "release") && lock["schemaVersion"] == 1) {
    "Invalid artifacts.lock schema"
}
val hasAttestedRelease = lock["release"] != null
extra["lemmaAttestedWeb"] = hasAttestedRelease
extra["lemmaArtifactAssets"] = output.map { it.dir("assets") }

tasks.register<Exec>("prepareLemmaArtifacts") {
    group = "build"
    description = "Verifies and unpacks the pinned Lemma release for Android."
    inputs.files(lockFile, prepareScript, savedRecords).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(listOf("capacitor.config.json", "capacitor.plugins.json", "public/cordova.js", "public/cordova_plugins.js")
        .map(capacitorAssets::file)).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(output)
    commandLine("node", prepareScript.asFile, lockFile.asFile, output.get().asFile, capacitorAssets.asFile)
}
