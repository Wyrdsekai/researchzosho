val jacksonVersion: String by extra

plugins {
    `java-library`
    application
}

dependencies {
    implementation("org.slf4j:slf4j-api:2.0.17")
    implementation("ch.qos.logback:logback-classic:1.5.16")
    // Jackson — the library protocol's JSON, the drive's chat JSON, the ledger.
    implementation("com.fasterxml.jackson.core:jackson-databind:${jacksonVersion}")

    // Apache Lucene — the catalog index (BM25 + HNSW dense). 10.4.0 matches the on-disk codec of
    // existing libraries; changing it means a rebuild of every library out there.
    implementation("org.apache.lucene:lucene-core:10.4.0")
    implementation("org.apache.lucene:lucene-analysis-common:10.4.0")
    implementation("org.apache.lucene:lucene-queryparser:10.4.0")
    implementation("org.apache.lucene:lucene-queries:10.4.0")   // the intervals a section's window is asked with; it came only through the query parser before

    // Apache PDFBox — PDF → text for web_fetch, the raw tier and `researchzosho add`. Pure Java, so it
    // works on all three platforms without poppler on PATH. The other document formats (DOCX, PPTX, ODT,
    // EPUB) are zip+XML and need no library — see tools/DocText.
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    // The terminal chat's line editor: history with the arrow keys, Ctrl-R, notices above the prompt. The same version CodeZaiku ships.
    implementation("org.jline:jline:4.0.4")

    // Databases the owner gives read access to: PostgreSQL and MySQL/MariaDB ship in the box beside SQLite (about 2 MB together).
    // MariaDB's driver speaks to MySQL too and is LGPL; Oracle's MySQL driver is GPL. SQL Server, MongoDB and DuckDB are fetched on demand.
    implementation("org.postgresql:postgresql:42.7.13")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.10")

    // Calibre's metadata.db, read only (a Calibre library as a list of books)
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")

    // Daitch-Mokotoff sound codes, so a family check finds one surname in two spellings (Hale, Hail) (Apache Commons Codec, Apache-2.0, about 370 KB)
    implementation("commons-codec:commons-codec:1.20.0")

    // WebP pictures, read through ImageIO like JPEG and PNG (a picture collection met WebP among the web's pictures and could not open it).
    // TwelveMonkeys ImageIO, pure Java, BSD 3-Clause; the WebP reader and the TwelveMonkeys parts it needs, about 400 KB together.
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.12.0")

    // HTTP: java.net.http, no dependency. The daemon: com.sun.net.httpserver, no dependency.
}

