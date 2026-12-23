group = "app.morphe.patches.pdalife"
version = project.findProperty("version") as? String ?: "1.1.1"

plugins {
    kotlin("jvm") version "2.1.0"
}

repositories {
    google()
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
    maven {
        name = "GitHubPackages"
        url = uri("https://maven.pkg.github.com/MorpheApp/registry")
        credentials {
            username = providers.gradleProperty("gpr.user").orNull?.takeIf { it.isNotBlank() }
                ?: System.getenv("GPR_USER")?.takeIf { it.isNotBlank() }
                ?: System.getenv("GITHUB_ACTOR")
            password = providers.gradleProperty("gpr.key").orNull?.takeIf { it.isNotBlank() }
                ?: System.getenv("GPR_KEY")?.takeIf { it.isNotBlank() }
                ?: System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    compileOnly("app.morphe:morphe-patcher:2.0.0")
    compileOnly("com.google.code.gson:gson:2.14.0")
    compileOnly(kotlin("stdlib"))
}

// Separate configuration so gson and morphe-patcher are available at runtime for the
// generatePatchesList task but never bundled into the .mpp.
val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")

dependencies {
    patchListGeneratorClasspath("app.morphe:morphe-patcher:2.0.0")
    patchListGeneratorClasspath("com.google.code.gson:gson:2.14.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs = listOf(
            "-Xopt-in=kotlin.RequiresOptIn",
            "-Xskip-metadata-version-check"
        )
    }
}

// Produce the .mpp bundle: a JAR containing the compiled patch classes.
// Morphe Manager loads patches from any JAR that contains Patch instances
// (public static fields or no-arg methods returning Patch).
tasks.register<Jar>("mpp") {
    archiveFileName.set("patches-${version}.mpp")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    dependsOn("compileKotlin")
    from(tasks.named("compileKotlin").get()) {
        include("**/*.class")
        include("META-INF/**")
    }
    manifest {
        attributes["Implementation-Version"] = version.toString()
        attributes["Implementation-Title"] = "PDALIFE Banner Remover"
    }
}

// Alias for compatibility with the Morphe template's buildAndroid task.
tasks.register("buildAndroid") {
    dependsOn("mpp")
    doLast {
        val mpp = project.tasks.named<Jar>("mpp").get().archiveFile.get().asFile
        println("Built .mpp: $mpp (${mpp.length() / 1024} KB)")
    }
}

tasks.register<JavaExec>("generatePatchesList") {
    description = "Build patch list JSON for Morphe Manager remote sources"

    dependsOn("mpp")

    classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
    mainClass.set("util.PatchListGeneratorKt")
}
