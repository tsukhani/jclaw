// Third-party notices (JCLAW-1593): writes THIRD-PARTY-NOTICES.md at the project root with the license of every
// jar the release bundle ships (lib/ and framework/lib/), every JavaScript package the web interface is built
// from, and every skill that came from another author. playBundle and playDist depend on it, so a zip always
// carries a copy that matches what it ships. It fails the build on any component with no recorded license and on any
// bundled component whose only licenses are GPL-family, a commercial one JClaw is not recorded as holding aside
// (JF-593). The same check for what an install puts in place outside the bundle, which must carry a recorded reason,
// has nothing to check until outsideBundleComponents() collects those components (JF-594).
// What a POM, a package or a skill cannot say is recorded by hand in gradle/third-party-licenses.json.

import groovy.json.JsonSlurper
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.w3c.dom.Element

data class Gav(val group: String, val artifact: String, val version: String)

data class Pom(val licenses: List<Pair<String?, String?>>, val parent: Gav?, val url: String?)

data class Component(
    val name: String,
    val versions: Set<String>,
    val source: String?,
    /** Alternatives, any one of which may be chosen, as a POM's `<licenses>` lists them; each is an SPDX id or expression, or a name as declared. */
    val licenses: List<String>,
    val copyrights: List<String>,
    val licenseText: String?,
    val noticeText: String?,
    val note: String?,
    /** Whether the component as shipped already carries [licenseText]: an unmodified jar or a skill folder does, a minified bundle does not. */
    val textShipped: Boolean,
    /** What its own POM or package.json declares, which the copyleft rule reads whatever third-party-licenses.json records instead. */
    val declared: List<String> = emptyList(),
)

/** A component an install puts in place outside the release bundle, such as a sidecar's Python package, an OS package of the Docker image or a binary downloaded on first use. */
data class OutsideComponent(
    val name: String,
    val version: String,
    /** As in [Component.licenses]. */
    val licenses: List<String>,
    val source: String?,
    /** What in JClaw puts it in place, such as "the diarization sidecar"; a reason's `usedBy` must equal it to cover it. */
    val usedBy: String,
)

/** Why JClaw puts copyleft-only components in place outside the bundle: a `copyleftOutsideBundle` entry of third-party-licenses.json. */
data class CopyleftReason(val key: String, val names: List<String>, val usedBy: String?, val reason: String)

val noticesOut = layout.projectDirectory.file("THIRD-PARTY-NOTICES.md").asFile
val overridesIn = layout.projectDirectory.file("gradle/third-party-licenses.json").asFile
val frontendDir = layout.projectDirectory.dir("frontend").asFile
val bundledPackagesFile = frontendDir.resolve("node_modules/.cache/jclaw/bundled-packages.json")
val skillsDir = layout.projectDirectory.dir("skills").asFile
val playHome = file("/opt/play1")

val licenseFileRx = Regex("(?i)^(LICEN[CS]E|COPYING)([._-][^/]*)?$")
val noticeFileRx = Regex("(?i)^NOTICE([._-][^/]*)?$")
// A text or Markdown file (or one with no extension) whose name says it holds a license or notice; source files are
// excluded, since code that handles licenses is named that way too.
val licenseNamedRx = Regex("(?i)(licen[cs]e|notice|copying)[^/]*$|^[^.]*(licen[cs]e|notice|copying)")
val ownLegalFiles = setOf("LICENSE", "TRADEMARK.md", "THIRD-PARTY-NOTICES.md")
val copyrightRx = Regex("(?im)^[ \\t*#/;-]*((?:copyright\\b|\\(c\\)|©).*)$")

/** A license name or URL as declared, mapped to its SPDX id where one is clear; otherwise kept as declared. */
fun spdx(name: String?, url: String?): String? {
    val n = (name ?: "").lowercase().replace(Regex("\\s+"), " ").trim()
    val u = (url ?: "").lowercase()
    fun has(vararg parts: String) = parts.all { n.contains(it) }
    val gnu = Regex("gnu\\.org/(?:licenses/(?:old-licenses/)?|copyleft/)(agpl|lgpl|lesser|gpl)").find(u)?.groupValues?.get(1)
    return when {
        n.isEmpty() && u.isEmpty() -> null
        (has("apache") && n.contains("2")) || u.contains("apache.org/licenses/license-2.0") -> "Apache-2.0"
        n == "mit" || has("mit license") || u.contains("opensource.org/licenses/mit") -> "MIT"
        has("bouncy castle") -> "MIT"
        // One name can offer CDDL or EPL beside it, as "CDDL + GPLv2 with classpath exception" does.
        has("classpath") && (has("gpl") || has("general public")) -> listOfNotNull(
            if (has("cddl")) (if (n.contains("1.1")) "CDDL-1.1" else "CDDL-1.0") else null,
            if (Regex("\\bepl\\b").containsMatchIn(n) || has("eclipse public")) (if (n.contains("1.0")) "EPL-1.0" else "EPL-2.0") else null,
            "GPL-2.0-with-classpath-exception",
        ).joinToString(" OR ")
        has("gpl2 w/ cpe") -> "GPL-2.0-with-classpath-exception"
        (has("eclipse public license") && n.contains("2.0")) || n == "epl 2.0" || u.contains("epl-2.0") -> "EPL-2.0"
        (has("eclipse public license") && n.contains("1.0")) || n == "epl 1.0" || u.contains("epl-v10") -> "EPL-1.0"
        has("eclipse distribution license") || u.contains("edl-v10") -> "BSD-3-Clause"
        has("lesser") || n.startsWith("lgpl") -> if (n.contains("3")) "LGPL-3.0" else "LGPL-2.1"
        has("cddl") || has("common development and distribution") -> if (n.contains("1.1")) "CDDL-1.1" else "CDDL-1.0"
        (has("mozilla public license") && n.contains("2.0")) || n == "mpl 2.0" || u.contains("mozilla.org/mpl/2.0") -> "MPL-2.0"
        (has("mozilla public license") && n.contains("1.1")) || n == "mpl 1.1" -> "MPL-1.1"
        has("freebsd") -> "BSD-2-Clause"
        has("bsd") && (n.contains("3") || has("new") || has("revised")) -> "BSD-3-Clause"
        has("bsd") && (n.contains("2") || has("simplified")) -> "BSD-2-Clause"
        // Declared without saying which BSD: kept as one name rather than guessed.
        n == "bsd" || n == "bsd license" || n == "the bsd license" -> "BSD"
        has("universal permissive") -> "UPL-1.0"
        has("public domain") -> "Public Domain"
        n == "cc0" || has("cc0") -> "CC0-1.0"
        // A name kept as declared would drop its GNU URL, which the copyleft rule needs; a versionless one serves 3.0.
        gnu != null -> (if (gnu == "lesser") "LGPL" else gnu.uppercase()) + "-" + (Regex("\\d\\.\\d").find(u.substringAfter("gnu.org/"))?.value ?: "3.0")
        else -> name?.trim()?.takeIf { it.isNotEmpty() } ?: url
    }
}

// spdx() keeps a plain GPL or AGPL name as declared, so the names count as well as the ids. The lookahead keeps
// LGPLLR, a different license, out.
val gplFamilyRx = Regex("\\b[al]?gpl(?=$|[^a-z]|v\\d)|(general|gnu) public licen[cs]e")

/** Whether one license, an SPDX id or a name as declared, is GPL-family: GPL, LGPL or AGPL, any version, with or without an exception (JF-519). */
fun isGplFamily(license: String) = gplFamilyRx.containsMatchIn(license.lowercase())

// SPDX gives a LicenseRef- id to any license it does not list, open or not, so one is read as commercial; npm's
// UNLICENSED grants no use at all, and noncommercial and source-available licenses none JClaw can ship under unpaid.
// A name spdx() keeps as declared counts as open unless it says otherwise.
val commercialRx = Regex(
    "licenseref-|\\b(commercial|proprietary|unlicensed)\\b|non-?commercial|\\bcc-by-nc\\b|\\bbusl\\b|business source|polyform|" +
        "\\bsspl\\b|server side public|\\belastic(-\\d| license)|source[- ]available|oracle technology network",
)

