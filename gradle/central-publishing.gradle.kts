/*
 * Maven Central bundle and pre-flight checks. See docs/PUBLISHING.md.
 *
 *   ./gradlew verifyCentralPublication   stage all six artifacts and check them against the Central
 *                                        requirements (unsigned unless -PcentralSigning=true)
 *   ./gradlew centralBundle              zip the checked repository for the Central Publisher API
 *
 * Both work without credentials. Nothing here talks to the network; uploading is done by
 * .github/workflows/publish.yml.
 */
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

val centralGroup = "io.github.codebywoochan"
val centralArtifacts = mapOf(
    "signalkit-core" to "jar",
    "signalkit-rules" to "jar",
    "signalkit-collector" to "aar",
    "signalkit-storage" to "aar",
    "signalkit" to "aar",
    "signalkit-testing" to "aar",
)
val centralRepository = layout.buildDirectory.dir("central/repository")
val requireSignatures = providers.gradleProperty("centralSigning").map { it.toBoolean() }.getOrElse(false)
val expectedVersion = providers.gradleProperty("centralExpectedVersion")

val cleanCentralRepository = tasks.register<Delete>("cleanCentralRepository") {
    group = "publishing"
    description = "Deletes the local Maven Central staging repository."
    delete(centralRepository)
}

subprojects {
    tasks.matching { it.name.endsWith("ToCentralBundleRepository") }.configureEach {
        mustRunAfter(cleanCentralRepository)
    }
}

val stageCentralRepository = tasks.register("stageCentralRepository") {
    group = "publishing"
    description = "Publishes the six SDK artifacts into build/central/repository."
    dependsOn(cleanCentralRepository)
    dependsOn(listOf("core", "rules", "collector", "storage", "signalkit", "testing").map { ":$it:publishAllPublicationsToCentralBundleRepository" })
}

