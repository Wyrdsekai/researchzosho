// Root build — ResearchZosho (研究蔵書). Java 21 floor, Gradle Kotlin DSL, two modules.
val jacksonVersion = "2.21.1"
// the root carries the version too: the Central bundle file is named from it
version = "0.8.11"

subprojects {
    apply(plugin = "java")

    group = "org.researchzosho"
    version = "0.8.11"

    // 21 is the FLOOR, stated as `options.release` rather than a toolchain pin: a Gradle toolchain is an
    // EXACT match, and a box holding only JDK 25 could not build at all under `languageVersion = 21`
    // (measured on macOS with current Temurin). This compiles with whatever JDK runs the build while
    // emitting Java 21 bytecode and checking against the Java 21 API.
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
        options.encoding = "UTF-8"
    }

    repositories {
        mavenCentral()
    }

    extra["jacksonVersion"] = jacksonVersion

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.12.2")
        "testImplementation"("org.junit.platform:junit-platform-launcher")   // ForkHome: each test JVM's home, set when its launcher opens
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        // Every test runs with a scratch home, so no test can read or write the developer's own config, site list or
        // library: FrontierFiltersTest wrote report.questions into the real ~/.codezaiku/config on every run from
        // 2026-09-09 until this line. A test that wants a home of its own still sets user.home itself.
        val scratchHome = layout.buildDirectory.dir("test-home").get().asFile
        doFirst { scratchHome.mkdirs() }
        systemProperty("user.home", scratchHome.absolutePath)
        // and the settings file for every user of the machine, /etc/researchzosho/config, is looked for in a folder of the scratch home
        // that nothing writes: it is read whenever the home's own settings file is not there, which is every test's until it sets
        // something, so on a machine where the program is installed for everyone each test read that machine's settings. A process a test
        // starts on this class path is given it with the other researchzosho.* properties. SuiteHomeTest pins it.
        systemProperty("researchzosho.etc", scratchHome.resolve("etc").absolutePath)
        // and nothing of the shell's own settings reaches a test. The program reads every RESEARCHZOSHO_ and CODEZAIKU_ variable (and their
        // _DEFAULT offers) before any settings file, so a library folder, a model address or a key exported for the developer's own use
        // was every test's too, and RESEARCHZOSHO_CONFIG named the settings file itself, which the tests read and write. They are taken out
        // of the test's environment here; each module's test task then sets the ones it pins. Let through: RESEARCHZOSHO_TEST_, which names
        // a test resource on purpose (a test database, the real likeness helper) and is no setting of the program. The two variables set
        // first stand for variables of the shell, one of each kind, and take the same way: SuiteHomeTest finds the first gone and the
        // second there.
        environment("RESEARCHZOSHO_FROM_THE_SHELL", "suite-sentinel")
        environment("RESEARCHZOSHO_TEST_FROM_THE_SHELL", "suite-sentinel")
        environment.keys.filter { fromTheShell(it) }.toList().forEach { environment.remove(it) }
        // and a program a test starts that is not Java (git, a shell, the aws command line, a Python) finds its home by HOME, not by
        // user.home: it is the scratch home too, so none of them reads the developer's ~/.gitconfig, ~/.aws or caches.
        environment("HOME", scratchHome.absolutePath)
    }
}

/** A variable of the shell that would reach a test as one of the program's settings: RESEARCHZOSHO_ or CODEZAIKU_, but not RESEARCHZOSHO_TEST_. */
fun fromTheShell(name: String): Boolean {
    val n = name.uppercase()
    return (n.startsWith("RESEARCHZOSHO_") || n.startsWith("CODEZAIKU_")) && !n.startsWith("RESEARCHZOSHO_TEST_")
}

// ── Publishing the client to Maven Central ─────────────────────────────────────────────────────────
//
// The same shape as hermod's: no third-party publishing plugin. The signed artifacts are staged into a
// local Maven-layout directory, zipped, and the zip is uploaded to the Central Publisher Portal
// (docs/RELEASING.md §7). Only the client is published; the librarian ships as the tarball.
//
//   ./gradlew centralBundle   ->  build/central/researchzosho-client-<version>.zip

val centralStaging = layout.buildDirectory.dir("central-staging")

subprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "centralStaging"
                    url = uri(rootProject.layout.buildDirectory.dir("central-staging"))
                }
            }
        }
    }
    // Publish from the PUBLIC tree, so the artifact is built from the source people can read. The export
    // drops scripts/export-public.sh, so its presence means "this is the private tree". Local publishing
    // (mavenLocal) stays allowed anywhere: it is how you rehearse.
    tasks.matching { it.name.startsWith("publish") && !it.name.contains("MavenLocal") }.configureEach {
        doFirst {
            if (rootProject.file("scripts/export-public.sh").exists()) {
                throw GradleException("Refusing to publish from the private tree. Run scripts/export-public.sh, then publish from ../researchzosho-oss.")
            }
        }
    }
}

tasks.register<Zip>("centralBundle") {
    group = "publishing"
    description = "Stage the signed client artifacts and zip them into a Central Portal bundle."
    dependsOn(subprojects.mapNotNull { it.tasks.findByName("publishAllPublicationsToCentralStagingRepository") })
    from(centralStaging)
    exclude("**/maven-metadata*")                                                        // not part of a release bundle
    exclude("**/*.asc.md5", "**/*.asc.sha1", "**/*.asc.sha256", "**/*.asc.sha512")      // the Portal rejects checksums of signatures
    archiveFileName = "researchzosho-client-${version}.zip"
    destinationDirectory = layout.buildDirectory.dir("central")
    doLast { logger.lifecycle("bundle: ${archiveFile.get().asFile}") }
}