/**
 * Whether one license is commercial, proprietary, noncommercial or source-available, which beside a GPL-family license
 * lets a component in only where JClaw holds it (operator, 2026-12-04, JF-593). The copyleft rule does not judge a
 * component that offers no GPL-family license, so it lets in one whose only licenses are commercial.
 */
fun isCommercial(license: String) = commercialRx.containsMatchIn(license.lowercase())

/** Whether text is an SPDX expression: single-word ids alternating with AND, OR and WITH, parentheses aside. */
fun isSpdxExpression(text: String): Boolean {
    val tokens = Regex("[^\\s()]+").findAll(text).map { it.value }.toList()
    return tokens.size % 2 == 1 && tokens.withIndex().all { (i, t) -> (i % 2 == 1) == (t in setOf("AND", "OR", "WITH")) }
}

// "or later" widens a version, as SPDX's + does; it never offers a second license.
fun orLaterAsPlus(text: String) = text.trim().replace(Regex("(?i)\\s+or\\s+(any\\s+)?later(\\s+version)?\\b"), "+")

/** The licenses an expression names, each with its WITH exception; a name as declared is one license. */
fun leaves(expression: String): List<String> {
    val e = orLaterAsPlus(expression)
    if (!isSpdxExpression(e)) return listOf(e)
    return Regex("[^\\s()]+(\\s+WITH\\s+[^\\s()]+)?").findAll(e).map { it.value }.filter { it != "AND" && it != "OR" }.toList()
}

/** Whether a component offers a commercial or proprietary license, its [Component.licenses] being alternatives. */
fun offersCommercial(licenses: List<String>) = licenses.any { l -> leaves(l).any { isCommercial(it) && !isGplFamily(it) } }

/**
 * Whether every choice an SPDX expression allows takes a GPL-family license, or a commercial one JClaw does not hold:
 * all its alternatives (OR) do, or any of its parts (AND) does.
 */
fun everyChoiceRestricted(expression: String, holdsCommercial: Boolean): Boolean {
    fun restricted(license: String) = isGplFamily(license) || (!holdsCommercial && isCommercial(license))
    fun split(text: String, operator: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (token in Regex("[()]|[^\\s()]+").findAll(text)) when (token.value) {
            "(" -> depth++
            ")" -> depth--
            operator -> if (depth == 0) { out += text.substring(start, token.range.first); start = token.range.last + 1 }
        }
        return out + text.substring(start)
    }
    val e = orLaterAsPlus(expression)
    // A name as declared, such as "GPL V2 OR V3", is read whole: only SPDX ids joined by operators split.
    if (!isSpdxExpression(e)) return restricted(e)
    // SPDX binds AND tighter than OR, so OR splits first.
    split(e, "OR").takeIf { it.size > 1 }?.let { alternatives -> return alternatives.all { everyChoiceRestricted(it, holdsCommercial) } }
    split(e, "AND").takeIf { it.size > 1 }?.let { parts -> return parts.any { everyChoiceRestricted(it, holdsCommercial) } }
    if (e.startsWith("(") && e.endsWith(")")) return everyChoiceRestricted(e.substring(1, e.length - 1), holdsCommercial)
    return restricted(e)
}

/**
 * Whether a component offers only GPL-family licenses, its [Component.licenses] being alternatives, a commercial one
 * counting only where JClaw holds it; one with none is the no-recorded-license rule's, and one with no GPL-family
 * license is not copyleft, whatever else it needs.
 */
fun copyleftOnly(licenses: List<String>, holdsCommercial: Boolean = false) =
    licenses.any { isGplFamily(it) } && licenses.all { everyChoiceRestricted(it, holdsCommercial) }

/** The licenses whose texts a component needs: every part of a plain AND expression applies, so each one's text is given. */
fun licenseTexts(license: String) = if ('(' in license || " OR " in license) listOf(license) else license.split(" AND ").map { it.trim() }

fun child(el: Element, tag: String): Element? {
    var node = el.firstChild
    while (node != null) {
        if (node is Element && (node.localName ?: node.tagName) == tag) return node
        node = node.nextSibling
    }
    return null
}

fun children(el: Element, tag: String): List<Element> {
    val out = mutableListOf<Element>()
    var node = el.firstChild
    while (node != null) {
        if (node is Element && (node.localName ?: node.tagName) == tag) out += node
        node = node.nextSibling
    }
    return out
}

fun textOf(el: Element?, tag: String): String? =
    el?.let { child(it, tag) }?.textContent?.trim()?.takeIf { it.isNotEmpty() && !it.contains("\${") }

fun readPom(file: File): Pom {
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }
    val root = factory.newDocumentBuilder().parse(file).documentElement
    val licenses = child(root, "licenses")?.let { children(it, "license") }.orEmpty().map { textOf(it, "name") to textOf(it, "url") }
    val parent = child(root, "parent")?.let { p ->
        val g = textOf(p, "groupId"); val a = textOf(p, "artifactId"); val v = textOf(p, "version")
        if (g != null && a != null && v != null) Gav(g, a, v) else null
    }
    return Pom(licenses, parent, textOf(root, "url") ?: child(root, "scm")?.let { textOf(it, "url") })
}

val pomCache = mutableMapOf<Gav, Pom?>()

fun resolvePoms(ids: Collection<Gav>) {
    val wanted = ids.filter { it !in pomCache }.distinct()
    if (wanted.isEmpty()) return
    val query = dependencies.createArtifactResolutionQuery()
    wanted.forEach { query.forModule(it.group, it.artifact, it.version) }
    val found = mutableMapOf<Gav, Pom>()
    query.withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java).execute().resolvedComponents.forEach { c ->
        val id = c.id as? ModuleComponentIdentifier ?: return@forEach
        val pom = c.getArtifacts(MavenPomArtifact::class.java).filterIsInstance<ResolvedArtifactResult>().firstOrNull() ?: return@forEach
        found[Gav(id.group, id.module, id.version)] = readPom(pom.file)
    }
    wanted.forEach { pomCache[it] = found[it] }
}

/** The licenses a module's POM declares, inherited from its parents when it declares none, and its project URL. */
fun pomLicenses(gav: Gav, depth: Int = 0): Pair<List<String>, String?> {
    resolvePoms(listOf(gav))
    val pom = pomCache[gav] ?: return emptyList<String>() to null
    val own = pom.licenses.mapNotNull { (n, u) -> spdx(n, u) }.distinct()
    if (own.isNotEmpty() || pom.parent == null || depth > 8) return own to pom.url
    val (inherited, parentUrl) = pomLicenses(pom.parent, depth + 1)
    return inherited to (pom.url ?: parentUrl)
}

fun copyrightLines(vararg texts: String?): List<String> =
    texts.filterNotNull().flatMap { t ->
        copyrightRx.findAll(t).map { it.groupValues[1].trim().trimEnd('*', '/', ' ') }.filter { line ->
            val l = line.lowercase()
            (Regex("\\d{4}").containsMatchIn(line) || l.contains("(c)") || line.contains("©")) &&
                listOf("[yyyy]", "<year>", "copyright notice", "copyright owner]", "{yyyy}").none { l.contains(it) }
        }.toList()
    }.distinct().take(12)

fun jarTexts(jar: File, licenseEntry: String? = null): Pair<String?, String?> = ZipFile(jar).use { zip ->
    val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
    fun read(name: String?) = name?.let { zip.getInputStream(zip.getEntry(it)).bufferedReader().readText() }
    fun pick(rx: Regex) = names.filter { it.startsWith("META-INF/") && rx.matches(it.substringAfterLast('/')) && it.count { c -> c == '/' } <= 2 }
        .minWithOrNull(compareBy({ it.count { c -> c == '/' } }, { it.length }))
    read(licenseEntry ?: pick(licenseFileRx)) to read(pick(noticeFileRx))
}

fun dirTexts(dir: File): Pair<String?, String?> {
    val files = dir.listFiles().orEmpty().filter { it.isFile }
    fun pick(rx: Regex) = files.filter { rx.matches(it.name) }.minByOrNull { it.name.length }?.readText()
    return pick(licenseFileRx) to pick(noticeFileRx)
}

fun glob(pattern: String) = Regex(pattern.split("*").joinToString(".*") { Regex.escape(it) })