val verifyCentralPublication = tasks.register("verifyCentralPublication") {
    group = "verification"
    description = "Checks the staged artifacts against the Maven Central requirements."
    dependsOn(stageCentralRepository)
    val repoDir = centralRepository.map { it.asFile }
    val version = project.version.toString()
    val signed = requireSignatures
    val expected = expectedVersion.orNull
    val report = layout.buildDirectory.file("central/verification.txt").map { it.asFile }
    doLast {
        val repo = repoDir.get()
        val errors = mutableListOf<String>()
        val notes = mutableListOf<String>()
        fun check(ok: Boolean, message: () -> String) { if (!ok) errors += message() }

        check(!version.endsWith("-SNAPSHOT")) { "version $version is a SNAPSHOT" }
        if (expected != null) check(expected == version) { "project version $version does not match the requested $expected" }

        val groupPath = centralGroup.replace('.', '/')
        val allFiles = repo.walkTopDown().filter { it.isFile }.toList()
        allFiles.map { it.relativeTo(repo).invariantSeparatorsPath }
            .filterNot { it.startsWith("$groupPath/") }
            .forEach { errors += "unexpected file outside $centralGroup: $it" }
        val found = repo.resolve(groupPath).listFiles()?.filter { it.isDirectory }?.map { it.name }?.toSet().orEmpty()
        check(found == centralArtifacts.keys) { "artifacts ${found.sorted()} != expected ${centralArtifacts.keys.sorted()}" }

        val checksumExt = listOf("md5", "sha1", "sha256", "sha512")
        val emailAllowed = Regex("""^git@github\.com$|@(users\.noreply\.github\.com|example\.(com|org)|apache\.org)$""")
        val email = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        val secretPatterns = listOf(
            Regex("""-----BEGIN PGP PRIVATE KEY BLOCK-----"""),
            Regex("""(?:^|[\s"'=:(])/Users/[A-Za-z]"""),
            Regex("""[A-Za-z]:\\Users\\"""),
            Regex("""(?:^|[\s"'=:(])/home/[A-Za-z]"""),
        )
        val forbiddenEntry = Regex("""(?i)(^|/)(test|tests|androidTest|samples|integrationtests)/|(Test|Tests)(\$[^/]*)?\.class$|org/junit/|org/robolectric/""")
        fun scanText(where: String, text: String) {
            secretPatterns.filter { it.containsMatchIn(text) }.forEach { errors += "$where contains a local path or key material (${it.pattern.take(20)}…)" }
            email.findAll(text).map { it.value }.filterNot { emailAllowed.containsMatchIn(it) }.toSet()
                .forEach { errors += "$where contains an e-mail address" }
        }
        fun zipNames(file: File): List<String> = ZipFile(file).use { z -> z.entries().toList().filter { !it.isDirectory }.map { it.name } }
        fun scanZip(where: String, file: File) = ZipFile(file).use { z ->
            z.entries().toList().filter { !it.isDirectory }.forEach { e ->
                when {
                    e.name.endsWith(".jar") -> {
                        val tmp = File.createTempFile("central-", ".jar")
                        try {
                            z.getInputStream(e).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                            zipNames(tmp).filter { forbiddenEntry.containsMatchIn(it) }.forEach { errors += "$where!/${e.name} contains $it" }
                            ZipFile(tmp).use { inner ->
                                inner.entries().toList().filter { !it.isDirectory && it.name.substringAfterLast('.') in listOf("xml", "properties", "txt", "MF", "kt", "json", "pro") }
                                    .forEach { ie -> scanText("$where!/${e.name}!/${ie.name}", inner.getInputStream(ie).readBytes().decodeToString()) }
                            }
                        } finally { tmp.delete() }
                    }
                    forbiddenEntry.containsMatchIn(e.name) -> errors += "$where contains ${e.name}"
                    e.name.substringAfterLast('.') in listOf("xml", "properties", "txt", "MF", "kt", "json", "pro", "html", "js") ->
                        scanText("$where!/${e.name}", z.getInputStream(e).readBytes().decodeToString())
                }
            }
        }
        fun digest(file: File, algorithm: String): String =
            MessageDigest.getInstance(algorithm).digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        val xml = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        fun Element.child(name: String): Element? = (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().firstOrNull { it.tagName == name }
        fun Element.children(name: String): List<Element> = (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == name }
        fun Element.text(path: String): String = path.split('/').fold<String, Element?>(this) { e, n -> e?.child(n) }?.textContent?.trim().orEmpty()

        var signatureCount = 0
        for ((artifact, packaging) in centralArtifacts) {
            val dir = repo.resolve("$groupPath/$artifact")
            val versions = dir.listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
            check(versions == listOf(version)) { "$artifact: versions $versions != [$version]" }
            val base = dir.resolve(version)
            val stem = "$artifact-$version"
            val primary = listOf("$stem.$packaging", "$stem-sources.jar", "$stem-javadoc.jar", "$stem.pom", "$stem.module")
            val present = base.listFiles()?.map { it.name }.orEmpty()
            primary.filterNot { it in present }.forEach { errors += "$artifact: missing $it" }
            val primaryPresent = present.filter { n -> checksumExt.none { n.endsWith(".$it") } && !n.endsWith(".asc") }
            (primaryPresent - primary.toSet()).forEach { errors += "$artifact: unexpected file $it (duplicate or extra publication?)" }

            for (name in primaryPresent) {
                val file = base.resolve(name)
                for ((ext, alg) in listOf("md5" to "MD5", "sha1" to "SHA-1")) {
                    val sum = base.resolve("$name.$ext")
                    check(sum.exists() && sum.readText().trim() == digest(file, alg)) { "$artifact: $name.$ext missing or wrong" }
                }
                val asc = base.resolve("$name.asc")
                if (asc.exists()) {
                    signatureCount++
                    check(asc.readText().startsWith("-----BEGIN PGP SIGNATURE-----")) { "$artifact: $name.asc is not an ASCII-armored signature" }
                } else if (signed) {
                    errors += "$artifact: $name.asc missing"
                }
            }

            val pomFile = base.resolve("$stem.pom")
            if (pomFile.exists()) {
                val text = pomFile.readText()
                scanText("$artifact POM", text)
                check("SNAPSHOT" !in text) { "$artifact POM refers to a SNAPSHOT" }
                val pom = xml.newDocumentBuilder().parse(pomFile).documentElement
                check(pom.text("groupId") == centralGroup && pom.text("artifactId") == artifact && pom.text("version") == version) { "$artifact POM coordinates" }
                check(pom.text("packaging").ifEmpty { "jar" } == packaging) { "$artifact POM packaging ${pom.text("packaging")} != $packaging" }
                for (field in listOf("name", "description", "url", "scm/url", "scm/connection", "scm/developerConnection")) {
                    check(pom.text(field).isNotEmpty()) { "$artifact POM lacks $field" }
                }
                val licenses = pom.child("licenses")?.children("license").orEmpty()
                check(licenses.any { it.text("name") == "The Apache License, Version 2.0" && it.text("url").isNotEmpty() }) { "$artifact POM lacks the Apache-2.0 license" }
                check(pom.child("developers")?.children("developer").orEmpty().any { it.text("name").isNotEmpty() }) { "$artifact POM lacks a developer" }
                for (dep in pom.child("dependencies")?.children("dependency").orEmpty()) {
                    val coords = "${dep.text("groupId")}:${dep.text("artifactId")}:${dep.text("version")}"
                    if (dep.text("groupId") == centralGroup) {
                        check(dep.text("version") == version) { "$artifact depends on $coords" }
                        check(dep.text("artifactId") != "signalkit-testing") { "$artifact depends on the testing artifact" }
                    }
                }
            }

            val moduleFile = base.resolve("$stem.module")
            if (moduleFile.exists()) {
                val text = moduleFile.readText()
                scanText("$artifact module", text)
                check("SNAPSHOT" !in text) { "$artifact module metadata refers to a SNAPSHOT" }
                @Suppress("UNCHECKED_CAST")
                val module = JsonSlurper().parseText(text) as Map<String, Any?>
                check(module["formatVersion"] == "1.1") { "$artifact module formatVersion ${module["formatVersion"]}" }
                @Suppress("UNCHECKED_CAST")
                val variants = module["variants"] as List<Map<String, Any?>>
                check(variants.isNotEmpty()) { "$artifact module has no variants" }
                if (packaging == "aar") {
                    check(variants.all { "release" in it["name"].toString().lowercase() }) { "$artifact publishes a non-release variant: ${variants.map { it["name"] }}" }
                }
                check(variants.any { v -> (v["attributes"] as? Map<*, *>)?.get("org.gradle.docstype") == "javadoc" }) { "$artifact module metadata has no javadoc variant" }
                for (v in variants) {
                    @Suppress("UNCHECKED_CAST")
                    for (d in (v["dependencies"] as? List<Map<String, Any?>>).orEmpty()) {
                        if (d["group"] == centralGroup) {
                            val requires = (d["version"] as? Map<*, *>)?.get("requires")
                            check(requires == version) { "$artifact module depends on ${d["module"]}:$requires" }
                        }
                    }
                }
            }

            val main = base.resolve("$stem.$packaging")
            if (main.exists()) {
                scanZip(main.name, main)
                if (packaging == "aar") {
                    val names = zipNames(main)
                    check("classes.jar" in names && "AndroidManifest.xml" in names) { "$artifact AAR lacks classes.jar or AndroidManifest.xml" }
                }
            }
            val sources = base.resolve("$stem-sources.jar")
            if (sources.exists()) {
                scanZip(sources.name, sources)
                check(zipNames(sources).any { it.endsWith(".kt") }) { "$artifact sources jar has no Kotlin sources" }
            }
            val javadoc = base.resolve("$stem-javadoc.jar")
            if (javadoc.exists()) {
                scanZip(javadoc.name, javadoc)
                val html = zipNames(javadoc).filter { it.endsWith(".html") }
                check("index.html" in html && html.size >= 10) { "$artifact javadoc jar looks empty (${html.size} html files)" }
            }
        }

        notes += if (signatureCount == 0) "signatures: none (unsigned staging; Maven Central requires signing)"
        else "signatures: $signatureCount .asc files, format checked only (not cryptographically verified here)"
        val summary = buildString {
            appendLine("Maven Central pre-flight for $centralGroup:$version")
            appendLine("artifacts: ${centralArtifacts.size}, files: ${allFiles.size}")
            notes.forEach { appendLine(it) }
            if (errors.isEmpty()) appendLine("result: OK") else errors.forEach { appendLine("ERROR $it") }
        }
        report.get().apply { parentFile.mkdirs(); writeText(summary) }
        logger.lifecycle(summary.trim())
        if (errors.isNotEmpty()) throw GradleException("Maven Central pre-flight failed with ${errors.size} error(s); see build/central/verification.txt")
    }
}

tasks.register<Zip>("centralBundle") {
    group = "publishing"
    description = "Zips the verified staging repository into a Central Publisher Portal bundle."
    dependsOn(verifyCentralPublication)
    from(centralRepository) { exclude("**/maven-metadata*") }
    destinationDirectory.set(layout.buildDirectory.dir("central"))
    archiveFileName.set("signalkit-${project.version}-bundle.zip")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
