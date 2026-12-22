group = "app.morphe.patches.pdalife"
version = "1.1.0"

plugins {
    kotlin("jvm") version "1.9.0"
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly("io.github.morpheapp:morphe-patcher:2.0.0")
    compileOnly(kotlin("stdlib"))
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs = listOf("-Xopt-in=kotlin.RequiresOptIn")
    }
}

// Produce the .mpp bundle: a JAR containing the compiled patch classes.
// Morphe Manager loads patches from any JAR that contains Patch instances
// (public static fields or no-arg methods returning Patch).
tasks.register<Jar>("mpp") {
    archiveClassifier.set("")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(tasks.named("classes").get())
    manifest {
        attributes["Implementation-Version"] = version.toString()
        attributes["Implementation-Title"] = "PDALIFE Banner Remover"
    }
}

// Alias for compatibility with the Morphe template's buildAndroid task.
tasks.register("buildAndroid") {
    dependsOn(tasks.named("mpp"))
    doLast {
        val mpp = tasks.named<Jar>("mpp").get().archiveFile.get().asFile
        println("Built .mpp: $mpp (${mpp.length() / 1024} KB)")
    }
}

tasks {
    register<JavaExec>("generatePatchesList") {
        description = "Build patch list JSON for Morphe Manager remote sources"

        dependsOn(tasks.named("mpp"))

        classpath = sourceSets["main"].runtimeClasspath
        mainClass.set("util.PatchListGeneratorKt")
    }

    publish {
        dependsOn("generatePatchesList")
    }
}