@Suppress("UNCHECKED_CAST")
fun section(map: Map<String, Any?>, key: String) = (map[key] as? Map<String, Any?>).orEmpty()

@Suppress("UNCHECKED_CAST")
fun strings(value: Any?): List<String> = (value as? List<Any?>).orEmpty().mapNotNull { it?.toString() }

/** A record's "license": one SPDX id or expression, or a list of alternatives, as a POM's `<licenses>` means one; parts under several licenses are joined with AND. */
fun licensesOf(value: Any?): List<String> = if (value is List<*>) strings(value) else listOf(value.toString())

/** The licenses a package.json declares, as alternatives: its `license`, or each type in npm's legacy `licenses` list; UNLICENSED and SEE LICENSE IN name none. */
fun npmLicenses(pkg: Map<String, Any?>): List<String> = when (val l = pkg["license"]) {
    is String -> listOf(l)
    is Map<*, *> -> listOfNotNull(l["type"]?.toString())
    else -> (pkg["licenses"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.get("type")?.toString() }.orEmpty()
}.filterNot { it.isBlank() || it.equals("unlicensed", true) || it.startsWith("SEE LICENSE", true) }

fun pnpmLicenses(): Map<String, List<Map<String, Any?>>> {
    val cmd = listOf("pnpm", "licenses", "list", "--json")
    val process = ProcessBuilder(cmd).directory(frontendDir).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val out = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "`${cmd.joinToString(" ")}` failed in frontend/; run pnpm install there first" }
    @Suppress("UNCHECKED_CAST")
    return JsonSlurper().parseText(out) as Map<String, List<Map<String, Any?>>>
}

