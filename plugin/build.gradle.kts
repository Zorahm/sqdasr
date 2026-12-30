plugins {
    java
    kotlin("jvm")
    id("com.gradleup.shadow")
}

val paperApiVersion = providers.gradleProperty("paper_api_version").get()
val concentusVersion = providers.gradleProperty("concentus_version").get()
val junitVersion = providers.gradleProperty("junit_version").get()

repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
}

configurations {
    // Allow JUnit tests to exercise Paper / Adventure / Gson types directly.
    testImplementation { extendsFrom(configurations.compileOnly.get()) }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")

    implementation(project(":common"))
    implementation(kotlin("stdlib"))
    // Pure-JVM Opus decoder (zero native .dll/.so dependencies) shaded & relocated cleanly.
    implementation("io.github.jaredmdobson:concentus:$concentusVersion")

    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks {
    val hasSurrogatePath = projectDir.absolutePath.any { Character.isSurrogate(it) }
    val stagedTestDir = file("${System.getProperty("java.io.tmpdir")}/sqdasr-plugin-test-cp")
    val stagedTestLibsDir = file("${System.getProperty("java.io.tmpdir")}/sqdasr-plugin-test-libs")
    val stageTestClasspath by registering(Sync::class) {
        dependsOn(classes, testClasses)
        from(sourceSets.main.get().output)
        from(sourceSets.test.get().output)
        into(stagedTestDir)
    }
    val stageSurrogateTestLibs by registering(Sync::class) {
        dependsOn(configurations.testRuntimeClasspath)
        from({
            configurations.testRuntimeClasspath.get().files.filter { file ->
                file.isFile && file.absolutePath.any { Character.isSurrogate(it) }
            }
        })
        into(stagedTestLibsDir)
    }

    test {
        useJUnitPlatform()
        if (hasSurrogatePath) {
            dependsOn(stageTestClasspath, stageSurrogateTestLibs)
            testClassesDirs = files(stagedTestDir)
            classpath = files(stagedTestDir) +
                fileTree(stagedTestLibsDir) { include("*.jar") } +
                configurations.testRuntimeClasspath.get().filter { file ->
                    !file.absolutePath.any { Character.isSurrogate(it) }
                }
        }
    }

    processResources {
        val props = mapOf("version" to project.version.toString())
        inputs.properties(props)
        filteringCharset = "UTF-8"
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    jar {
        enabled = false
    }

    shadowJar {
        archiveBaseName.set("sqdasr-plugin")
        archiveClassifier.set("")
        archiveVersion.set(project.version.toString())
        duplicatesStrategy = DuplicatesStrategy.INCLUDE

        relocate("kotlin", "zorahm.sqdasr.plugin.libs.kotlin")
        relocate("io.github.jaredmdobson.concentus", "zorahm.sqdasr.plugin.libs.concentus")
        mergeServiceFiles()
    }

    build {
        dependsOn(shadowJar)
    }
}
