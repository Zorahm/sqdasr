plugins {
    `java-library`
    kotlin("jvm")
}

val junitVersion = providers.gradleProperty("junit_version").get()

dependencies {
    api(kotlin("stdlib"))

    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks {
    // JDK URLClassPath fails to decode non-BMP surrogate characters (e.g. emoji in directory path)
    // on Windows when loading class directories in the forked JUnit worker. Stage test classes
    // into an ASCII temp folder only when the workspace path contains surrogate characters.
    val hasSurrogatePath = projectDir.absolutePath.any { Character.isSurrogate(it) }
    val stagedTestDir = file("${System.getProperty("java.io.tmpdir")}/sqdasr-common-test-cp")
    val stageTestClasspath by registering(Sync::class) {
        dependsOn(classes, testClasses)
        from(sourceSets.main.get().output)
        from(sourceSets.test.get().output)
        into(stagedTestDir)
    }

    test {
        useJUnitPlatform()
        if (hasSurrogatePath) {
            dependsOn(stageTestClasspath)
            testClassesDirs = files(stagedTestDir)
            classpath = files(stagedTestDir) + configurations.testRuntimeClasspath.get()
        }
    }
}