fun writeNotices(libJars: Set<File>, frameworkJars: Set<File>) {
    @Suppress("UNCHECKED_CAST")
    val overrides = JsonSlurper().parse(overridesIn) as Map<String, Any?>
    val jarOverrides = section(overrides, "jars")
    val moduleOverrides = section(overrides, "modules")
    val jsOverrides = section(overrides, "js")
    val jsAlsoShipped = section(overrides, "jsAlsoShipped")
    val skillOverrides = section(overrides, "skills")
    val fileOverrides = section(overrides, "files")
    val ownAuthors = strings(overrides["ownSkillAuthors"]).toSet()
    val reasons = copyleftReasons(section(overrides, "copyleftOutsideBundle"))
    val held = heldCommercial(section(overrides, "commercialLicensesHeld"))
    val used = mutableSetOf<String>()
    val unrecorded = mutableListOf<String>()
    val shipped = mutableListOf<Pair<String, Component>>()

    // ── Java: the jars playBundle ships, named by the module Gradle resolved or the fork's coordinates file ──
    val coordsByPath = configurations.getByName("runtimeClasspath").incoming.artifacts.artifacts.mapNotNull { a ->
        (a.id.componentIdentifier as? ModuleComponentIdentifier)?.let { a.file.canonicalPath to Gav(it.group, it.module, it.version) }
    }.toMap()
    val frameworkCoords = playHome.resolve("framework/lib-coordinates.properties").readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") && it.contains('=') }
        .associate { line ->
            val (jar, coords) = line.split('=', limit = 2)
            jar to coords.split(':').takeIf { it.size >= 3 }?.let { Gav(it[0], it[1], it[2]) }
        }
    // playClasspath also carries all of framework/lib, unfiltered; the bundle ships only frameworkLib's share of it.
    val frameworkLibDir = playHome.resolve("framework/lib").canonicalPath + File.separator
    val jars = (libJars.filterNot { it.canonicalPath.startsWith(frameworkLibDir) } + frameworkJars)
        .filter { it.isFile && it.name.endsWith(".jar") }.distinctBy { it.canonicalPath }
    val frameworkPaths = frameworkJars.map { it.canonicalPath }.toSet()
    resolvePoms(jars.mapNotNull { coordsByPath[it.canonicalPath] ?: frameworkCoords[it.name] })

    val java = mutableMapOf<String, Component>()
    fun addJava(c: Component) {
        shipped += "Java library" to c
        val prior = java[c.name]
        java[c.name] = if (prior == null) c else prior.copy(
            versions = prior.versions + c.versions,
            copyrights = (prior.copyrights + c.copyrights).distinct(),
            licenseText = prior.licenseText ?: c.licenseText,
            noticeText = prior.noticeText ?: c.noticeText,
            textShipped = prior.textShipped || c.textShipped,
        )
    }
    for (jar in jars) {
        val gav = coordsByPath[jar.canonicalPath] ?: if (jar.canonicalPath in frameworkPaths) frameworkCoords[jar.name] else null
        val override = jarOverrides.entries.firstOrNull { glob(it.key).matches(jar.name) }
        if (override != null) {
            used += "jars.${override.key}"
            @Suppress("UNCHECKED_CAST") val o = override.value as Map<String, Any?>
            val (ownLicense, ownNotice) = jarTexts(jar, o["licenseEntry"]?.toString())
            val licenseText = o["licenseFile"]?.let { playHome.resolve(it.toString()).readText() } ?: ownLicense
            val noticeText = o["noticeFile"]?.let { playHome.resolve(it.toString()).readText() } ?: ownNotice
            addJava(Component(
                o["name"].toString(), setOf(jar.nameWithoutExtension.substringAfterLast('-').takeIf { it.any(Char::isDigit) } ?: "-"),
                o["source"]?.toString(), licensesOf(o["license"]),
                (strings(o["copyright"]) + copyrightLines(licenseText, noticeText)).distinct(), licenseText, noticeText, o["note"]?.toString(),
                textShipped = ownLicense != null && o["licenseFile"] == null,
                declared = gav?.let { pomLicenses(it).first }.orEmpty(),
            ))
            continue
        }
        if (gav == null) {
            unrecorded += "jar ${jar.name}: no Maven coordinates; record it under \"jars\""
            continue
        }
        var (licenses, url) = pomLicenses(gav)
        val declared = licenses
        val key = "${gav.group}:${gav.artifact}"
        var note: String? = null
        if (licenses.isEmpty()) {
            @Suppress("UNCHECKED_CAST") val o = moduleOverrides[key] as? Map<String, Any?>
            if (o == null) {
                unrecorded += "jar ${jar.name} ($key:${gav.version}): its POM and parents declare no license; record it under \"modules\""
                continue
            }
            used += "modules.$key"
            licenses = licensesOf(o["license"])
            url = o["source"]?.toString() ?: url
            note = o["note"]?.toString()
        }
        val (licenseText, noticeText) = jarTexts(jar)
        addJava(Component(key, setOf(gav.version), url ?: "https://central.sonatype.com/artifact/${gav.group}/${gav.artifact}",
            licenses, copyrightLines(licenseText, noticeText), licenseText, noticeText, note, textShipped = licenseText != null, declared = declared))
    }

    // ── JavaScript: the packages the client build bundled (frontend/tools/bundled-packages.ts records them) ──
    check(bundledPackagesFile.isFile) {
        "${bundledPackagesFile.relativeTo(projectDir)} is missing: build the web interface first (./gradlew playFrontendSpa)"
    }
    @Suppress("UNCHECKED_CAST") val bundled = JsonSlurper().parse(bundledPackagesFile) as Map<String, Any?>
    val js = mutableMapOf<String, Component>()
    fun addJs(dir: File, note: String?) {
        @Suppress("UNCHECKED_CAST") val pkg = JsonSlurper().parse(dir.resolve("package.json")) as Map<String, Any?>
        val name = pkg["name"].toString()
        val (licenseText, noticeText) = dirTexts(dir)
        @Suppress("UNCHECKED_CAST") val o = jsOverrides[name] as? Map<String, Any?>
        val ownLicenses = npmLicenses(pkg)
        val licenses = when {
            o != null -> { used += "js.$name"; licensesOf(o["license"]) }
            ownLicenses.isEmpty() -> {
                unrecorded += "JavaScript package $name (${dir.path}): no license in its package.json; record it under \"js\""; return
            }
            else -> ownLicenses
        }
        val repo = (pkg["repository"] as? Map<*, *>)?.get("url")?.toString() ?: pkg["repository"] as? String
        val source = pkg["homepage"]?.toString() ?: repo?.removePrefix("git+")?.removeSuffix(".git") ?: "https://www.npmjs.com/package/$name"
        val version = pkg["version"].toString()
        val c = Component(name, setOf(version), source, licenses, copyrightLines(licenseText, noticeText), licenseText, noticeText, note,
            textShipped = false, declared = ownLicenses)
        shipped += "JavaScript package" to c
        val prior = js[name]
        js[name] = prior?.copy(versions = prior.versions + version) ?: c
    }
    strings(bundled["roots"]).map(::File).forEach { addJs(it, null) }
    val byName = strings(bundled["helpers"]).associateWith { "Injected into the bundle by the build as a helper module." } +
        jsAlsoShipped.mapValues { it.value?.toString() }
    if (byName.isNotEmpty()) {
        val installed = pnpmLicenses().values.flatten().groupBy { it["name"].toString() }
        byName.forEach { (name, note) ->
            val dirs = installed[name].orEmpty().flatMap { strings(it["paths"]) }.map(::File).filter { it.isDirectory }
            if (dirs.isEmpty()) unrecorded += "JavaScript package $name: the build ships it, but pnpm lists no installed copy"
            if (name in jsAlsoShipped.keys) used += "jsAlsoShipped.$name"
            dirs.forEach { addJs(it, note) }
        }
    }

    // ── Skills: every skill whose author is not Abundent's, or that is recorded as another's work ──
    val skills = mutableListOf<Component>()
    for (dir in skillsDir.listFiles().orEmpty().filter { it.resolve("SKILL.md").isFile }.sortedBy { it.name }) {
        val frontmatter = Regex("(?s)^---\\n(.*?)\\n---").find(dir.resolve("SKILL.md").readText())?.groupValues?.get(1).orEmpty()
        val author = Regex("(?m)^\\s*author:\\s*[\"']?(.*?)[\"']?\\s*$").find(frontmatter)?.groupValues?.get(1)
        @Suppress("UNCHECKED_CAST") val o = skillOverrides[dir.name] as? Map<String, Any?>
        if (o == null) {
            if (author != null && author !in ownAuthors) unrecorded += "skill ${dir.name} (author: $author): record its license under \"skills\""
            continue
        }
        used += "skills.${dir.name}"
        val (licenseText, noticeText) = dirTexts(dir)
        skills += Component(dir.name, setOf("-"), o["source"]?.toString(), licensesOf(o["license"]),
            (strings(o["copyright"]) + copyrightLines(licenseText, noticeText)).distinct(), licenseText, noticeText, o["note"]?.toString(),
            textShipped = licenseText != null)
    }
    shipped += skills.map { "skill" to it }

    // ── Other files: third-party code or documents the repo carries outside a jar, a package or a skill ──
    val files = mutableListOf<Component>()
    fileOverrides.forEach { (path, value) ->
        @Suppress("UNCHECKED_CAST") val o = value as Map<String, Any?>
        val file = projectDir.resolve(path)
        if (!file.isFile) return@forEach
        used += "files.$path"
        val licenseFile = o["licenseFile"]?.let { projectDir.resolve(it.toString()) }
        val (jarLicense, jarNotice) = if (file.name.endsWith(".jar")) jarTexts(file) else (null to null)
        val licenseText = licenseFile?.takeIf { it.isFile }?.readText() ?: jarLicense
        files += Component(o["name"].toString(), setOf("-"), o["source"]?.toString(), licensesOf(o["license"]),
            (strings(o["copyright"]) + copyrightLines(licenseText, jarNotice)).distinct(), licenseText, jarNotice, o["note"]?.toString(),
            textShipped = licenseText != null)
    }
    shipped += files.map { "file" to it }

    // Any other license file the zip would carry means third-party content nothing above records.
    val distignored = projectDir.resolve(".distignore").takeIf { it.isFile }?.readLines().orEmpty()
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    val recordedLicenseFiles = fileOverrides.values.mapNotNull { (it as? Map<*, *>)?.get("licenseFile")?.toString() }.toSet()
    val recordedSkillDirs = skills.map { "skills/${it.name}/" }
    val tracked = ProcessBuilder("git", "ls-files", "--cached", "--others", "--exclude-standard").directory(projectDir)
        .redirectError(ProcessBuilder.Redirect.INHERIT).start().let { p -> p.inputStream.bufferedReader().readLines().also { p.waitFor() } }
    tracked.filter { path ->
        val base = path.substringAfterLast('/')
        val textLike = !base.contains('.') || base.substringAfterLast('.').lowercase() in setOf("md", "txt", "rst", "html")
        // The index can list a file deleted on disk; the zip, like this check, takes only files that exist.
        licenseNamedRx.containsMatchIn(base) && textLike && projectDir.resolve(path).isFile && path !in ownLegalFiles && path !in recordedLicenseFiles &&
            distignored.none { path.startsWith(it) } && recordedSkillDirs.none { path.startsWith(it) }
    }.forEach { unrecorded += "file $it: a license file of third-party content; record that content under \"files\"" }

    // A bundle for no -PtargetArch drops each platform's native jar (build.gradle.kts, JF-188), so a record marked
    // targetOnly, and a held license for its jar, can be stale only in a bundle built for one target, the Docker
    // image's, which ships that jar.
    val forOneTarget = (findProperty("targetArch") as String?)?.isNotBlank() == true
    val targetOnlyRecords = jarOverrides.filterValues { (it as? Map<*, *>)?.get("targetOnly") == true }
    val targetOnly = targetOnlyRecords.keys.map { "jars.$it" }.toSet()
    val targetOnlyNames = if (forOneTarget) emptySet() else targetOnlyRecords.values.mapNotNull { (it as? Map<*, *>)?.get("name")?.toString() }.toSet()
    val outsideComponents = outsideBundleComponents()
    val (outside, unreasoned, unlicensed) = copyleftOutside(outsideComponents, reasons, held)
    unrecorded += unlicensed
    used += outside.map { "copyleftOutsideBundle.${it.second.key}" }
    val stale = (jarOverrides.keys.map { "jars.$it" } + moduleOverrides.keys.map { "modules.$it" } + jsOverrides.keys.map { "js.$it" } +
        jsAlsoShipped.keys.map { "jsAlsoShipped.$it" } + skillOverrides.keys.map { "skills.$it" } + fileOverrides.keys.map { "files.$it" } +
        reasons.map { "copyleftOutsideBundle.${it.key}" })
        .filter { it !in used && (forOneTarget || it !in targetOnly) } + staleHeld(held, shipped, outsideComponents, targetOnlyNames)
    noticesFailure(unrecorded, bundledCopyleft(shipped, held), unreasoned, stale)?.let { throw GradleException(it) }
    noticesOut.writeText(render(java.values.sortedBy { it.name.lowercase() }, js.values.sortedBy { it.name.lowercase() }, skills, files, outside))
    logger.lifecycle("Wrote ${noticesOut.name}: ${java.size} Java libraries, ${js.size} JavaScript packages, ${skills.size} skills, ${files.size} other files, " +
        "${outside.distinctBy { it.first.name }.size} copyleft-only components outside the bundle")
}

/** Every component an install puts in place outside the release bundle; the notices list the copyleft-only ones, each with its recorded reason. Collects none yet: JF-594 adds them. */
fun outsideBundleComponents(): List<OutsideComponent> = emptyList()

@Suppress("UNCHECKED_CAST")
fun copyleftReasons(records: Map<String, Any?>): List<CopyleftReason> = records.map { (key, value) ->
    val o = value as? Map<String, Any?> ?: emptyMap()
    val names = strings(o["names"])
    val reason = o["reason"]?.toString()
    if (names.isEmpty() || reason.isNullOrBlank()) throw GradleException("gradle/third-party-licenses.json: copyleftOutsideBundle.$key needs \"names\" and a \"reason\"")
    CopyleftReason(key, names, o["usedBy"]?.toString(), reason)
}

/** The components JClaw holds a commercial license for: `commercialLicensesHeld` maps each name, as the notices list it, to the evidence. */
fun heldCommercial(records: Map<String, Any?>): Set<String> = records.onEach { (name, evidence) ->
    if (evidence !is String || evidence.isBlank()) throw GradleException("gradle/third-party-licenses.json: commercialLicensesHeld.$name needs the evidence that JClaw holds its commercial license")
}.keys

