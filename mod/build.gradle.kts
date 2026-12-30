plugins {
    id("fabric-loom")
    kotlin("jvm")
}

val modId = providers.gradleProperty("mod_id").get()
val minecraftVersion = providers.gradleProperty("minecraft_version").get()
val loaderVersion = providers.gradleProperty("loader_version").get()
val fabricApiVersion = providers.gradleProperty("fabric_api_version").get()
val fabricKotlinVersion = providers.gradleProperty("fabric_kotlin_version").get()
val concentusVersion = providers.gradleProperty("concentus_version").get()
val junitVersion = providers.gradleProperty("junit_version").get()

version = "${project.version}+mc$minecraftVersion"

base {
    archivesName.set("$modId-fabric")
}

repositories {
    maven("https://maven.fabricmc.net/")

    // Workaround for Java URI CESU-8 encoding of non-BMP surrogate characters (e.g. emoji in workspace path)
    // breaking Loom's local file:// Maven repository resolution on Windows.
    if (rootDir.absolutePath.any { Character.isSurrogate(it) }) {
        val loomCacheDir = rootDir.resolve(".gradle/loom-cache")
        val asciiLink = File(gradle.gradleUserHomeDir, "caches/sqdasr-loom-link")
        if (!asciiLink.exists()) {
            loomCacheDir.mkdirs()
            asciiLink.parentFile.mkdirs()
            runCatching {
                ProcessBuilder(
                    "powershell", "-NoProfile", "-Command",
                    "New-Item -ItemType Junction -Path '${asciiLink.absolutePath}' -Target '${loomCacheDir.absolutePath}' | Out-Null",
                ).start().waitFor()
            }
        }
        if (asciiLink.exists()) {
            maven {
                name = "SqdAsrAsciiLoomMinecraft"
                url = File(asciiLink, "minecraftMaven").toURI()
            }
            maven {
                name = "SqdAsrAsciiLoomRemapped"
                url = File(asciiLink, "remapped_mods").toURI()
            }
        }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    mappings(loom.officialMojangMappings())

    modImplementation("net.fabricmc:fabric-loader:$loaderVersion")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    modImplementation("net.fabricmc:fabric-language-kotlin:$fabricKotlinVersion")

    implementation(project(":common"))
    include(project(":common"))

    implementation("io.github.jaredmdobson:concentus:$concentusVersion")
    include("io.github.jaredmdobson:concentus:$concentusVersion")

    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks {
    processResources {
        val props = mapOf(
            "version" to project.version.toString(),
            "minecraft_version" to minecraftVersion,
            "loader_version" to loaderVersion,
            "fabric_kotlin_version" to fabricKotlinVersion,
        )
        inputs.properties(props)
        filteringCharset = "UTF-8"
        filesMatching("fabric.mod.json") {
            expand(props)
        }
    }

    val hasSurrogatePath = projectDir.absolutePath.any { Character.isSurrogate(it) }
    val stagedTestDir = file("${System.getProperty("java.io.tmpdir")}/sqdasr-mod-test-cp")
    val stagedTestLibsDir = file("${System.getProperty("java.io.tmpdir")}/sqdasr-mod-test-libs")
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
}