tasks.test {
    useJUnitPlatform()
    // Two tiers (0.8.5). -Ptier=one, the public CI's command, leaves out the classes of gates-only-tests.txt: the tests that start a
    // real program, open a raw socket, sleep or measure real time, which a shared runner fails now and then for no fault of the
    // program. With no option every test runs: the maintainers' machines before each release, and every commit.
    if (providers.gradleProperty("tier").orNull == "one") {
        val gatesOnly = file("gates-only-tests.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        filter { gatesOnly.forEach { excludeTestsMatching(it) }; isFailOnNoMatchingTests = false }
    }
    // a failed test's own message and where it was raised go into the log: the public CI keeps no report, and "at X.java:131" alone was a
    // failure nobody could read (0.8.1's first runs there)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
    }

    // Some tests assert the docs agree with the code (the usage text, the contract's normative sections).
    inputs.files(fileTree(rootDir.resolve("docs")) { include("**/*.md") })
        .withPropertyName("docs")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // The suite must never read the developer's household config (a live embedder was reached once);
    // and resolving the drive's context window throws when no model answers, so pin it.
    environment("RESEARCHZOSHO_CTX", "8192")
    environment("RESEARCHZOSHO_EMBED", "off")
    environment("RESEARCHZOSHO_RERANK", "off")
    environment("RESEARCHZOSHO_ENRICH", "both")

    // and it must never WRITE it either: every test runs with a scratch user.home under the build folder
    // (the settings tests set and cleared keys in the developer's real config file until 0.6.0)
    val testHome = layout.buildDirectory.dir("test-home").get().asFile
    // emptied at every run's start: a run stopped in the middle of a test never reaches its @AfterEach, and what that test had set in
    // its fork's home (a setting, a lock, a pid record) was found by the next run's fork of the same number (2026-11-26: the nights
    // left off by a stopped run turned AccountsCliTest red in the next whole run). ForkHomeTest pins that each fork starts empty.
    doFirst { testHome.deleteRecursively(); testHome.mkdirs() }
    // and the libraries a stopped run left running are ended: a test that starts libraries in processes of their own (ChildLibraries) and is
    // stopped in its middle leaves them running, their parent gone, each holding its port and its folder (2026-11-26: three after three
    // stopped workers). Such a process is known by what it carries: this tree's test classes on its class path, which only a test JVM and
    // what it starts have, and no parent of its own (handed to init or to a user's systemd). A live run's children have their test JVM as
    // parent and are left alone, and so is anything of another tree.
    doFirst {
        val testClasses = layout.buildDirectory.dir("classes/java/test").get().asFile.path
        fun orphan(p: ProcessHandle): Boolean {
            val parent = p.parent().orElse(null) ?: return true
            if (parent.pid() == 1L) return true
            return parent.info().command().map { it.endsWith("/systemd") }.orElse(false)
        }
        ProcessHandle.allProcesses().filter { p -> p.pid() != ProcessHandle.current().pid() && p.info().commandLine().map { it.contains(testClasses) }.orElse(false) && orphan(p) }
            .forEach { p -> logger.lifecycle("Ending process ${p.pid()}, which a stopped test run of this tree left running."); p.destroy() }
    }
    // and a drive at a closed port is OFFERED to every test (a _DEFAULT is read only when nothing else is set, so a test's own
    // Config.set still wins): a test that sets no drive would otherwise ask whatever answers at the box's default address (nothing
    // on a CI runner; a 9B on the Mac mini, which read a fixture book for one test and would judge a short question for another,
    // 2026-10-11). An offer in the environment and not a line in the scratch home's config, because the tests swap user.home for
    // homes of their own and a line in one home is not seen from another; an offer and not RESEARCHZOSHO_DRIVE itself, because
    // the tests set their stub drives through the config file and an environment variable outranks every one of them; localhost
    // and not 127.0.0.1, because the fetcher refuses the drive's host as one of the library's own services and the fixtures are
    // served at 127.0.0.1. SuiteHomeTest pins it; HomeStaysPut fails a class that leaves user.home swapped.
    environment("RESEARCHZOSHO_DRIVE_DEFAULT", "http://localhost:2")
    // The web search is kept off the network the same way. With no search server set, the tool asks the SearXNG at this machine's
    // default address, and where none answers it falls back to asking Wikipedia: a test that set no search server of its own searched
    // the live web through the build machine's SearXNG, and on a CI runner through the fallback, where the page a test waited for came
    // after the test's limit (2026-11-10). So the default address is a closed port here (a property and not RESEARCHZOSHO_SEARXNG's
    // offer, which would count as a SearXNG of the library's own), and the fallback is offered as off; a test of either sets its own.
    // SuiteHomeTest pins both.
    systemProperty("researchzosho.searxng", "http://localhost:2")
    // and the look for a helpers server on the model's machine is off (Helpers.LOOK): a test that names its stand-in model server by a
    // machine's name would otherwise ask that machine's port 8217. A test of the look stands it in, or calls Helpers.lookNow itself.
    systemProperty("researchzosho.helpers.find", "off")
    // and the comic helper's search for a Python (ComicHelper.PYTHONS) finds a Python 3.13 it never runs: a suite on a box with no
    // Python 3.9 to 3.14 would otherwise refuse every comic's plan. ComicPythonTest stands the search in itself.
    systemProperty("researchzosho.comic.pythons", "off")
    // and openrouter.ai's price list is not read when a test adds an OpenRouter entry with no prices (PriceList.FETCH): a test of the
    // reading serves the list on the loopback and stands the fetch in.
    systemProperty("researchzosho.pricelist", "off")
    // and openrouter.ai's key address is not asked what is left on a key before a run (ProviderLeft.WAIT): the test of that line answers
    // with a stand-in of its own
    systemProperty("researchzosho.provider_left", "off")
    // and no command of the machine is run (Searx.runner: docker, nvidia-smi, an archive tool, a Python, pip), and this machine's own LaBSE
    // is a port where nothing listens: translation tests asked docker for the LaBSE container, started it, stopped it by the idle rule, and
    // scored their units with the LaBSE that answered on the machine's port, the machine owner's (2026-11-23). Properties and not settings,
    // so that every process a test starts on this class path is given them too (a library process, a node, a second service); in the test
    // process NoMachineTools sets the same before every test and fails a test that leaves another in place.
    systemProperty("researchzosho.commands", "off")
    systemProperty("researchzosho.labse.here", "http://127.0.0.1:3")
    environment("RESEARCHZOSHO_FALLBACK_SEARCH_DEFAULT", "off")
    // and the settings folder follows user.home, which each test sets: a developer's RESEARCHZOSHO_HOME never reaches the suite
    environment("RESEARCHZOSHO_HOME", "")
    // one JVM runs three hundred classes whose statics accumulate; Gradle's default 512 MB heap ran out on the 4800×3000 picture test once (2026-10-09)
    maxHeapSize = "2g"
    systemProperty("user.home", testHome.path)
    // classes in parallel JVMs, each with a home of its own under this one (ForkHome): -PtestForks=N or RZ_TEST_FORKS=N; by default half
    // the machine's processors, at least two and at most four (GitHub's four-core and three-core runners take 2, the Mac mini 4). lain's chain and gates say 3: its
    // cores are shared with the owner's work and the live library. One less than the processors (3 on four) left a four-core runner
    // with nothing to spare, and tests that count on a step taking under a quarter of a second failed there (0.8.1's public CI).
    maxParallelForks = ((findProperty("testForks") ?: System.getenv("RZ_TEST_FORKS"))?.toString()?.toIntOrNull()
        ?: Runtime.getRuntime().availableProcessors().let { if (it < 2) 1 else (it / 2).coerceIn(2, 4) })
    // The pages, the chat and the command line speak the language of the person; the suite speaks English whatever LANG the box has. ChromeTest switches it itself.
    systemProperty("researchzosho.lang", "en")
    // The GPU readers (Gpu) look at an empty kernel tree under the build folder, never this box's /sys and /dev: the build box has an
    // Intel iGPU beside its NVIDIA card, and a test faking "no card" went on to serve on it and reached the drive's default address
    // (2026-10-20). SuiteGpuTest pins it.
    val noSys = layout.buildDirectory.dir("tmp/no-sys").get().asFile
    doFirst { noSys.mkdirs() }
    systemProperty("researchzosho.sys", noSys.path)
    systemProperty("researchzosho.dev", noSys.path)
    // The PDF writer looks for fonts in an empty folder under the build folder, never this box's: a box with a Japanese font and one
    // without wrote different files, so a test of the file read the box. A test that needs a font names a folder of its own (ExportTest).
    val noFonts = layout.buildDirectory.dir("tmp/no-fonts").get().asFile
    doFirst { noFonts.mkdirs() }
    systemProperty("researchzosho.fonts", noFonts.path)
    // a pooled client connection outlives the test daemon's idle close (JDK HttpServer, 30 s): a request written on it is never answered,
    // and a test with no request timeout then hangs the whole suite (PagesTest, 2026-10-15, an hour under a loaded box). The pool drops
    // a connection idle for a second, so every request after a pause takes a fresh one.
    systemProperty("jdk.httpclient.keepalive.timeout", "1")
    // the test JVM starts as the program does (Main sets it first): Java 21's HTTP server otherwise holds each answer about 40 ms, and a test's
    // stand-in server made before the library's would fix the setting off for the whole JVM (HttpServers; HttpAnswersAtOnceTest asks a fresh process)
    systemProperty("sun.net.httpserver.nodelay", "true")

    // GenealogyBoundaryTest writes its baseline when run with -Dboundary.write=true (the list only shrinks; never edit it by hand)
    systemProperty("boundary.write", System.getProperty("boundary.write") ?: "false")

    // InstalledLauncherTest runs the start scripts an install ships
    dependsOn("startScripts", "zoshoScript")
    systemProperty("launchers.dirs", listOf("scripts", "scripts-zosho").joinToString(File.pathSeparator) { layout.buildDirectory.dir(it).get().asFile.path })
}

