plugins {
    id("io.github.drownek.plugwright") version "2.0.4"
    kotlin("jvm")
    id("com.gradleup.shadow")
}

val staffSpellApiJar = providers.gradleProperty("staffSpellApiJar").orNull?.let(::file)
if (staffSpellApiJar != null) require(staffSpellApiJar.isFile) { "Staff spell API JAR does not exist: $staffSpellApiJar" }
val staffSpellApiDependency: Any = staffSpellApiJar?.let { files(it) }
    ?: "ru.ruscrafting.arc:arc-staff-spells-api:0.1.1"
val dungeonsApiJar = providers.gradleProperty("dungeonsApiJar").orNull?.let(::file)
if (dungeonsApiJar != null) require(dungeonsApiJar.isFile) { "Dungeons API JAR does not exist: $dungeonsApiJar" }
val dungeonsApiDependency: Any = dungeonsApiJar?.let { files(it) }
    ?: "ru.ruscrafting.arc:arc-dungeons-api:0.1.1"
val e2eRuntimeDir = rootProject.file("build/paper-e2e")

dependencies {
    implementation(project(":domain"))
    implementation(project(":storage-mysql"))
    implementation(project(":network-redis"))
    implementation("ru.ruscrafting.arc:arc-core-paper:2.7.117")
    implementation("ru.ruscrafting.arc:arc-core-paper-menu:2.7.117")
    implementation("ru.ruscrafting.arc:arc-core-logging:2.7.117")
    implementation("ru.ruscrafting.arc:arc-core-sql:2.7.117")
    implementation("ru.ruscrafting.arc:arc-core-redis:2.7.117")
    implementation("ru.ruscrafting.arc:arc-core-menu:2.7.117")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:2.7.117")
    compileOnly(staffSpellApiDependency)
    compileOnly(dungeonsApiDependency)
    compileOnly("ru.ruscrafting.arc:arc-ranks-api:0.1.2")
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
    compileOnly("ru.ruscrafting.thirdparty:rediseconomy:4.5.12") { isTransitive = false }
    compileOnly("net.william278.husksync:husksync-bukkit:3.8.7+1.21.8")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.16")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:2.7.117")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:2.7.117")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
    testImplementation("ru.ruscrafting.thirdparty:rediseconomy:4.5.12") { isTransitive = false }
    testImplementation(staffSpellApiDependency)
    testImplementation(dungeonsApiDependency)
    testImplementation("ru.ruscrafting.arc:arc-ranks-api:0.1.2")
    testImplementation("com.sk89q.worldedit:worldedit-bukkit:7.4.6")
    testImplementation("com.sk89q.worldguard:worldguard-bukkit:7.0.22")
}

val pluginVersion = version.toString()

tasks.processResources {
    inputs.property("pluginVersion", pluginVersion)
    filesMatching("plugin.yml") {
        expand("version" to pluginVersion)
    }
}

tasks.shadowJar {
    archiveBaseName.set("ArcDuels")
    archiveClassifier.set("")
    mergeServiceFiles()
    exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
    exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
    exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
    exclude("ru/arc/paper/api/**")
    exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
    exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
    exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
    exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
    exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
    exclude("ru/arc/staffspells/api/**")
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}

val dungeonsApiAbsentTest = tasks.register<Test>("dungeonsApiAbsentTest") {
    description = "Bootstraps ArcDuels with the optional ArcDungeons API absent from the JVM classpath."
    group = "verification"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath.filter {
        !it.name.startsWith("arc-dungeons-api-") && it.canonicalFile != dungeonsApiJar?.canonicalFile
    }
    filter { includeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutDungeonsApiTest") }
}
tasks.register<Test>("ranksApiAbsentTest") {
    description = "Bootstraps ArcDuels with the optional ArcRanks API absent from the JVM classpath."
    group = "verification"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath.filter { !it.name.startsWith("arc-ranks-api-") }
    filter { includeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutRanksApiTest") }
}
tasks.test {
    filter { excludeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutDungeonsApiTest") }
    filter { excludeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutRanksApiTest") }
    filter { excludeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutEconomyApiTest") }
}

tasks.register<Test>("economyApiAbsentTest") {
    description = "Verifies free duels bootstrap without the optional economy provider API."
    group = "verification"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath.filter {
        !it.name.startsWith("rediseconomy-") && !it.name.startsWith("VaultAPI-")
    }
    filter { includeTestsMatching("ru.ruscrafting.duels.paper.ArcDuelsWithoutEconomyApiTest") }
}

// Isolated real-Paper tests run separately from the fast JVM suite.
plugwright {
    minecraftVersion.set("26.3")
    runDir.set(layout.buildDirectory.dir("plugwright"))
    testsDir.set(layout.buildDirectory.dir("paper-client/e2e"))
    downloadNode.set(true)
    nodeVersion.set("22.14.0")
    acceptEula.set(true)
    jvmArgs.set(listOf("-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=2"))
    writeFiles {
        for (plugin in listOf("PacketEvents", "ARC", "ArcCore")) {
            file("plugins/$plugin.jar", e2eRuntimeDir.resolve("$plugin.jar"))
        }
        file("server.properties", projectDir.resolve("src/test/e2e/fixtures/server.properties"))
        file("plugins/ARC/modules/runtime.yml", projectDir.resolve("src/test/e2e/fixtures/arc-runtime.yml"))
        file("plugins/ARC/modules/redis.yml", projectDir.resolve("src/test/e2e/fixtures/arc-redis.yml"))
        file("plugins/ARC/modules/ops-http.yml", projectDir.resolve("src/test/e2e/fixtures/arc-ops-http.yml"))
        file("plugins/ArcDuels/config.yml", projectDir.resolve("src/test/e2e/fixtures/config.yml"))
    }
}

tasks.named<me.drownek.plugwright.PlugwrightTestTask>("plugwrightTest") {
    serverJarPath.set(e2eRuntimeDir.resolve("paper.jar").absolutePath)
}