/** Each held-license record no component uses, since none by that name offers a commercial license; [unchecked] names those this build cannot judge. */
fun staleHeld(held: Set<String>, shipped: List<Pair<String, Component>>, outside: List<OutsideComponent>, unchecked: Set<String> = emptySet()): List<String> {
    val offering = shipped.map { it.second }.filter { offersCommercial(it.declared) || offersCommercial(it.licenses) }.map { it.name } +
        outside.filter { offersCommercial(it.licenses) }.map { it.name }
    return held.filter { it !in offering && it !in unchecked }.map { "commercialLicensesHeld.$it" }
}

/** Each shipped component, labelled with its kind, whose only licenses are GPL-family by what it declares or by what is recorded for it. */
fun bundledCopyleft(shipped: List<Pair<String, Component>>, held: Set<String>): List<String> = shipped.mapNotNull { (kind, c) ->
    val holds = c.name in held
    listOf(c.declared, c.licenses).firstOrNull { copyleftOnly(it, holds) }?.let {
        "$kind ${c.name} ${c.versions.sorted().joinToString(", ")}: ${it.joinToString(" / ")}" +
            if (!holds && offersCommercial(it)) "; its commercial license counts once \"commercialLicensesHeld\" records that JClaw holds it" else ""
    }
}.distinct()

/**
 * The copyleft-only components outside the bundle, each with every recorded reason that covers it; each such component
 * no reason covers; and each component with no license, which no reason excuses, since it may be GPL-family.
 */
fun copyleftOutside(components: List<OutsideComponent>, reasons: List<CopyleftReason>, held: Set<String>): Triple<List<Pair<OutsideComponent, CopyleftReason>>, List<String>, List<String>> {
    val listed = mutableListOf<Pair<OutsideComponent, CopyleftReason>>()
    val unreasoned = mutableListOf<String>()
    for (c in components.filter { copyleftOnly(it.licenses, it.name in held) }) {
        val covering = reasons.filter { r -> (r.usedBy == null || r.usedBy == c.usedBy) && r.names.any { glob(it).matches(c.name) } }
        if (covering.isEmpty()) unreasoned += "${c.name} ${c.version} (${c.licenses.joinToString(" / ")}), used by ${c.usedBy}" else listed += covering.map { c to it }
    }
    val unlicensed = components.filter { it.licenses.isEmpty() }.map { "component ${it.name} ${it.version}, used by ${it.usedBy}, outside the bundle: no license found" }
    return Triple(listed, unreasoned.distinct(), unlicensed.distinct())
}

/** What thirdPartyNotices fails with, or null when nothing fails it. */
fun noticesFailure(unrecorded: List<String>, copyleft: List<String>, unreasoned: List<String>, stale: List<String>): String? =
    if (unrecorded.isEmpty() && copyleft.isEmpty() && unreasoned.isEmpty() && stale.isEmpty()) null else buildString {
        if (unrecorded.isNotEmpty()) appendLine("${unrecorded.size} component(s) have no recorded license:").also { unrecorded.forEach { appendLine("  - $it") } }
        if (copyleft.isNotEmpty()) {
            appendLine("${copyleft.size} bundled component(s) have no license JClaw may ship them under but GPL-family ones (GPL, LGPL or AGPL), which the bundle may not carry (JF-519); replace each with a permissively licensed one:")
            copyleft.forEach { appendLine("  - $it") }
        }
        if (unreasoned.isNotEmpty()) {
            appendLine("${unreasoned.size} component(s) an install puts in place outside the bundle have no license JClaw may use them under but GPL-family ones, and no recorded reason; record one under \"copyleftOutsideBundle\" in gradle/third-party-licenses.json:")
            unreasoned.forEach { appendLine("  - $it") }
        }
        if (stale.isNotEmpty()) appendLine("gradle/third-party-licenses.json records what the build no longer finds: ${stale.joinToString()}")
    }

fun cell(s: String?) = (s ?: "").replace("|", "\\|").replace("\n", " ")

/** The copyleft-only section, left out while nothing outside the bundle is listed, so it never reads as a claim that there is none. */
fun renderOutside(listed: List<Pair<OutsideComponent, CopyleftReason>>): String = if (listed.isEmpty()) "" else buildString {
    appendLine("## Copyleft-only components outside the bundle")
    appendLine()
    appendLine("The release bundle carries no component whose only licenses are GPL, LGPL or AGPL. An install puts the components")
    appendLine("below in place outside the bundle, each under such licenses only, for the reason given under the table.")
    appendLine()
    appendLine("| Component | Version | License | Source | Used by | Reason |")
    appendLine("|---|---|---|---|---|---|")
    listed.groupBy { it.first.name }.entries.sortedBy { it.key.lowercase() }.forEach { (name, rows) ->
        val cs = rows.map { it.first }
        val versions = cs.map { it.version }.distinct().sorted().joinToString(", ")
        val licenses = cs.map { it.licenses.joinToString(" / ") }.distinct().joinToString("; ")
        val usedBy = cs.map { it.usedBy }.distinct().sorted().joinToString("; ")
        val reasonKeys = rows.map { it.second.key }.distinct().joinToString(", ")
        appendLine("| ${cell(name)} | ${cell(versions)} | ${cell(licenses)} | ${cell(cs.firstNotNullOfOrNull { it.source })} | ${cell(usedBy)} | ${cell(reasonKeys)} |")
    }
    appendLine()
    listed.map { it.second }.distinctBy { it.key }.sortedBy { it.key }.forEach { appendLine("- **${it.key}:** ${it.reason}") }
    appendLine()
}