tasks.jar {
    manifest { attributes("Implementation-Title" to "ResearchZosho", "Implementation-Version" to project.version) }
}

application {
    mainClass.set("org.researchzosho.Main")
    applicationName = "researchzosho"
    applicationDefaultJvmArgs = listOf(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        // Lucene calls a restricted Linker method; without this the JVM prints four WARNING lines
        // before anything else, and a caller quoting stderr quotes those instead of the reason.
        "--enable-native-access=ALL-UNNAMED",
    )
}

/**
 * The start scripts an install ships read RESEARCHZOSHO_JAVA_OPTS (CODEZAIKU_JAVA_OPTS from before the split), as bin/researchzosho does:
 * the service puts its heap cap there. Gradle's own scripts read only JAVA_OPTS and <NAME>_OPTS, so the cap never reached an installed
 * program. It goes after the default options and before JAVA_OPTS, so the options a person sets still win.
 */
fun CreateStartScripts.readsTheServicesJavaOpts() = doLast {
    val task = this as CreateStartScripts
    fun edit(f: File, from: String, to: String) {
        val text = f.readText()
        check(text.split(from).size == 2) { "${f.name}: gradle's start script changed, and the place that passes the Java options was not found once: $from" }
        f.writeText(text.replace(from, to))
    }
    edit(task.unixScript, "\"\$DEFAULT_JVM_OPTS \$JAVA_OPTS ", "\"\$DEFAULT_JVM_OPTS \${RESEARCHZOSHO_JAVA_OPTS:-\$CODEZAIKU_JAVA_OPTS} \$JAVA_OPTS ")
    val bat = task.windowsScript
    val nl = if (bat.readText().contains("\r\n")) "\r\n" else "\n"
    edit(bat, "@rem Execute ", "@rem The Java options the service was installed with, as the source tree's launcher reads them$nl"
            + "set RESEARCHZOSHO_LAUNCH_OPTS=%RESEARCHZOSHO_JAVA_OPTS%$nl"
            + "if not defined RESEARCHZOSHO_LAUNCH_OPTS set RESEARCHZOSHO_LAUNCH_OPTS=%CODEZAIKU_JAVA_OPTS%$nl$nl@rem Execute ")
    edit(bat, "%DEFAULT_JVM_OPTS% %JAVA_OPTS% ", "%DEFAULT_JVM_OPTS% %RESEARCHZOSHO_LAUNCH_OPTS% %JAVA_OPTS% ")
}

