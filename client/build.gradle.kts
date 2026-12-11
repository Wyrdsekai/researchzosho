val jacksonVersion: String by extra

plugins {
    `java-library`
    `maven-publish`
    signing
}

// ResearchZosho's Java client — The Librarian's library protocol over HTTP. Transport and types only:
// Jackson for JSON, java.net.http for the wire, nothing of the library itself. A patron embeds this jar.
// Artifact: org.researchzosho:client, on Maven Central.
dependencies {
    api("com.fasterxml.jackson.core:jackson-databind:${jacksonVersion}")

    // tests start the real daemon in-process against a temporary library
    testImplementation(project(":librarian"))
}

java {
    // Maven Central requires both a sources jar and a javadoc jar
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<Javadoc>().configureEach {
    (options as StandardJavadocDocletOptions).addBooleanOption("Xdoclint:none", true)
    (options as StandardJavadocDocletOptions).addStringOption("Xmaxwarns", "1")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "client"
            from(components["java"])
            pom {
                name = "ResearchZosho client"
                description = "The Java client for ResearchZosho's library protocol: the Librarian's tools over HTTP, with bearer tokens. Transport and types; Jackson only."
                url = "https://github.com/Wyrdsekai/researchzosho"
                developers {
                    developer {
                        id = "wyrdsekai"
                        name = "Wyrdsekai"
                        url = "https://github.com/Wyrdsekai"
                    }
                }
                scm {
                    url = "https://github.com/Wyrdsekai/researchzosho"
                    connection = "scm:git:https://github.com/Wyrdsekai/researchzosho.git"
                    developerConnection = "scm:git:ssh://git@github.com/Wyrdsekai/researchzosho.git"
                }
                licenses {
                    license {
                        name = "Apache License, Version 2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                    }
                }
            }
        }
    }
}

// "Jackson only", checked: a published POM that quietly picked up a logger or the librarian itself would
// hand every patron the library's dependencies. Fail the build instead of finding out from a consumer.
tasks.register("checkJacksonOnly") {
    val runtime = configurations.named("runtimeClasspath")
    doLast {
        val strangers = runtime.get().resolvedConfiguration.resolvedArtifacts.map { it.moduleVersion.id }
            .filter { it.group != "com.fasterxml.jackson.core" }
        if (strangers.isNotEmpty()) throw GradleException("the client must depend on Jackson only, but resolved: $strangers")
    }
}
tasks.named("check") { dependsOn("checkJacksonOnly") }

// Every artifact signed, as Central requires. Never breaks a plain build: signing is required only when a
// publish task runs, and with no keyring properties it falls back to the gpg agent, which keeps the
// passphrase out of gradle.properties.
signing {
    val signingKeyId: String? = findProperty("signing.keyId") as String?
    val inMemoryKey: String? = findProperty("signingKey") as String?
    val inMemoryPass: String? = findProperty("signingPassword") as String?
    setRequired({ gradle.taskGraph.allTasks.any { it.name.startsWith("publish") } })
    if (inMemoryKey != null) useInMemoryPgpKeys(inMemoryKey, inMemoryPass)
    else if (signingKeyId == null) useGpgCmd()
    sign(publishing.publications["maven"])
}

// The suite's scratch home is emptied before every run by Gradle's own delete: a link in that folder is removed as a link and never gone
// through (followSymlinks is false), so a folder a test linked to from there, which may be the person's, keeps its files. Kotlin's
// File.deleteRecursively(), which stood here until 0.8.7, goes through a link to a folder and deletes what is behind it.
val emptyTestHome = tasks.register<Delete>("emptyTestHome") { delete(layout.buildDirectory.dir("test-home")) }

tasks.test {
    dependsOn(emptyTestHome)
    useJUnitPlatform()
    // a failed test's own message and where it was raised go into the log: the public CI keeps no report, and "at X.java:131" alone was a
    // failure nobody could read (0.8.1's first runs there)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
    }
    environment("RESEARCHZOSHO_EMBED", "off")
    environment("RESEARCHZOSHO_RERANK", "off")
    environment("RESEARCHZOSHO_CTX", "8192")
    // The suite runs against the daemon in-process, so like the librarian's it must never read or write the developer's own config, and
    // the model it would ask by default is whatever answers at the box's default address: on the Mac mini a slow 9B made a short
    // question's help check wait out its 30 seconds and the client give up with "unavailable" instead of "too short" (2026-10-11).
    // A scratch home and a drive at a closed port make every box the same as a CI runner.
    val testHome = layout.buildDirectory.dir("test-home").get().asFile
    // emptied at every run's start: a run stopped in the middle of a test never reaches its @AfterEach, and what that test had set in
    // its fork's home (a setting, a lock, a pid record) was found by the next run's fork of the same number (2026-11-26: the nights
    // left off by a stopped run turned AccountsCliTest red in the next whole run). ForkHomeTest pins that each fork starts empty.
    doFirst { testHome.mkdirs() }   // emptied before the run by emptyTestHome (above tasks.test)
    systemProperty("user.home", testHome.path)
    environment("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1")
    // and, as in the librarian's suite, no command of the machine is run and the machine's own LaBSE is a port where nothing listens: a
    // translation filed here asked docker for the LaBSE container of the machine the suite ran on (2026-11-23)
    systemProperty("researchzosho.commands", "off")
    systemProperty("researchzosho.labse.here", "http://127.0.0.1:3")
}