fun render(java: List<Component>, js: List<Component>, skills: List<Component>, files: List<Component>,
    outside: List<Pair<OutsideComponent, CopyleftReason>>): String = buildString {
    fun fenced(text: String) {
        val longest = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        appendLine("$fence text"); appendLine(text.trim('\n').trimEnd()); appendLine(fence); appendLine()
    }
    fun versions(c: Component) = c.versions.sorted().joinToString(", ")
    fun withoutCopyright(text: String) = text.lines().filterNot { copyrightRx.matches(it) && copyrightLines(it).isNotEmpty() }.joinToString("\n")
    fun bodyKey(text: String) = withoutCopyright(text).lowercase().replace(Regex("^\\W*(the )?mit license( \\(mit\\))?"), "")
        .replace(Regex("[^a-z0-9]+"), " ").trim()
    val all = java.map { "Java" to it } + js.map { "Web" to it } + skills.map { "Skills" to it } + files.map { "Other" to it }

    appendLine("# Third-party notices")
    appendLine()
    // Edition-neutral: the same generator writes this file in any repository cut from this one, whose own license differs.
    appendLine("This product's own code is under the license in [LICENSE](LICENSE). Its release bundles also include the")
    appendLine("third-party components listed here, each under its own license.")
    appendLine()
    appendLine("- Each Java library ships as its unmodified jar, which carries its own license file and NOTICE file under")
    appendLine("  `META-INF/`. Their NOTICE files are repeated below, and a license text appears below only for a jar that carries none.")
    appendLine("- The web interface's packages are bundled into minified JavaScript, CSS and fonts that keep no license files, so")
    appendLine("  their copyright lines and license texts appear in full below.")
    appendLine("- Skills from other authors ship as their own folders under `skills/`.")
    appendLine("- Other third-party files ship beside their license file, which is named below.")
    appendLine()
    appendLine("Generated by `./gradlew thirdPartyNotices`, which the release build runs, so the copy in a bundle matches what that")
    appendLine("bundle ships. Do not edit it by hand: record what a component cannot say for itself in `gradle/third-party-licenses.json`.")
    appendLine()
    appendLine("## Summary")
    appendLine()
    appendLine("| License | Java libraries | Web interface packages | Skills | Other files |")
    appendLine("|---|---:|---:|---:|---:|")
    all.flatMap { (s, c) -> c.licenses.flatMap { licenseTexts(it) }.map { it to s } }.groupBy({ it.first }, { it.second })
        .entries.sortedWith(compareByDescending<Map.Entry<String, List<String>>> { it.value.size }.thenBy { it.key })
        .forEach { (license, sections) -> appendLine("| ${cell(license)} | ${sections.count { it == "Java" }} | ${sections.count { it == "Web" }} | ${sections.count { it == "Skills" }} | ${sections.count { it == "Other" }} |") }
    appendLine()

    appendLine("## Java libraries")
    appendLine()
    appendLine("| Library | Version | License | License file | Source |")
    appendLine("|---|---|---|---|---|")
    java.forEach { appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.licenses.joinToString(" / "))} | ${if (it.textShipped) "in the jar" else "below"} | ${cell(it.source)} |") }
    appendLine()
    appendLine("## Web interface packages")
    appendLine()
    appendLine("| Package | Version | License | Source |")
    appendLine("|---|---|---|---|")
    js.forEach { appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.licenses.joinToString(" / "))} | ${cell(it.source)} |") }
    appendLine()
    appendLine("## Skills from other authors")
    appendLine()
    appendLine("| Skill | License | Source |")
    appendLine("|---|---|---|")
    skills.forEach { appendLine("| ${cell(it.name)} | ${cell(it.licenses.joinToString(" / "))} | ${cell(it.source)} |") }
    appendLine()
    appendLine("## Other third-party files")
    appendLine()
    appendLine("| Component | License | Source |")
    appendLine("|---|---|---|")
    files.forEach { appendLine("| ${cell(it.name)} | ${cell(it.licenses.joinToString(" / "))} | ${cell(it.source)} |") }
    appendLine()
    append(renderOutside(outside))
    val noted = all.map { it.second }.filter { it.note != null }.distinctBy { it.name }
    if (noted.isNotEmpty()) {
        appendLine("## Notes")
        appendLine()
        noted.forEach { appendLine("- **${it.name}:** ${it.note}") }
        appendLine()
    }

    appendLine("## NOTICE files")
    appendLine()
    all.map { it.second }.filter { !it.noticeText.isNullOrBlank() }
        .groupBy { it.noticeText!!.trim().replace(Regex("\\s+"), " ") }.values
        .sortedBy { it.first().name.lowercase() }
        .forEach { group ->
            appendLine("**${group.joinToString(", ") { it.name }}**")
            appendLine()
            fenced(group.first().noticeText!!)
        }

    appendLine("## Licenses")
    appendLine()
    appendLine("Each license text appears once, with its copyright lines removed; the copyright lines of each component it covers")
    appendLine("are listed above it.")
    appendLine()
    fun owner(c: Component) = "- ${c.name}${if (c.copyrights.isEmpty()) "" else ": " + c.copyrights.joinToString("; ")}"
    all.map { it.second }.filter { !it.textShipped }.flatMap { c -> c.licenses.flatMap { licenseTexts(it) }.map { it to c } }.groupBy({ it.first }, { it.second })
        .entries.sortedWith(compareByDescending<Map.Entry<String, List<Component>>> { it.value.size }.thenBy { it.key })
        .forEach { (license, components) ->
            appendLine("### $license")
            appendLine()
            val unique = components.distinctBy { it.name }
            val variants = unique.filter { !it.licenseText.isNullOrBlank() }.groupBy { bodyKey(it.licenseText!!) }.values
                .sortedByDescending { it.size }.map { it.toMutableList() }
            val textless = unique.filter { it.licenseText.isNullOrBlank() }
            if (variants.isEmpty()) {
                appendLine("Full text: https://spdx.org/licenses/${license.replace(' ', '-')}.html")
                appendLine()
                textless.forEach { appendLine(owner(it)) }
                appendLine()
            } else {
                variants.first() += textless
                variants.forEach { group ->
                    group.sortedBy { it.name.lowercase() }.forEach { appendLine(owner(it)) }
                    appendLine()
                    fenced(withoutCopyright(group.first { !it.licenseText.isNullOrBlank() }.licenseText!!))
                }
            }
        }
}.trimEnd() + "\n"