tasks.named<CreateStartScripts>("startScripts") { readsTheServicesJavaOpts() }

// `zosho`, the short form, ships beside `researchzosho` in the distribution.
val zoshoScript = tasks.register<CreateStartScripts>("zoshoScript") {
    mainClass.set("org.researchzosho.Main")
    applicationName = "zosho"
    outputDir = layout.buildDirectory.dir("scripts-zosho").get().asFile
    classpath = tasks.named<CreateStartScripts>("startScripts").get().classpath
    defaultJvmOpts = application.applicationDefaultJvmArgs
    readsTheServicesJavaOpts()
}

/** README and LICENSE live under docs/public/ in the private tree and at the ROOT of the exported one. */
fun docFile(name: String): File =
    listOf(rootProject.file(name), rootProject.file("docs/public/$name")).firstOrNull { it.isFile }
        ?: error("neither $name nor docs/public/$name exists — the distribution would ship without it")

distributions {
    main {
        contents {
            from(docFile("README.md")) { into("") }
            from(docFile("LICENSE")) { into("") }
            from(zoshoScript) { into("bin"); filePermissions { unix("rwxr-xr-x") } }
        }
    }
}

// The runtime classpath, for the dev launcher (bin/researchzosho) which caches it.
tasks.register("printCp") {
    val cp = sourceSets["main"].runtimeClasspath
    doLast { println(cp.asPath) }
}

// A run from the source tree has no jar manifest; the version goes into a resource so the pages and --version can say it.
// The documentation is not put into the program: Help reads the tree's own, or fetches the release's from GitHub, so a docs change never needs a build.
tasks.processResources {
    // the comic helper's Python files are run from the source tree by their own tests, which leaves bytecode beside them: never shipped
    exclude("**/__pycache__/**")
    val v = project.version.toString()
    inputs.property("version", v)
    doLast { file("$destinationDir/org/researchzosho/version.txt").apply { parentFile.mkdirs(); writeText(v) } }
}