/** Known cases the license rules must decide as they do; thirdPartyLicenseRules fails on each that no longer holds. */
fun licenseRuleFailures(): List<String> {
    val failed = mutableListOf<String>()
    fun expect(case: String, actual: Any?, expected: Any?) {
        if (actual != expected) failed += "$case: expected <$expected>, got <$actual>"
    }
    fun component(name: String, licenses: List<String>, declared: List<String> = emptyList()) =
        Component(name, setOf("1.0"), null, licenses, emptyList(), null, null, null, textShipped = true, declared = declared)

    listOf(
        Triple("GPL only, as an SPDX id", listOf("GPL-3.0-or-later"), true),
        Triple("GPL only, as a POM names it", listOfNotNull(spdx("GNU General Public License v3", null)), true),
        Triple("AGPL only, as an SPDX id", listOf("AGPL-3.0-only"), true),
        Triple("AGPL only, as a POM names it", listOfNotNull(spdx("GNU Affero General Public License", null)), true),
        Triple("LGPL only, as an SPDX id", listOf("LGPL-2.1-or-later"), true),
        Triple("LGPL only, as a POM names it", listOfNotNull(spdx("GNU Lesser General Public License", null)), true),
        Triple("GPL with the Classpath Exception only, as a POM names it", listOfNotNull(spdx("GPL2 w/ CPE", null)), true),
        Triple("GPL with the Classpath Exception only, as an SPDX expression", listOf("GPL-2.0-only WITH Classpath-exception-2.0"), true),
        Triple("LGPL-2.1 / Apache-2.0, as javaparser-core's POM lists them", listOf("LGPL-2.1", "Apache-2.0"), false),
        Triple("LGPL-2.1 or Apache-2.0, as one SPDX expression", listOf("LGPL-2.1-only OR Apache-2.0"), false),
        Triple("MPL-2.0 / EPL-1.0, as H2's POM lists them", listOf("MPL-2.0", "EPL-1.0"), false),
        Triple("MIT", listOf("MIT"), false),
        Triple("a GPL-family part beside a permissive one", listOf("Apache-2.0 AND GPL-2.0-only"), true),
        Triple("permissive parts only", listOf("Apache-2.0 AND MIT"), false),
        Triple("a part whose own alternatives include a permissive one", listOf("MIT AND (LGPL-2.1-only OR Apache-2.0)"), false),
        Triple("AND binding tighter than OR", listOf("GPL-2.0-only AND MIT OR Apache-2.0"), false),
        Triple("no license at all, which the no-recorded-license rule reports", emptyList(), false),
        Triple("GPL only, named without \"General\"", listOfNotNull(spdx("GNU Public License", null)), true),
        Triple("GPL only, named loosely beside its GNU URL", listOfNotNull(spdx("GNU Public License", "https://www.gnu.org/licenses/gpl-3.0.html")), true),
        Triple("GPL only, under a name only its GNU URL explains", listOfNotNull(spdx("FSF copyleft", "https://www.gnu.org/licenses/gpl-3.0.html")), true),
        Triple("LGPL only, as FSF's URL alone", listOfNotNull(spdx(null, "http://www.gnu.org/copyleft/lesser.html")), true),
        Triple("GPL only, as a name with OR LATER in it", listOf("GPL V2 OR LATER"), true),
        Triple("GPL only, as an SPDX id OR LATER", listOf("GPL-2.0 OR LATER"), true),
        Triple("GPL only, as a name offering two of its versions", listOf("GPL V2 OR V3"), true),
        Triple("CDDL or GPL with the Classpath Exception, as one POM name", listOfNotNull(spdx("CDDL + GPLv2 with classpath exception", null)), false),
        Triple("EPL or GPL with the Classpath Exception, as one POM name", listOfNotNull(spdx("EPL 2.0 OR GPL 2.0 with Classpath Exception", null)), false),
        Triple("LGPLLR, a different license", listOf("LGPLLR"), false),
        Triple("a record's list of alternatives", licensesOf(listOf("MIT", "GPL-3.0-only")), false),
        Triple("AGPL or a commercial license JClaw does not hold, as one SPDX expression", listOf("AGPL-3.0-only OR LicenseRef-Commercial"), true),
        Triple("AGPL or a commercial license, as a POM names them",
            listOfNotNull(spdx("GNU Affero General Public License v3", null), spdx("Commercial License", null)), true),
        Triple("GPL or a proprietary license", listOf("GPL-3.0-only", "Proprietary"), true),
        Triple("GPL or npm's UNLICENSED", listOf("GPL-3.0-only OR UNLICENSED"), true),
        Triple("GPL or a LicenseRef id, which SPDX gives open and proprietary licenses alike", listOf("GPL-2.0-only OR LicenseRef-Public-Domain"), true),
        Triple("GPL, or MIT only beside a commercial license", listOf("GPL-3.0-only OR (MIT AND LicenseRef-Commercial)"), true),
        Triple("MIT or a commercial license", listOf("MIT OR LicenseRef-Commercial"), false),
        Triple("a commercial license alone, which is no GPL-family license", listOf("LicenseRef-Commercial"), false),
        Triple("GPL or an open license spdx() keeps as declared", listOfNotNull(spdx("GNU General Public License v2", null), spdx("JAMon License (BSD)", null)), false),
        Triple("GPL or an open license described rather than named",
            listOf("GPL-2.0-only", "Similar to Apache License but with the acknowledgment clause removed"), false),
        Triple("GPL or the Business Source License", listOf("GPL-3.0-only OR BUSL-1.1"), true),
        Triple("GPL or a PolyForm noncommercial license", listOf("GPL-3.0-only OR PolyForm-Noncommercial-1.0.0"), true),
        Triple("GPL or a noncommercial Creative Commons license", listOf("GPL-3.0-only OR CC-BY-NC-4.0"), true),
        Triple("AGPL, SSPL or the Elastic License", listOf("AGPL-3.0-only OR SSPL-1.0 OR Elastic-2.0"), true),
        Triple("GPL or the Business Source License, as a POM names them",
            listOfNotNull(spdx("GNU General Public License v3", null), spdx("Business Source License 1.1", null)), true),
        Triple("GPL or a noncommercial license, its name unhyphenated",
            listOfNotNull(spdx("GNU General Public License v3", null), spdx("Creative Commons Attribution-NonCommercial 4.0", null)), true),
        Triple("GPL or a noncommercial license, its name hyphenated",
            listOfNotNull(spdx("GNU General Public License v3", null), spdx("Creative Commons Attribution-Non-Commercial 4.0", null)), true),
        Triple("GPL or a vendor's proprietary license, as a POM names them",
            listOfNotNull(spdx("GNU General Public License v3", null), spdx("Oracle Technology Network License", null)), true),
        Triple("GPL or the Unlicense, a public-domain grant", listOf("GPL-3.0-only OR Unlicense"), false),
    ).forEach { (case, licenses, expected) -> expect("copyleft-only: $case", copyleftOnly(licenses), expected) }
    expect("copyleft-only: AGPL or a commercial license JClaw holds", copyleftOnly(listOf("AGPL-3.0-only OR LicenseRef-Commercial"), holdsCommercial = true), false)
    expect("copyleft-only: GPL or the Business Source License, JClaw holding a license under it", copyleftOnly(listOf("GPL-3.0-only OR BUSL-1.1"), holdsCommercial = true), false)
    expect("copyleft-only: GPL only, whatever commercial license JClaw holds", copyleftOnly(listOf("GPL-3.0-only"), holdsCommercial = true), true)

    listOf(
        Triple("GNU Public License", "https://www.gnu.org/licenses/gpl-3.0.html", "GPL-3.0"),
        Triple(null, "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html", "LGPL-2.1"),
        Triple(null, "http://www.gnu.org/copyleft/lesser.html", "LGPL-3.0"),
        Triple("CDDL + GPLv2 with classpath exception", null, "CDDL-1.0 OR GPL-2.0-with-classpath-exception"),
        Triple("EPL 2.0 OR GPL 2.0 with Classpath Exception", null, "EPL-2.0 OR GPL-2.0-with-classpath-exception"),
        Triple("GNU General Public License, version 2 with the GNU Classpath Exception", null, "GPL-2.0-with-classpath-exception"),
        Triple("Apache License, Version 2.0", "https://www.gnu.org/licenses/gpl-3.0.html", "Apache-2.0"),
    ).forEach { (name, url, expected) -> expect("spdx($name, $url)", spdx(name, url), expected) }

    val shipped = listOf(
        "Java library" to component("org.example:gpl-only", listOf("GPL-3.0-only")),
        "JavaScript package" to component("permissive", listOf("MIT")),
        "Java library" to component("org.example:recorded-as-mit", listOf("MIT"), declared = listOf("LGPL-2.1")),
        "Java library" to component("org.example:dual", listOf("LGPL-2.1", "Apache-2.0"), declared = listOf("LGPL-2.1", "Apache-2.0")),
    )
    expect("a bundled copyleft-only component fails the task, beside an unrecorded one and whatever is recorded for it",
        noticesFailure(listOf("jar unknown.jar: no Maven coordinates; record it under \"jars\""), bundledCopyleft(shipped, emptySet()), emptyList(), emptyList()),
        listOf(
            "1 component(s) have no recorded license:",
            "  - jar unknown.jar: no Maven coordinates; record it under \"jars\"",
            "2 bundled component(s) have no license JClaw may ship them under but GPL-family ones (GPL, LGPL or AGPL), which the bundle may not carry (JF-519); replace each with a permissively licensed one:",
            "  - Java library org.example:gpl-only 1.0: GPL-3.0-only",
            "  - Java library org.example:recorded-as-mit 1.0: LGPL-2.1",
        ).joinToString("\n", postfix = "\n"))
    expect("nothing fails a bundle with no copyleft-only component", noticesFailure(emptyList(), bundledCopyleft(listOf(shipped[1], shipped[3]), emptySet()), emptyList(), emptyList()), null)

    val agplOrCommercial = component("agpl-or-commercial", listOf("AGPL-3.0-only OR LicenseRef-Commercial"), declared = listOf("AGPL-3.0-only OR LicenseRef-Commercial"))
    val mitOrCommercial = component("mit-or-commercial", listOf("MIT OR LicenseRef-Commercial"), declared = listOf("MIT OR LicenseRef-Commercial"))
    val mitOnly = component("org.example:mit-only", listOf("MIT"), declared = listOf("MIT"))
    val offering = listOf("JavaScript package" to agplOrCommercial, "JavaScript package" to mitOrCommercial, "Java library" to mitOnly)
    expect("a bundled component offering AGPL or a commercial license JClaw does not hold fails the task, and one offering MIT beside it does not",
        noticesFailure(emptyList(), bundledCopyleft(offering, emptySet()), emptyList(), staleHeld(emptySet(), offering, emptyList())),
        listOf(
            "1 bundled component(s) have no license JClaw may ship them under but GPL-family ones (GPL, LGPL or AGPL), which the bundle may not carry (JF-519); replace each with a permissively licensed one:",
            "  - JavaScript package agpl-or-commercial 1.0: AGPL-3.0-only OR LicenseRef-Commercial; its commercial license counts once \"commercialLicensesHeld\" records that JClaw holds it",
        ).joinToString("\n", postfix = "\n"))
    val heldForAgpl = heldCommercial(mapOf("agpl-or-commercial" to "The license agreement on file, in force for this version"))
    expect("the same bundle passes once JClaw is recorded as holding that commercial license",
        noticesFailure(emptyList(), bundledCopyleft(offering, heldForAgpl), emptyList(), staleHeld(heldForAgpl, offering, emptyList())), null)
    val heldForMitOnly = heldCommercial(mapOf("agpl-or-commercial" to "The license agreement on file", "org.example:mit-only" to "An order for a license it does not offer"))
    expect("a held-license record for a component that offers no commercial license is reported stale",
        noticesFailure(emptyList(), bundledCopyleft(offering, heldForMitOnly), emptyList(), staleHeld(heldForMitOnly, offering, emptyList())),
        "gradle/third-party-licenses.json records what the build no longer finds: commercialLicensesHeld.org.example:mit-only\n")
    expect("a held-license record without its evidence is refused", runCatching { heldCommercial(mapOf("agpl-or-commercial" to " ")) }.exceptionOrNull()?.message,
        "gradle/third-party-licenses.json: commercialLicensesHeld.agpl-or-commercial needs the evidence that JClaw holds its commercial license")
    val heldForNative = heldCommercial(mapOf("native library" to "The license agreement on file"))
    expect("a held-license record for a jar only a one-target bundle ships is not judged in a bundle without that jar",
        staleHeld(heldForNative, offering, emptyList(), unchecked = setOf("native library")), emptyList<String>())
    expect("a held-license record naming no shipped component is stale where it is judged",
        staleHeld(heldForNative, offering, emptyList()), listOf("commercialLicensesHeld.native library"))

    listOf<Pair<Map<String, Any?>, List<String>>>(
        mapOf("license" to "MIT") to listOf("MIT"),
        mapOf("license" to "(GPL-2.0-only OR LicenseRef-Commercial)") to listOf("(GPL-2.0-only OR LicenseRef-Commercial)"),
        mapOf("license" to mapOf("type" to "ISC")) to listOf("ISC"),
        mapOf("licenses" to listOf(mapOf("type" to "GPL v2"), mapOf("type" to "Commercial License"))) to listOf("GPL v2", "Commercial License"),
        mapOf("license" to "UNLICENSED") to emptyList(),
        mapOf("license" to "SEE LICENSE IN LICENSE.md") to emptyList(),
        mapOf("license" to " ") to emptyList(),
        emptyMap<String, Any?>() to emptyList(),
    ).forEach { (pkg, expected) -> expect("npmLicenses($pkg)", npmLicenses(pkg), expected) }
    val legacyLicenses = npmLicenses(mapOf("licenses" to listOf(mapOf("type" to "GPL v2"), mapOf("type" to "Commercial License"))))
    val legacy = listOf("JavaScript package" to component("legacy-dual", legacyLicenses, declared = legacyLicenses))
    val heldForLegacy = heldCommercial(mapOf("legacy-dual" to "The license agreement on file"))
    expect("a package offering GPL or a commercial license in npm's legacy list fails while JClaw does not hold that license",
        noticesFailure(emptyList(), bundledCopyleft(legacy, emptySet()), emptyList(), staleHeld(emptySet(), legacy, emptyList())),
        listOf(
            "1 bundled component(s) have no license JClaw may ship them under but GPL-family ones (GPL, LGPL or AGPL), which the bundle may not carry (JF-519); replace each with a permissively licensed one:",
            "  - JavaScript package legacy-dual 1.0: GPL v2 / Commercial License; its commercial license counts once \"commercialLicensesHeld\" records that JClaw holds it",
        ).joinToString("\n", postfix = "\n"))
    expect("the same package passes once JClaw is recorded as holding that commercial license, and the record is not stale",
        noticesFailure(emptyList(), bundledCopyleft(legacy, heldForLegacy), emptyList(), staleHeld(heldForLegacy, legacy, emptyList())), null)

    val gplTool = OutsideComponent("gpl-tool", "4.1", listOf("GPL-3.0-or-later"), "https://example.org/gpl-tool", "the example sidecar")
    val permissive = OutsideComponent("mit-lib", "2.0", listOf("MIT"), null, "the example sidecar")
    val baseImage = CopyleftReason("base-image", listOf("*"), "the Docker image", "It comes with the base image.")
    val sidecar = CopyleftReason("example", listOf("gpl-*"), null, "No permissively licensed tool does this.")
    expect("a copyleft-only component outside the bundle with no reason covering it fails the task",
        noticesFailure(emptyList(), emptyList(), copyleftOutside(listOf(gplTool, permissive), listOf(baseImage), emptySet()).second, emptyList()),
        listOf(
            "1 component(s) an install puts in place outside the bundle have no license JClaw may use them under but GPL-family ones, and no recorded reason; record one under \"copyleftOutsideBundle\" in gradle/third-party-licenses.json:",
            "  - gpl-tool 4.1 (GPL-3.0-or-later), used by the example sidecar",
        ).joinToString("\n", postfix = "\n"))
    val (listed, unreasoned) = copyleftOutside(listOf(gplTool, gplTool.copy(usedBy = "the other sidecar"), permissive), listOf(baseImage, sidecar), emptySet())
    expect("a recorded reason covers each use of a copyleft-only component outside the bundle", unreasoned, emptyList<String>())
    expect("the outside section lists each component once, with its reason", renderOutside(listed),
        listOf(
            "## Copyleft-only components outside the bundle",
            "",
            "The release bundle carries no component whose only licenses are GPL, LGPL or AGPL. An install puts the components",
            "below in place outside the bundle, each under such licenses only, for the reason given under the table.",
            "",
            "| Component | Version | License | Source | Used by | Reason |",
            "|---|---|---|---|---|---|",
            "| gpl-tool | 4.1 | GPL-3.0-or-later | https://example.org/gpl-tool | the example sidecar; the other sidecar | example |",
            "",
            "- **example:** No permissively licensed tool does this.",
            "",
        ).joinToString("\n", postfix = "\n"))
    expect("with nothing outside the bundle listed, the section is left out", renderOutside(emptyList()), "")
    val wide = CopyleftReason("wide", listOf("*"), null, "Every sidecar needs one.")
    val narrow = CopyleftReason("narrow", listOf("gpl-tool"), null, "No permissively licensed tool does this.")
    expect("every reason covering a component is used, a narrower one after a wildcard's included",
        copyleftOutside(listOf(gplTool), listOf(wide, narrow), emptySet()).first.map { it.second.key }, listOf("wide", "narrow"))
    val agplTool = gplTool.copy(name = "agpl-tool", licenses = listOf("AGPL-3.0-only OR LicenseRef-Commercial"))
    expect("outside the bundle, AGPL or a commercial license JClaw does not hold needs a reason, and one JClaw holds needs none",
        listOf(emptySet(), setOf("agpl-tool")).map { copyleftOutside(listOf(agplTool), emptyList(), it).second },
        listOf(listOf("agpl-tool 4.1 (AGPL-3.0-only OR LicenseRef-Commercial), used by the example sidecar"), emptyList()))
    val unknown = OutsideComponent("unknown-tool", "1.0", emptyList(), null, "the example sidecar")
    val (unknownListed, unknownUnreasoned, unknownUnlicensed) = copyleftOutside(listOf(unknown, permissive), listOf(wide), emptySet())
    expect("a component outside the bundle with no license fails the task, though a reason covers its name",
        noticesFailure(unknownUnlicensed, emptyList(), unknownUnreasoned, emptyList()),
        listOf(
            "1 component(s) have no recorded license:",
            "  - component unknown-tool 1.0, used by the example sidecar, outside the bundle: no license found",
        ).joinToString("\n", postfix = "\n"))
    expect("a component outside the bundle with no license is not listed as copyleft-only", unknownListed, emptyList<Pair<OutsideComponent, CopyleftReason>>())
    return failed
}

val thirdPartyLicenseRules = tasks.register("thirdPartyLicenseRules") {
    group = "verification"
    description = "Checks the license rules thirdPartyNotices applies against known cases (JF-593)."
    notCompatibleWithConfigurationCache("calls this script's functions")
    doLast {
        val failed = licenseRuleFailures()
        if (failed.isNotEmpty()) throw GradleException("${failed.size} license rule check(s) failed:\n" + failed.joinToString("\n") { "  - $it" })
        logger.lifecycle("License rules: every known case holds")
    }
}

val thirdPartyNotices = tasks.register("thirdPartyNotices") {
    group = "build"
    description = "Write THIRD-PARTY-NOTICES.md for what the release bundle ships; fails on any component with no recorded license and any bundled " +
        "one whose only licenses are GPL-family (JCLAW-1593, JF-593)."
    notCompatibleWithConfigurationCache("resolves each library's POM through the project's repositories while it runs")
    dependsOn(thirdPartyLicenseRules)
    mustRunAfter("playFrontendSpa")
    val bundle = tasks.getByName("playBundle")
    val libJars = bundle.javaClass.getMethod("getPlayClasspath").invoke(bundle) as FileCollection
    val frameworkJars = bundle.javaClass.getMethod("getFrameworkLib").invoke(bundle) as FileCollection
    inputs.file(overridesIn)
    outputs.file(noticesOut)
    outputs.upToDateWhen { false }
    doLast { writeNotices(libJars.files, frameworkJars.files) }
}

listOf("playBundle", "playDist").forEach { tasks.named(it) { dependsOn(thirdPartyNotices) } }
