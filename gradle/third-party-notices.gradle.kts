// Third-party notices (JCLAW-1593): writes THIRD-PARTY-NOTICES.md at the project root with the license of every
// jar the release bundle ships (lib/ and framework/lib/), every JavaScript package the web interface is built
// from, and every skill that came from another author. playBundle and playDist depend on it, so a zip always
// carries a copy that matches what it ships. It fails the build on any component with no recorded license and on any
// bundled component whose only licenses are GPL-family, a commercial one JClaw is not recorded as holding aside
// (JF-593). It also lists, apart, what an install puts in place outside the bundle, from the inventory
// bin/third-party-outside-bundle.mjs writes: a copyleft-only one there needs a recorded reason, any one a license, and
// the inventory must have resolved what the sidecars declare now (JF-594).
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

/** One use of a component an install puts in place outside the release bundle, such as a sidecar's Python package, an OS package of the Docker image or a binary downloaded on first use. */
data class OutsideComponent(
    val name: String,
    val version: String,
    /** As in [Component.licenses]. */
    val licenses: List<String>,
    val source: String?,
    /** What in JClaw puts it in place, such as "the diarize sidecar"; a reason naming uses covers it only when one equals it. */
    val usedBy: String,
)

/** Why JClaw puts copyleft-only components in place outside the bundle: a `copyleftOutsideBundle` entry of third-party-licenses.json; no [usedBy] means any use. */
data class CopyleftReason(val key: String, val names: List<String>, val usedBy: List<String>, val reason: String)

/** A component of gradle/third-party-outside-bundle.json, as bin/third-party-outside-bundle.mjs writes it. */
data class OutsideEntry(
    val kind: String,
    val name: String,
    val versions: List<String>,
    val license: String?,
    val source: String?,
    val usedBy: List<String>,
    val bundledIn: List<String> = emptyList(),
    /** An image package's place: "base", "named" by the image's build, or a "dependency" of [dependencyOf]. */
    val installedAs: String? = null,
    val dependencyOf: List<String> = emptyList(),
    /** The image platforms carrying it, when not every one does. */
    val platforms: List<String> = emptyList(),
    val install: String = "",
    val note: String? = null,
    /** What the tool's own classifier decided, which [classifierDisagreements] holds against this script's. */
    val copyleftOnly: Boolean? = null,
)

val noticesOut = layout.projectDirectory.file("THIRD-PARTY-NOTICES.md").asFile
val overridesIn = layout.projectDirectory.file("gradle/third-party-licenses.json").asFile
val outsideIn = layout.projectDirectory.file("gradle/third-party-outside-bundle.json").asFile
val sidecarsDir = layout.projectDirectory.dir("sidecar").asFile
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

// An exception is read apart from its license, up to the next operator or parenthesis, so a license after it still
// counts: Debian's "Apache-2.0-with-GPL2-LGPL2-Exception" (CUPS) is Apache.
val exceptionRx = Regex("[\\s-]with[\\s-].*?(?=\\s+(?:and|or)\\s|[()]|$)")

/** Whether one license, an SPDX id or a name as declared, is GPL-family: GPL, LGPL or AGPL, any version, with or without an exception (JF-519). */
fun isGplFamily(license: String) = gplFamilyRx.containsMatchIn(license.lowercase().replace(exceptionRx, ""))

// npm's UNLICENSED grants no use at all, and noncommercial and source-available licenses none JClaw can ship under
// unpaid. A name spdx() keeps as declared counts as open unless it says otherwise.
val restrictiveRx = Regex(
    "\\b(commercial|unlicensed)\\b|non-?commercial|\\bcc-by-nc\\b|\\bbusl\\b|business source|polyform|" +
        "\\bsspl\\b|server side public|\\belastic(-\\d| license)|source[- ]available|oracle technology network",
)

// SPDX gives a LicenseRef- id to any license it does not list, and a proprietary license may be paid or free, so
// neither name says whether the license costs anything or restricts use.
val closedRx = Regex("licenseref-|\\bproprietary\\b")

/** Whether one license charges for use or restricts it, as a commercial, noncommercial or source-available one does, whatever is recorded for it. */
fun isRestrictive(license: String) = restrictiveRx.containsMatchIn(license.lowercase())

/** Whether one license is a LicenseRef- id or a proprietary license whose name names no restriction: only `unrestrictedLicenses` can tell it open. */
fun isClosed(license: String) = closedRx.containsMatchIn(license.lowercase()) && !isRestrictive(license)

/**
 * Whether one license is commercial, proprietary, noncommercial or source-available, which beside a GPL-family license
 * lets a component in only where JClaw holds it (operator, 2026-12-04, JF-593), and alone never does ([restrictiveOnly]).
 */
fun isCommercial(license: String) = isRestrictive(license) || isClosed(license)

/** Whether one license restricts use, a closed one counting as open only where [unrestricted] says `unrestrictedLicenses` records it so. */
fun isNonOpen(license: String, unrestricted: Boolean) = isRestrictive(license) || (!unrestricted && isClosed(license))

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

/** Whether every choice an SPDX expression allows takes a license [restricted] marks: all its alternatives (OR) do, or any of its parts (AND) does. */
fun everyChoice(expression: String, restricted: (String) -> Boolean): Boolean {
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
    split(e, "OR").takeIf { it.size > 1 }?.let { alternatives -> return alternatives.all { everyChoice(it, restricted) } }
    split(e, "AND").takeIf { it.size > 1 }?.let { parts -> return parts.any { everyChoice(it, restricted) } }
    if (e.startsWith("(") && e.endsWith(")")) return everyChoice(e.substring(1, e.length - 1), restricted)
    return restricted(e)
}

/**
 * Whether a component offers only GPL-family licenses, its [Component.licenses] being alternatives, a commercial one
 * counting only where JClaw holds it and a closed one where JClaw holds it or [unrestricted] records it free; one with
 * none is the no-recorded-license rule's, and one with no GPL-family license is [restrictiveOnly]'s.
 */
fun copyleftOnly(licenses: List<String>, holdsCommercial: Boolean = false, unrestricted: Boolean = false) =
    licenses.any { isGplFamily(it) } && licenses.all { l -> everyChoice(l) { isGplFamily(it) || (!holdsCommercial && isNonOpen(it, unrestricted)) } }

/**
 * Whether a component can be used only under a license that charges for it or restricts its use, held or not: JClaw
 * ships no paid-only or otherwise restricted library, and a free proprietary one only where `unrestrictedLicenses`
 * records that it restricts no use (operator, 2026-12-04, JF-661). A GPL-family choice is [copyleftOnly]'s.
 */
fun restrictiveOnly(licenses: List<String>, unrestricted: Boolean = false) =
    licenses.isNotEmpty() && licenses.all { l -> everyChoice(l) { !isGplFamily(it) && isNonOpen(it, unrestricted) } }

/** Whether a component names a closed license, which only an `unrestrictedLicenses` record lets count as open. */
fun offersClosed(licenses: List<String>) = licenses.any { l -> leaves(l).any { isClosed(it) && !isGplFamily(it) } }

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
    val unrestricted = unrestrictedRecords(section(overrides, "unrestrictedLicenses"))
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
    @Suppress("UNCHECKED_CAST") val inventory = JsonSlurper().parse(outsideIn) as Map<String, Any?>
    val entries = outsideEntries(inventory)
    val outsideComponents = outsideBundleComponents(entries)
    val (outside, unreasoned, unlicensed) = copyleftOutside(outsideComponents, reasons, held)
    unrecorded += unlicensed
    used += outside.map { "copyleftOutsideBundle.${it.second.key}" }
    val stale = (jarOverrides.keys.map { "jars.$it" } + moduleOverrides.keys.map { "modules.$it" } + jsOverrides.keys.map { "js.$it" } +
        jsAlsoShipped.keys.map { "jsAlsoShipped.$it" } + skillOverrides.keys.map { "skills.$it" } + fileOverrides.keys.map { "files.$it" } +
        reasons.map { "copyleftOutsideBundle.${it.key}" })
        .filter { it !in used && (forOneTarget || it !in targetOnly) } + staleHeld(held, shipped, outsideComponents, targetOnlyNames) +
        staleUnrestricted(unrestricted, shipped, targetOnlyNames)
    val outOfStep = declarationsOutOfStep(sidecarDeclarations(sidecarsDir), resolvedDeclarations(inventory)) +
        settingsOutOfStep(sidecarFiles(sidecarsDir).mapValues { resolutionSettings(it.value) }, resolvedEnvironments(inventory, "settings"))
    noticesFailure(unrecorded, bundledCopyleft(shipped, held, unrestricted), unreasoned, stale, outOfStep, classifierDisagreements(entries),
        bundledRestrictive(shipped, unrestricted))?.let { throw GradleException(it) }
    noticesOut.writeText(render(java.values.sortedBy { it.name.lowercase() }, js.values.sortedBy { it.name.lowercase() }, skills, files,
        renderOutsideSections(entries, section(inventory, "sources")), outside))
    logger.lifecycle("Wrote ${noticesOut.name}: ${java.size} Java libraries, ${js.size} JavaScript packages, ${skills.size} skills, ${files.size} other files, " +
        "and outside the bundle ${entries.size} components, ${outside.distinctBy { it.first.name }.size} of them copyleft-only")
}

val outsideKinds = listOf("sidecar-package", "bundled-binary", "image-package", "first-use-download")

/** The components gradle/third-party-outside-bundle.json lists; a malformed one stops the task, since the tool writes the file. */
@Suppress("UNCHECKED_CAST")
fun outsideEntries(inventory: Map<String, Any?>): List<OutsideEntry> = (inventory["components"] as? List<Any?>).orEmpty().map { value ->
    val o = value as? Map<String, Any?> ?: emptyMap()
    val name = o["name"]?.toString().orEmpty()
    val kind = o["kind"]?.toString().orEmpty()
    if (name.isBlank() || kind !in outsideKinds || strings(o["versions"]).isEmpty() || strings(o["usedBy"]).isEmpty()) {
        throw GradleException("gradle/third-party-outside-bundle.json: component \"$name\" (kind \"$kind\") needs a known kind, versions and usedBy; " +
            "rerun node bin/third-party-outside-bundle.mjs")
    }
    OutsideEntry(kind, name, strings(o["versions"]), o["license"]?.toString()?.takeIf { it.isNotBlank() }, o["source"]?.toString(), strings(o["usedBy"]),
        strings(o["bundledIn"]), o["installedAs"]?.toString(), strings(o["dependencyOf"]), strings(o["platforms"]), o["install"]?.toString().orEmpty(),
        o["note"]?.toString(), o["copyleftOnly"] as? Boolean)
}

/**
 * Each inventory component whose `copyleftOnly` the tool set otherwise than [copyleftOnly] reads its license. The tool
 * judges GPL-family terms alone, as [copyleftOnly] does where JClaw holds any commercial license offered.
 */
fun classifierDisagreements(entries: List<OutsideEntry>): List<String> = entries.mapNotNull { e ->
    val here = e.license?.let { copyleftOnly(listOf(it), holdsCommercial = true) }
    if (here == null || e.copyleftOnly == null || here == e.copyleftOnly) null
    else "${e.kind} ${e.name} (${e.license}): the inventory says copyleftOnly ${e.copyleftOnly}, this task's rule $here"
}

/** What puts an entry in place, once per use, as a reason's `usedBy` names it. */
fun outsideUses(e: OutsideEntry): List<String> = when (e.kind) {
    "image-package" -> when (e.installedAs) {
        "base" -> listOf("the Docker image's Ubuntu base")
        "named" -> listOf("the Docker image, for ${e.name}")
        else -> e.dependencyOf.map { "the Docker image, for $it" }.ifEmpty { listOf("the Docker image") }
    }
    "first-use-download" -> e.usedBy.map { "the $it" }
    else -> e.usedBy.map { "the $it sidecar" }
}

/** Every use of every component an install puts in place outside the release bundle; the notices list the copyleft-only ones, each with its recorded reason. */
fun outsideBundleComponents(entries: List<OutsideEntry>): List<OutsideComponent> = entries.flatMap { e ->
    outsideUses(e).map { OutsideComponent(e.name, e.versions.joinToString(", "), listOfNotNull(e.license), e.source, it) }
}

// ── What the sidecars declare, which the inventory must have resolved; bin/third-party-outside-bundle.mjs reads them alike ──

fun stripTomlComment(line: String): String {
    var quote: Char? = null
    line.forEachIndexed { i, c ->
        when {
            quote != null -> if (c == quote) quote = null
            c == '"' || c == '\'' -> quote = c
            c == '#' -> return line.substring(0, i)
        }
    }
    return line
}

/** The body of a PEP 723 `script` block, or null when the file has none. */
fun scriptBlock(text: String): String? = Regex("(?m)^# /// script\\s*$([\\s\\S]*?)^# ///\\s*$").find(text)?.groupValues?.get(1)
    ?.split("\n")?.joinToString("\n") { it.replace(Regex("^# ?"), "") }

/** The requirements a pyproject.toml's or a script block's `dependencies` array declares, each as written. */
fun declaredRequirements(toml: String): List<String> {
    val text = toml.split("\n").joinToString("\n") { stripTomlComment(it) }
    val start = Regex("(?m)^dependencies\\s*=\\s*\\[").find(text) ?: return emptyList()
    val out = mutableListOf<String>()
    var quote: Char? = null
    val current = StringBuilder()
    for (c in text.substring(start.range.last + 1)) {
        when {
            quote != null -> if (c == quote) { out += current.toString().trim(); current.clear(); quote = null } else current.append(c)
            c == '"' || c == '\'' -> quote = c
            c == ']' -> break
        }
    }
    return out
}

/** A requirement as the inventory check compares it: PEP 503's name, the rest without whitespace, so only a change to what is declared shows. */
fun requirementKey(requirement: String): String {
    val t = requirement.trim()
    val name = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*").find(t)?.value ?: return t.replace(Regex("\\s+"), "")
    return name.lowercase().replace(Regex("[-_.]+"), "-") + t.substring(name.length).replace(Regex("\\s+"), "")
}

val resolutionTableRx = Regex("^(?:tool\\.uv(?:\\.|$)|project\\.optional-dependencies$|dependency-groups$)")

/**
 * What else a pyproject.toml or a script block sets that steers what uv installs, beside its `dependencies`:
 * `requires-python`, and each line of its `[tool.uv]` tables (a git source among them), extras and dependency groups.
 */
fun resolutionSettings(toml: String): List<String> {
    var table = ""
    return toml.split("\n").map { stripTomlComment(it).trim() }.filter { line ->
        Regex("^\\[\\[?\\s*([^\\]]+?)\\s*]]?$").find(line)?.let { table = it.groupValues[1].replace(Regex("\\s+"), "") }
        line.isNotEmpty() && (resolutionTableRx.containsMatchIn(table) || (line.startsWith("requires-python") && (table == "" || table == "project")))
    }
}

/** Each sidecar's pyproject.toml and each script's PEP 723 block, keyed as the inventory keys it: "<sidecar>" or "<sidecar>/<script>". */
fun sidecarFiles(dir: File): Map<String, String> =
    dir.listFiles().orEmpty().filter { it.resolve("pyproject.toml").isFile }.sortedBy { it.name }.flatMap { sidecar ->
        listOf(sidecar.name to sidecar.resolve("pyproject.toml").readText()) +
            sidecar.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".py") }.sortedBy { it.name }
                .mapNotNull { f -> scriptBlock(f.readText())?.let { "${sidecar.name}/${f.name}" to it } }
    }.toMap()

/** What each sidecar declares, keyed as the inventory keys it. */
fun sidecarDeclarations(dir: File): Map<String, List<String>> = sidecarFiles(dir).mapValues { declaredRequirements(it.value) }

@Suppress("UNCHECKED_CAST")
fun resolvedEnvironments(inventory: Map<String, Any?>, field: String): Map<String, List<String>> =
    section(section(section(inventory, "sources"), "sidecars"), "environments").mapValues { strings((it.value as? Map<String, Any?>)?.get(field)) }

/** What the inventory recorded each environment as declaring when it resolved it. */
fun resolvedDeclarations(inventory: Map<String, Any?>) = resolvedEnvironments(inventory, "declares")

fun sidecarFile(env: String) = "sidecar/" + if ('/' in env) env else "$env/pyproject.toml"

/** Each way what the sidecars declare differs from what the inventory resolved, which leaves its packages out of date. */
fun declarationsOutOfStep(declared: Map<String, List<String>>, resolved: Map<String, List<String>>): List<String> {
    fun minus(a: List<String>, b: List<String>): List<String> {
        val left = b.map { requirementKey(it) }.toMutableList()
        return a.filter { !left.remove(requirementKey(it)) }
    }
    return (declared.keys + resolved.keys).sorted().flatMap { env ->
        val now = declared[env]
        val then = resolved[env]
        when {
            now == null -> listOf("${sidecarFile(env)}: resolved, but it declares nothing any more")
            then == null -> listOf("${sidecarFile(env)}: declares ${now.joinToString(", ").ifEmpty { "nothing" }}, never resolved")
            else -> minus(now, then).map { "${sidecarFile(env)}: declares $it, which was not resolved" } +
                minus(then, now).map { "${sidecarFile(env)}: no longer declares $it, which was resolved" }
        }
    }
}

/** Each way an environment both sides know sets other [resolutionSettings] than it was resolved with, spacing aside; [declarationsOutOfStep] reports the rest. */
fun settingsOutOfStep(declared: Map<String, List<String>>, resolved: Map<String, List<String>>): List<String> =
    declared.keys.intersect(resolved.keys).sorted().flatMap { env ->
        fun squash(line: String) = line.replace(Regex("\\s+"), "")
        fun minus(a: List<String>, b: List<String>): List<String> {
            val left = b.map(::squash).toMutableList()
            return a.filter { !left.remove(squash(it)) }
        }
        val now = declared.getValue(env)
        val then = resolved.getValue(env)
        val changed = minus(now, then).map { "${sidecarFile(env)}: sets $it, which was not resolved" } +
            minus(then, now).map { "${sidecarFile(env)}: no longer sets $it, which was resolved" }
        // A line moved to another table changes what uv reads without changing the lines.
        changed.ifEmpty { if (now.map(::squash) == then.map(::squash)) emptyList() else listOf("${sidecarFile(env)}: sets what was resolved, in another order") }
    }

@Suppress("UNCHECKED_CAST")
fun copyleftReasons(records: Map<String, Any?>): List<CopyleftReason> = records.map { (key, value) ->
    val o = value as? Map<String, Any?> ?: emptyMap()
    val names = strings(o["names"])
    val reason = o["reason"]?.toString()
    if (names.isEmpty() || reason.isNullOrBlank()) throw GradleException("gradle/third-party-licenses.json: copyleftOutsideBundle.$key needs \"names\" and a \"reason\"")
    CopyleftReason(key, names, o["usedBy"]?.let { if (it is List<*>) strings(it) else listOf(it.toString()) }.orEmpty(), reason)
}

/** The components JClaw holds a commercial license for: `commercialLicensesHeld` maps each name, as the notices list it, to the evidence. */
fun heldCommercial(records: Map<String, Any?>): Set<String> = records.onEach { (name, evidence) ->
    if (evidence !is String || evidence.isBlank()) throw GradleException("gradle/third-party-licenses.json: commercialLicensesHeld.$name needs the evidence that JClaw holds its commercial license")
}.keys

/**
 * The bundled components whose closed license, a LicenseRef- id or a proprietary one, costs nothing and restricts no
 * use, commercial or otherwise: `unrestrictedLicenses` maps each name, as the notices list it, to the evidence.
 */
fun unrestrictedRecords(records: Map<String, Any?>): Set<String> = records.onEach { (name, evidence) ->
    if (evidence !is String || evidence.isBlank()) throw GradleException("gradle/third-party-licenses.json: unrestrictedLicenses.$name needs the evidence that its license is free and restricts no use")
}.keys

/** Each `unrestrictedLicenses` record no shipped component uses, since none by that name names a closed license; [unchecked] names those this build cannot judge. */
fun staleUnrestricted(unrestricted: Set<String>, shipped: List<Pair<String, Component>>, unchecked: Set<String> = emptySet()): List<String> {
    val closed = shipped.map { it.second }.filter { offersClosed(it.declared) || offersClosed(it.licenses) }.map { it.name }
    return unrestricted.filter { it !in closed && it !in unchecked }.map { "unrestrictedLicenses.$it" }
}

/** Each held-license record no component uses, since none by that name offers a commercial license; [unchecked] names those this build cannot judge. */
fun staleHeld(held: Set<String>, shipped: List<Pair<String, Component>>, outside: List<OutsideComponent>, unchecked: Set<String> = emptySet()): List<String> {
    val offering = shipped.map { it.second }.filter { offersCommercial(it.declared) || offersCommercial(it.licenses) }.map { it.name } +
        outside.filter { offersCommercial(it.licenses) }.map { it.name }
    return held.filter { it !in offering && it !in unchecked }.map { "commercialLicensesHeld.$it" }
}

/** Each shipped component, labelled with its kind, whose only licenses are GPL-family by what it declares or by what is recorded for it. */
fun bundledCopyleft(shipped: List<Pair<String, Component>>, held: Set<String>, unrestricted: Set<String> = emptySet()): List<String> = shipped.mapNotNull { (kind, c) ->
    val holds = c.name in held
    val free = c.name in unrestricted
    listOf(c.declared, c.licenses).firstOrNull { copyleftOnly(it, holds, free) }?.let {
        "$kind ${c.name} ${c.versions.sorted().joinToString(", ")}: ${it.joinToString(" / ")}" + when {
            holds || !offersCommercial(it) -> ""
            !free && offersClosed(it) -> "; its other license counts once \"commercialLicensesHeld\" records that JClaw holds it, or \"unrestrictedLicenses\" that it is free and restricts no use"
            else -> "; its commercial license counts once \"commercialLicensesHeld\" records that JClaw holds it"
        }
    }
}.distinct()

/** Each shipped component, labelled with its kind, that is [restrictiveOnly] by what it declares or by what is recorded for it; no held license lets one in. */
fun bundledRestrictive(shipped: List<Pair<String, Component>>, unrestricted: Set<String>): List<String> = shipped.mapNotNull { (kind, c) ->
    val free = c.name in unrestricted
    listOf(c.declared, c.licenses).firstOrNull { restrictiveOnly(it, free) }?.let {
        "$kind ${c.name} ${c.versions.sorted().joinToString(", ")}: ${it.joinToString(" / ")}" +
            if (!free && offersClosed(it) && !restrictiveOnly(it, unrestricted = true)) "; a free license counts once \"unrestrictedLicenses\" records that it restricts no use" else ""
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
        val covering = reasons.filter { r -> (r.usedBy.isEmpty() || c.usedBy in r.usedBy) && r.names.any { glob(it).matches(c.name) } }
        if (covering.isEmpty()) unreasoned += "${c.name} ${c.version} (${c.licenses.joinToString(" / ")}), used by ${c.usedBy}" else listed += covering.map { c to it }
    }
    val unlicensed = components.filter { it.licenses.isEmpty() }.groupBy { it.name to it.version }
        .map { (id, uses) -> "component ${id.first} ${id.second}, used by ${uses.map { it.usedBy }.distinct().joinToString("; ")}, outside the bundle: no license found; " +
            "record it in bin/third-party-outside-bundle.mjs (RECORDED_LICENSES, BINARIES or IMAGE_LICENSES, by its kind) and rerun that tool" }
    return Triple(listed, unreasoned.distinct(), unlicensed)
}

/** What thirdPartyNotices fails with, or null when nothing fails it. */
fun noticesFailure(unrecorded: List<String>, copyleft: List<String>, unreasoned: List<String>, stale: List<String>, outOfStep: List<String> = emptyList(),
    disagreeing: List<String> = emptyList(), restrictive: List<String> = emptyList()): String? =
    if (unrecorded.isEmpty() && copyleft.isEmpty() && restrictive.isEmpty() && unreasoned.isEmpty() && stale.isEmpty() && outOfStep.isEmpty() && disagreeing.isEmpty()) null else buildString {
        if (outOfStep.isNotEmpty()) {
            appendLine("gradle/third-party-outside-bundle.json no longer lists what the sidecars install, since what they declare changed; " +
                "rerun node bin/third-party-outside-bundle.mjs --only sidecars:")
            outOfStep.forEach { appendLine("  - $it") }
        }
        if (disagreeing.isNotEmpty()) {
            appendLine("bin/third-party-outside-bundle.mjs and this task classify ${disagreeing.size} license(s) differently; make the two GPL-family rules " +
                "agree, then rerun the tool:")
            disagreeing.forEach { appendLine("  - $it") }
        }
        if (unrecorded.isNotEmpty()) appendLine("${unrecorded.size} component(s) have no recorded license:").also { unrecorded.forEach { appendLine("  - $it") } }
        if (copyleft.isNotEmpty()) {
            appendLine("${copyleft.size} bundled component(s) have no license JClaw may ship them under but GPL-family ones (GPL, LGPL or AGPL), which the bundle may not carry (JF-519); replace each with a permissively licensed one:")
            copyleft.forEach { appendLine("  - $it") }
        }
        if (restrictive.isNotEmpty()) {
            appendLine("${restrictive.size} bundled component(s) have no license JClaw may ship them under but ones that charge for it or restrict its use, which the bundle may not carry whatever JClaw holds (JF-661); replace each with an openly licensed one:")
            restrictive.forEach { appendLine("  - $it") }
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

/** The sections listing what an install puts in place outside the release bundle, each saying what puts it there. */
fun renderOutsideSections(entries: List<OutsideEntry>, sources: Map<String, Any?>): String = buildString {
    fun of(kind: String) = entries.filter { it.kind == kind }.sortedBy { it.name.lowercase() }
    fun versions(e: OutsideEntry) = e.versions.joinToString(", ")
    fun notes(listed: List<OutsideEntry>) = listed.filter { it.note != null }.takeIf { it.isNotEmpty() }?.let { noted ->
        noted.forEach { appendLine("- **${it.name}:** ${it.note}") }
        appendLine()
    }
    val image = section(sources, "image")

    appendLine("## Sidecar Python packages (not in the release bundle)")
    appendLine()
    appendLine("The release bundle carries none of these. uv installs each into the Python environment of each sidecar named, the first")
    appendLine("time JClaw starts that sidecar, from PyPI unless its source names a git repository or another package index. The sidecars")
    appendLine("commit no lock, so this is uv's resolution of what they declare on ${section(sources, "sidecars")["resolved"]}; an install made later can")
    appendLine("resolve newer versions.")
    appendLine()
    appendLine("| Package | Version | License | Sidecars | Source |")
    appendLine("|---|---|---|---|---|")
    of("sidecar-package").forEach { appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.license)} | ${cell(it.usedBy.joinToString(", "))} | ${cell(it.source)} |") }
    appendLine()
    notes(of("sidecar-package"))

    appendLine("## Libraries and programs inside sidecar packages (not in the release bundle)")
    appendLine()
    appendLine("A sidecar package above carries each of these in its wheel, under a license of its own, so it arrives with that package.")
    appendLine("They were read from the packages' macOS arm64 and Linux x86_64 wheels.")
    appendLine()
    appendLine("| Component | Version | License | Inside | Sidecars | Source |")
    appendLine("|---|---|---|---|---|---|")
    of("bundled-binary").forEach {
        appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.license)} | ${cell(it.bundledIn.joinToString("; "))} | ${cell(it.usedBy.joinToString(", "))} | ${cell(it.source)} |")
    }
    appendLine()
    notes(of("bundled-binary"))

    appendLine("## Docker image packages (not in the release bundle)")
    appendLine()
    appendLine("The Docker image, ${image["ref"]} (${image["os"]}), carries these Ubuntu packages: its Ubuntu base system, the packages")
    appendLine("its build names to apt, and what apt installs with them. They are on a Docker install only, never on a bundle install,")
    appendLine("and the image holds each one's copyright file under `/usr/share/doc`.")
    appendLine()
    appendLine("| Package | Version | License | In the image as | Source |")
    appendLine("|---|---|---|---|---|")
    of("image-package").forEach {
        val placed = when (it.installedAs) {
            "base" -> "Ubuntu base system"
            "named" -> "named by the image's build"
            else -> "dependency of ${it.dependencyOf.joinToString(", ")}"
        } + if (it.platforms.isEmpty()) "" else "; ${it.platforms.joinToString(", ")} only"
        appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.license)} | ${cell(placed)} | ${cell(it.source)} |")
    }
    appendLine()
    notes(of("image-package"))

    appendLine("## Downloaded on first use (not in the release bundle)")
    appendLine()
    appendLine("Neither the release bundle nor the Docker image carries these: JClaw downloads them the first time a feature needs them.")
    appendLine()
    appendLine("| Component | Version | License | Used by | Downloaded | Source |")
    appendLine("|---|---|---|---|---|---|")
    of("first-use-download").forEach {
        appendLine("| ${cell(it.name)} | ${cell(versions(it))} | ${cell(it.license)} | ${cell(it.usedBy.joinToString(", "))} | ${cell(it.install)} | ${cell(it.source)} |")
    }
    appendLine()
    notes(of("first-use-download"))
}

fun render(java: List<Component>, js: List<Component>, skills: List<Component>, files: List<Component>, outsideSections: String,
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
    appendLine("third-party components the sections up to \"Other third-party files\" list, each under its own license. The sections")
    appendLine("marked \"not in the release bundle\" list what an install puts in place outside it, each under its own license: the")
    appendLine("sidecars' Python packages and what those carry, the Docker image's Ubuntu packages, and the ffmpeg build Playwright")
    appendLine("downloads on first use. Each such section says what puts its components there.")
    appendLine()
    appendLine("- Each Java library ships as its unmodified jar, which carries its own license file and NOTICE file under")
    appendLine("  `META-INF/`. Their NOTICE files are repeated below, and a license text appears below only for a jar that carries none.")
    appendLine("- The web interface's packages are bundled into minified JavaScript, CSS and fonts that keep no license files, so")
    appendLine("  their copyright lines and license texts appear in full below.")
    appendLine("- Skills from other authors ship as their own folders under `skills/`.")
    appendLine("- Other third-party files ship beside their license file, which is named below.")
    appendLine()
    appendLine("Generated by `./gradlew thirdPartyNotices`, which the release build runs, so the copy in a bundle matches what that")
    appendLine("bundle ships; what is not in the bundle comes from `gradle/third-party-outside-bundle.json`, which")
    appendLine("`bin/third-party-outside-bundle.mjs` writes. Do not edit it by hand: record what a component cannot say for itself in")
    appendLine("`gradle/third-party-licenses.json`, or, for what is not in the bundle, in that tool.")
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
    append(outsideSections)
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

    data class Restriction(val case: String, val licenses: List<String>, val unrecorded: Boolean, val recordedFree: Boolean)
    listOf(
        Restriction("a commercial license", listOf("LicenseRef-Commercial"), true, true),
        Restriction("a commercial license, by name", listOf("Commercial License"), true, true),
        Restriction("MIT together with a commercial license", listOf("MIT AND LicenseRef-Commercial"), true, true),
        Restriction("either permissive license together with a commercial one", listOf("(MIT OR Apache-2.0) AND LicenseRef-Commercial"), true, true),
        Restriction("the Business Source License", listOf("BUSL-1.1"), true, true),
        Restriction("the Business Source License, by name", listOf("Business Source License 1.1"), true, true),
        Restriction("a noncommercial license", listOf("CC-BY-NC-4.0"), true, true),
        Restriction("a noncommercial license, by name", listOf("Creative Commons Attribution-NonCommercial 4.0"), true, true),
        Restriction("SSPL or the Elastic License", listOf("SSPL-1.0 OR Elastic-2.0"), true, true),
        Restriction("a proprietary license whose name says it is source-available", listOf("Proprietary source-available license"), true, true),
        Restriction("a proprietary license, by name", listOf("Proprietary"), true, false),
        Restriction("a proprietary license, as a LicenseRef- id", listOf("LicenseRef-NVIDIA-Proprietary"), true, false),
        Restriction("a license SPDX does not list, open or not", listOf("LicenseRef-Public-Domain"), true, false),
        Restriction("MIT together with a proprietary license", listOf("MIT AND LicenseRef-Proprietary"), true, false),
        Restriction("a proprietary license or a source-available one", listOf("LicenseRef-Proprietary OR BUSL-1.1"), true, false),
        Restriction("MIT or a commercial license", listOf("MIT OR LicenseRef-Commercial"), false, false),
        Restriction("a commercial license or Apache, as alternatives", listOf("LicenseRef-Commercial", "Apache-2.0"), false, false),
        Restriction("MIT together with Apache or a commercial license", listOf("MIT AND (Apache-2.0 OR LicenseRef-Commercial)"), false, false),
        Restriction("GPL or a commercial license, the copyleft rule's", listOf("GPL-3.0-only OR LicenseRef-Commercial"), false, false),
        Restriction("MIT", listOf("MIT"), false, false),
        Restriction("the Unlicense, a public-domain grant", listOf("Unlicense"), false, false),
        Restriction("no license, the no-recorded-license rule's", emptyList(), false, false),
    ).forEach { r ->
        expect("restrictive-only: ${r.case}", restrictiveOnly(r.licenses), r.unrecorded)
        expect("restrictive-only: ${r.case}, recorded as free and unrestricted", restrictiveOnly(r.licenses, unrestricted = true), r.recordedFree)
    }
    expect("copyleft-only: GPL or a proprietary license", copyleftOnly(listOf("GPL-3.0-only OR LicenseRef-NVIDIA-Proprietary")), true)
    expect("copyleft-only: GPL or a proprietary license recorded as free and unrestricted",
        copyleftOnly(listOf("GPL-3.0-only OR LicenseRef-NVIDIA-Proprietary"), unrestricted = true), false)
    expect("copyleft-only: GPL or a source-available license, whatever is recorded as unrestricted",
        copyleftOnly(listOf("GPL-3.0-only OR BUSL-1.1"), unrestricted = true), true)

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

    expect("no component offering GPL or MIT beside a commercial license is restrictive-only", bundledRestrictive(offering, emptySet()), emptyList<String>())
    val restrictedShipped = listOf(
        "JavaScript package" to component("commercial-only", listOf("LicenseRef-Commercial"), declared = listOf("LicenseRef-Commercial")),
        "Java library" to component("org.example:declared-proprietary", listOf("MIT"), declared = listOf("Proprietary")),
        "Java library" to component("org.example:mit-and-commercial", listOf("MIT AND LicenseRef-Commercial")),
        "JavaScript package" to component("mit-or-commercial", listOf("MIT OR LicenseRef-Commercial"), declared = listOf("MIT OR LicenseRef-Commercial")),
        "Java library" to component("org.example:free-binary", listOf("LicenseRef-Vendor-Redistributable"), declared = listOf("LicenseRef-Vendor-Redistributable")),
    )
    val heldForCommercialOnly = heldCommercial(mapOf("commercial-only" to "The license agreement on file, in force for this version"))
    expect("a bundled restrictive-only component fails the task, by what it declares or what is recorded for it, whatever JClaw holds",
        noticesFailure(emptyList(), bundledCopyleft(restrictedShipped, heldForCommercialOnly), emptyList(),
            staleUnrestricted(emptySet(), restrictedShipped), restrictive = bundledRestrictive(restrictedShipped, emptySet())),
        listOf(
            "4 bundled component(s) have no license JClaw may ship them under but ones that charge for it or restrict its use, which the bundle may not carry whatever JClaw holds (JF-661); replace each with an openly licensed one:",
            "  - JavaScript package commercial-only 1.0: LicenseRef-Commercial",
            "  - Java library org.example:declared-proprietary 1.0: Proprietary; a free license counts once \"unrestrictedLicenses\" records that it restricts no use",
            "  - Java library org.example:mit-and-commercial 1.0: MIT AND LicenseRef-Commercial",
            "  - Java library org.example:free-binary 1.0: LicenseRef-Vendor-Redistributable; a free license counts once \"unrestrictedLicenses\" records that it restricts no use",
        ).joinToString("\n", postfix = "\n"))
    val freeClosed = unrestrictedRecords(mapOf(
        "org.example:declared-proprietary" to "Its license grants use and redistribution free of charge, with no restriction on use",
        "org.example:free-binary" to "Its license grants use and redistribution free of charge, with no restriction on use",
    ))
    expect("a closed license recorded as free and unrestricted lets its component in, and nothing restrictive",
        noticesFailure(emptyList(), bundledCopyleft(restrictedShipped, heldForCommercialOnly, freeClosed), emptyList(),
            staleUnrestricted(freeClosed, restrictedShipped), restrictive = bundledRestrictive(restrictedShipped, freeClosed)),
        listOf(
            "2 bundled component(s) have no license JClaw may ship them under but ones that charge for it or restrict its use, which the bundle may not carry whatever JClaw holds (JF-661); replace each with an openly licensed one:",
            "  - JavaScript package commercial-only 1.0: LicenseRef-Commercial",
            "  - Java library org.example:mit-and-commercial 1.0: MIT AND LicenseRef-Commercial",
        ).joinToString("\n", postfix = "\n"))
    val gplOrFreeBinary = listOf("Java library" to component("org.example:gpl-or-free-binary", listOf("GPL-3.0-only OR LicenseRef-Vendor-Redistributable"),
        declared = listOf("GPL-3.0-only OR LicenseRef-Vendor-Redistributable")))
    expect("a bundled component offering GPL or a closed license is copyleft-only until that license is recorded as free and unrestricted",
        listOf(emptySet(), unrestrictedRecords(mapOf("org.example:gpl-or-free-binary" to "Free, with no restriction on use"))).map { bundledCopyleft(gplOrFreeBinary, emptySet(), it) },
        listOf(listOf("Java library org.example:gpl-or-free-binary 1.0: GPL-3.0-only OR LicenseRef-Vendor-Redistributable; its other license counts once " +
            "\"commercialLicensesHeld\" records that JClaw holds it, or \"unrestrictedLicenses\" that it is free and restricts no use"), emptyList()))
    val freeForCommercial = unrestrictedRecords(mapOf("commercial-only" to "Read as free", "mit-or-commercial" to "Read as free"))
    expect("an unrestricted record for a component naming no closed license lets nothing in and is reported stale",
        bundledRestrictive(restrictedShipped, freeForCommercial).firstOrNull() to staleUnrestricted(freeForCommercial, restrictedShipped),
        "JavaScript package commercial-only 1.0: LicenseRef-Commercial" to listOf("unrestrictedLicenses.commercial-only", "unrestrictedLicenses.mit-or-commercial"))
    expect("an unrestricted record for a jar only a one-target bundle ships is not judged in a bundle without that jar",
        staleUnrestricted(unrestrictedRecords(mapOf("native library" to "Free")), restrictedShipped, unchecked = setOf("native library")), emptyList<String>())
    expect("an unrestricted record without its evidence is refused", runCatching { unrestrictedRecords(mapOf("org.example:free-binary" to " ")) }.exceptionOrNull()?.message,
        "gradle/third-party-licenses.json: unrestrictedLicenses.org.example:free-binary needs the evidence that its license is free and restricts no use")
    expect("nothing fails a bundle whose components offer an open license",
        noticesFailure(emptyList(), emptyList(), emptyList(), emptyList(), restrictive = bundledRestrictive(listOf(restrictedShipped[3]), emptySet())), null)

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
    val baseImage = CopyleftReason("base-image", listOf("*"), listOf("the Docker image"), "It comes with the base image.")
    val sidecar = CopyleftReason("example", listOf("gpl-*"), emptyList(), "No permissively licensed tool does this.")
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
    val wide = CopyleftReason("wide", listOf("*"), emptyList(), "Every sidecar needs one.")
    val narrow = CopyleftReason("narrow", listOf("gpl-tool"), emptyList(), "No permissively licensed tool does this.")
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
            "  - component unknown-tool 1.0, used by the example sidecar, outside the bundle: no license found; record it in " +
                "bin/third-party-outside-bundle.mjs (RECORDED_LICENSES, BINARIES or IMAGE_LICENSES, by its kind) and rerun that tool",
        ).joinToString("\n", postfix = "\n"))
    expect("a component outside the bundle with no license is not listed as copyleft-only", unknownListed, emptyList<Pair<OutsideComponent, CopyleftReason>>())

    expect("copyleft-only: Apache with an exception that names the GPL, as Debian names CUPS's license", copyleftOnly(listOf("Apache-2.0-with-GPL2-LGPL2-Exception")), false)
    expect("copyleft-only: GPL with an exception, as a hyphenated id", copyleftOnly(listOf("GPL-2.0-with-classpath-exception")), true)
    expect("copyleft-only: GPL after another license's WITH exception", copyleftOnly(listOf("Apache-2.0 WITH LLVM-exception AND GPL-3.0-only")), true)
    expect("copyleft-only: GPL after another license's WITH exception, in parentheses", copyleftOnly(listOf("(Apache-2.0 WITH LLVM-exception) AND GPL-3.0-only")), true)
    expect("copyleft-only: GPL after another license's exception, in a name as declared", copyleftOnly(listOf("Apache 2.0 with LLVM exception and GPL 3.0")), true)
    expect("copyleft-only: Apache with an exception named in words that name the GPL", copyleftOnly(listOf("Apache 2.0 with GNU GPL exception")), false)

    val pyproject = "[project]\nname = \"x\"\ndependencies = [\n    \"curl_cffi>=0.13\",\n    # curl_cffi's store isn't 'enough'\n" +
        "    \"imageio[ffmpeg]>=2.34\",\n    \"ltx-pipelines-mlx ; sys_platform == 'darwin'\",\n    'Pillow',\n]\n\n[tool.ruff]\nextend = \"../x.toml\"\n"
    expect("declaredRequirements(a pyproject.toml)", declaredRequirements(pyproject),
        listOf("curl_cffi>=0.13", "imageio[ffmpeg]>=2.34", "ltx-pipelines-mlx ; sys_platform == 'darwin'", "Pillow"))
    val script = "import sys\n# /// script\n# requires-python = \">=3.11\"\n# dependencies = [\n#   \"misaki[en]; sys_platform == 'darwin'\",\n" +
        "#   # preshed 3.0.14 breaks spaCy's tokenizer\n#   \"pyannote.audio>=4.0\",\n# ]\n# ///\nprint(1)\n"
    expect("declaredRequirements(a PEP 723 block)", scriptBlock(script)?.let { declaredRequirements(it) }, listOf("misaki[en]; sys_platform == 'darwin'", "pyannote.audio>=4.0"))
    expect("scriptBlock(a script with none)", scriptBlock("print(1)\n"), null)
    expect("declaredRequirements(a pyproject.toml declaring nothing)", declaredRequirements("[project]\nname = \"x\"\n"), emptyList<String>())
    listOf("huggingface_hub>=0.26" to "huggingface-hub>=0.26", "ltx-pipelines-mlx ; sys_platform == 'darwin'" to "ltx-pipelines-mlx;sys_platform=='darwin'",
        "Pyannote.Audio >= 4.0" to "pyannote-audio>=4.0").forEach { (requirement, key) -> expect("requirementKey($requirement)", requirementKey(requirement), key) }

    val resolved = mapOf("fetch" to listOf("curl_cffi>=0.13", "certifi"), "tts/synth.py" to listOf("numpy", "misaki[en]; sys_platform == 'darwin'"), "old/x.py" to listOf("a"))
    val declaredNow = mapOf("fetch" to listOf("certifi", "curl-cffi >= 0.13"), "tts/synth.py" to listOf("numpy", "misaki[en,ja]; sys_platform == 'darwin'", "soxr"),
        "new" to emptyList())
    expect("a sidecar declaring what was resolved, reordered and respaced, is in step", declarationsOutOfStep(declaredNow - "tts/synth.py" - "new", resolved - "tts/synth.py" - "old/x.py"),
        emptyList<String>())
    expect("a changed, added, dropped or new declaration fails the task, telling the reader to rerun the tool",
        noticesFailure(emptyList(), emptyList(), emptyList(), emptyList(), declarationsOutOfStep(declaredNow, resolved)),
        listOf(
            "gradle/third-party-outside-bundle.json no longer lists what the sidecars install, since what they declare changed; rerun node bin/third-party-outside-bundle.mjs --only sidecars:",
            "  - sidecar/new/pyproject.toml: declares nothing, never resolved",
            "  - sidecar/old/x.py: resolved, but it declares nothing any more",
            "  - sidecar/tts/synth.py: declares misaki[en,ja]; sys_platform == 'darwin', which was not resolved",
            "  - sidecar/tts/synth.py: declares soxr, which was not resolved",
            "  - sidecar/tts/synth.py: no longer declares misaki[en]; sys_platform == 'darwin', which was resolved",
        ).joinToString("\n", postfix = "\n"))

    val uvProject = "[project]\nname = \"x\"\nrequires-python = \">=3.11\"  # floor\ndependencies = [\n    \"a\",\n]\n\n" +
        "[tool.uv.sources]\n# pull it from git\nltx = { git = \"https://github.com/x/y.git\", subdirectory = \"p\" }\n\n" +
        "[tool.ruff]\nline-length = 120\n\n[[tool.uv.index]]\nurl = \"https://example.org/simple\"\n\n[dependency-groups]\ndev = [\"pytest\"]\n"
    expect("resolutionSettings(a pyproject.toml)", resolutionSettings(uvProject), listOf("requires-python = \">=3.11\"", "[tool.uv.sources]",
        "ltx = { git = \"https://github.com/x/y.git\", subdirectory = \"p\" }", "[[tool.uv.index]]", "url = \"https://example.org/simple\"",
        "[dependency-groups]", "dev = [\"pytest\"]"))
    expect("resolutionSettings(a PEP 723 block)", scriptBlock("# /// script\n# requires-python = \">=3.10,<3.13\"\n# dependencies = [\"numpy\"]\n" +
        "# [tool.uv]\n# exclude-newer = \"2026-01-01\"\n# ///\n")?.let { resolutionSettings(it) },
        listOf("requires-python = \">=3.10,<3.13\"", "[tool.uv]", "exclude-newer = \"2026-01-01\""))
    expect("resolutionSettings(a pyproject.toml setting nothing uv reads)", resolutionSettings("[project]\ndependencies = []\n\n[tool.ruff]\nrequires-python = \">=3\"\n"),
        emptyList<String>())
    val settingsThen = mapOf("video" to listOf("requires-python = \">=3.11\"", "[tool.uv.sources]", "ltx = { git = \"https://github.com/x/y.git\" }", "[tool.uv]"),
        "fetch" to listOf("requires-python = \">=3.10\""), "gone" to listOf("requires-python = \">=3.10\""))
    expect("a sidecar setting what it was resolved with, respaced, is in step",
        settingsOutOfStep(mapOf("video" to listOf("requires-python=\">=3.11\"", "[tool.uv.sources]", "ltx={git=\"https://github.com/x/y.git\"}", "[tool.uv]"),
            "new" to emptyList()), settingsThen), emptyList<String>())
    expect("a changed git source or Python range, or a line moved to another table, fails the task, telling the reader to rerun the tool",
        noticesFailure(emptyList(), emptyList(), emptyList(), emptyList(), settingsOutOfStep(mapOf(
            "video" to listOf("requires-python = \">=3.11\"", "[tool.uv.sources]", "ltx = { git = \"https://github.com/other/fork.git\" }", "[tool.uv]"),
            "fetch" to listOf("requires-python = \">=3.10,<3.13\""),
            "gone" to listOf("[tool.uv]", "requires-python = \">=3.10\"")), settingsThen)),
        listOf(
            "gradle/third-party-outside-bundle.json no longer lists what the sidecars install, since what they declare changed; rerun node bin/third-party-outside-bundle.mjs --only sidecars:",
            "  - sidecar/fetch/pyproject.toml: sets requires-python = \">=3.10,<3.13\", which was not resolved",
            "  - sidecar/fetch/pyproject.toml: no longer sets requires-python = \">=3.10\", which was resolved",
            "  - sidecar/gone/pyproject.toml: sets [tool.uv], which was not resolved",
            "  - sidecar/video/pyproject.toml: sets ltx = { git = \"https://github.com/other/fork.git\" }, which was not resolved",
            "  - sidecar/video/pyproject.toml: no longer sets ltx = { git = \"https://github.com/x/y.git\" }, which was resolved",
        ).joinToString("\n", postfix = "\n"))
    expect("a line moved to another table is out of step though every line is the same",
        settingsOutOfStep(mapOf("video" to listOf("requires-python = \">=3.11\"", "[tool.uv]", "[tool.uv.sources]", "ltx = { git = \"https://github.com/x/y.git\" }")),
            settingsThen - "fetch" - "gone"), listOf("sidecar/video/pyproject.toml: sets what was resolved, in another order"))

    fun entry(kind: String, name: String, version: String, license: String?, usedBy: String, vararg more: Pair<String, Any?>) =
        mapOf("kind" to kind, "name" to name, "versions" to listOf(version), "license" to license, "source" to "https://example.org/$name",
            "usedBy" to usedBy.split(","), "install" to "How $name arrives.") + more
    val inventory = mapOf<String, Any?>(
        "sources" to mapOf(
            "sidecars" to mapOf("resolved" to "2026-12-03", "environments" to mapOf("video" to mapOf("declares" to listOf("imageio[ffmpeg]>=2.34"), "packages" to 2))),
            "image" to mapOf("ref" to "ghcr.io/example/app:v1", "os" to "Ubuntu 26.04.1 LTS"),
        ),
        "components" to listOf(
            entry("sidecar-package", "num2words", "0.5.14", "LGPL", "tts"),
            entry("sidecar-package", "certifi", "2026.1.1", "MPL-2.0", "fetch,video"),
            entry("bundled-binary", "FFmpeg (imageio-ffmpeg build)", "n9.0.2", "GPL-3.0-or-later", "video", "bundledIn" to listOf("imageio-ffmpeg 0.8.2"), "note" to "Read from the binary."),
            entry("image-package", "bash", "5.3-1", "GPL-3.0-or-later", "Docker image", "installedAs" to "base"),
            entry("image-package", "ffmpeg", "8.0-1", "GPL-2.0-or-later", "Docker image", "installedAs" to "named"),
            entry("image-package", "libgnutls30t64", "3.8.9-3", "LGPL-2.1-or-later", "Docker image", "installedAs" to "dependency",
                "dependencyOf" to listOf("curl", "ffmpeg"), "platforms" to listOf("linux/amd64")),
            entry("first-use-download", "FFmpeg (Playwright build)", "n7.0.1", "LGPL-2.1-or-later", "browser tool"),
        ),
    )
    val entries = outsideEntries(inventory)
    expect("each use of an outside component, named as a reason names it", outsideBundleComponents(entries).map { "${it.name}: ${it.usedBy}" }, listOf(
        "num2words: the tts sidecar", "certifi: the fetch sidecar", "certifi: the video sidecar", "FFmpeg (imageio-ffmpeg build): the video sidecar",
        "bash: the Docker image's Ubuntu base", "ffmpeg: the Docker image, for ffmpeg", "libgnutls30t64: the Docker image, for curl",
        "libgnutls30t64: the Docker image, for ffmpeg", "FFmpeg (Playwright build): the browser tool"))
    expect("what the inventory resolved each sidecar as declaring", resolvedDeclarations(inventory), mapOf("video" to listOf("imageio[ffmpeg]>=2.34")))
    expect("an environment the inventory resolved before it recorded settings has none", resolvedEnvironments(inventory, "settings"), mapOf("video" to emptyList<String>()))
    expect("the tool's copyleftOnly agrees with this task's rule on every inventory component that carries one", classifierDisagreements(entries), emptyList<String>())
    val disagreeing = classifierDisagreements(outsideEntries(mapOf("components" to listOf(
        entry("sidecar-package", "gnu-named", "1", "GNU GPLv3", "tts", "copyleftOnly" to false),
        entry("sidecar-package", "after-with", "1", "Apache-2.0 WITH LLVM-exception AND GPL-3.0-only", "asr", "copyleftOnly" to true),
        entry("sidecar-package", "either", "1", "AGPL-3.0-only OR LicenseRef-Commercial", "asr", "copyleftOnly" to false),
        entry("image-package", "flagged-mit", "1", "MIT", "Docker image", "installedAs" to "base", "copyleftOnly" to true),
        entry("sidecar-package", "unread", "1", null, "asr", "copyleftOnly" to false),
    ))))
    expect("a component the tool classifies otherwise than this task fails it, naming both verdicts",
        noticesFailure(emptyList(), emptyList(), emptyList(), emptyList(), disagreeing = disagreeing),
        listOf(
            "bin/third-party-outside-bundle.mjs and this task classify 2 license(s) differently; make the two GPL-family rules agree, then rerun the tool:",
            "  - sidecar-package gnu-named (GNU GPLv3): the inventory says copyleftOnly false, this task's rule true",
            "  - image-package flagged-mit (MIT): the inventory says copyleftOnly true, this task's rule false",
        ).joinToString("\n", postfix = "\n"))
    val inventoryReasons = copyleftReasons(mapOf(
        "video-ffmpeg" to mapOf("names" to listOf("FFmpeg (imageio-ffmpeg build)*"), "usedBy" to "the video sidecar", "reason" to "imageio runs it as a separate process."),
        "ubuntu-base" to mapOf("names" to listOf("*"), "usedBy" to listOf("the Docker image's Ubuntu base"), "reason" to "Part of the Ubuntu base system."),
        "docker-ffmpeg" to mapOf("names" to listOf("*"), "usedBy" to listOf("the Docker image, for ffmpeg"), "reason" to "JClaw runs ffmpeg as a separate process."),
        "playwright" to mapOf("names" to listOf("FFmpeg (Playwright build)"), "reason" to "Playwright downloads it with Chromium."),
        "other-sidecar" to mapOf("names" to listOf("num2words"), "usedBy" to "the asr sidecar", "reason" to "Covers another sidecar's use only."),
    ))
    val (inventoryListed, inventoryUnreasoned, inventoryUnlicensed) = copyleftOutside(outsideBundleComponents(entries), inventoryReasons, emptySet())
    expect("a reason covers only the uses its usedBy names, one or a list, and any use without one", inventoryListed.map { "${it.first.name}, ${it.first.usedBy}: ${it.second.key}" },
        listOf("FFmpeg (imageio-ffmpeg build), the video sidecar: video-ffmpeg", "bash, the Docker image's Ubuntu base: ubuntu-base",
            "ffmpeg, the Docker image, for ffmpeg: docker-ffmpeg", "libgnutls30t64, the Docker image, for ffmpeg: docker-ffmpeg", "FFmpeg (Playwright build), the browser tool: playwright"))
    expect("each copyleft-only use of an inventory component that no reason covers fails the task, a dependency's other root included",
        noticesFailure(inventoryUnlicensed, emptyList(), inventoryUnreasoned, emptyList()),
        listOf(
            "2 component(s) an install puts in place outside the bundle have no license JClaw may use them under but GPL-family ones, and no recorded reason; record one under \"copyleftOutsideBundle\" in gradle/third-party-licenses.json:",
            "  - num2words 0.5.14 (LGPL), used by the tts sidecar",
            "  - libgnutls30t64 3.8.9-3 (LGPL-2.1-or-later), used by the Docker image, for curl",
        ).joinToString("\n", postfix = "\n"))
    val noLicense = outsideEntries(mapOf("components" to listOf(entry("sidecar-package", "mystery", "1.0", null, "asr,tts"), entry("image-package", "blank", "2", " ", "Docker image",
        "installedAs" to "base"))))
    expect("an inventory component with no license, or a blank one, fails the task once, naming each use",
        noticesFailure(copyleftOutside(outsideBundleComponents(noLicense), listOf(wide), emptySet()).third, emptyList(), emptyList(), emptyList()),
        listOf(
            "2 component(s) have no recorded license:",
            "  - component mystery 1.0, used by the asr sidecar; the tts sidecar, outside the bundle: no license found; record it in " +
                "bin/third-party-outside-bundle.mjs (RECORDED_LICENSES, BINARIES or IMAGE_LICENSES, by its kind) and rerun that tool",
            "  - component blank 2, used by the Docker image's Ubuntu base, outside the bundle: no license found; record it in " +
                "bin/third-party-outside-bundle.mjs (RECORDED_LICENSES, BINARIES or IMAGE_LICENSES, by its kind) and rerun that tool",
        ).joinToString("\n", postfix = "\n"))
    expect("an inventory component of an unknown kind stops the task",
        runCatching { outsideEntries(mapOf("components" to listOf(entry("sidecar", "x", "1", "MIT", "asr")))) }.exceptionOrNull()?.message,
        "gradle/third-party-outside-bundle.json: component \"x\" (kind \"sidecar\") needs a known kind, versions and usedBy; rerun node bin/third-party-outside-bundle.mjs")
    expect("the sections for what is not in the release bundle list every component and say what puts it there",
        renderOutsideSections(entries, section(inventory, "sources")),
        listOf(
            "## Sidecar Python packages (not in the release bundle)",
            "",
            "The release bundle carries none of these. uv installs each into the Python environment of each sidecar named, the first",
            "time JClaw starts that sidecar, from PyPI unless its source names a git repository or another package index. The sidecars",
            "commit no lock, so this is uv's resolution of what they declare on 2026-12-03; an install made later can",
            "resolve newer versions.",
            "",
            "| Package | Version | License | Sidecars | Source |",
            "|---|---|---|---|---|",
            "| certifi | 2026.1.1 | MPL-2.0 | fetch, video | https://example.org/certifi |",
            "| num2words | 0.5.14 | LGPL | tts | https://example.org/num2words |",
            "",
            "## Libraries and programs inside sidecar packages (not in the release bundle)",
            "",
            "A sidecar package above carries each of these in its wheel, under a license of its own, so it arrives with that package.",
            "They were read from the packages' macOS arm64 and Linux x86_64 wheels.",
            "",
            "| Component | Version | License | Inside | Sidecars | Source |",
            "|---|---|---|---|---|---|",
            "| FFmpeg (imageio-ffmpeg build) | n9.0.2 | GPL-3.0-or-later | imageio-ffmpeg 0.8.2 | video | https://example.org/FFmpeg (imageio-ffmpeg build) |",
            "",
            "- **FFmpeg (imageio-ffmpeg build):** Read from the binary.",
            "",
            "## Docker image packages (not in the release bundle)",
            "",
            "The Docker image, ghcr.io/example/app:v1 (Ubuntu 26.04.1 LTS), carries these Ubuntu packages: its Ubuntu base system, the packages",
            "its build names to apt, and what apt installs with them. They are on a Docker install only, never on a bundle install,",
            "and the image holds each one's copyright file under `/usr/share/doc`.",
            "",
            "| Package | Version | License | In the image as | Source |",
            "|---|---|---|---|---|",
            "| bash | 5.3-1 | GPL-3.0-or-later | Ubuntu base system | https://example.org/bash |",
            "| ffmpeg | 8.0-1 | GPL-2.0-or-later | named by the image's build | https://example.org/ffmpeg |",
            "| libgnutls30t64 | 3.8.9-3 | LGPL-2.1-or-later | dependency of curl, ffmpeg; linux/amd64 only | https://example.org/libgnutls30t64 |",
            "",
            "## Downloaded on first use (not in the release bundle)",
            "",
            "Neither the release bundle nor the Docker image carries these: JClaw downloads them the first time a feature needs them.",
            "",
            "| Component | Version | License | Used by | Downloaded | Source |",
            "|---|---|---|---|---|---|",
            "| FFmpeg (Playwright build) | n7.0.1 | LGPL-2.1-or-later | browser tool | How FFmpeg (Playwright build) arrives. | https://example.org/FFmpeg (Playwright build) |",
            "",
        ).joinToString("\n", postfix = "\n"))
    return failed
}

val thirdPartyLicenseRules = tasks.register("thirdPartyLicenseRules") {
    group = "verification"
    description = "Checks the license rules thirdPartyNotices applies against known cases (JF-593, JF-594)."
    notCompatibleWithConfigurationCache("calls this script's functions")
    doLast {
        val failed = licenseRuleFailures()
        if (failed.isNotEmpty()) throw GradleException("${failed.size} license rule check(s) failed:\n" + failed.joinToString("\n") { "  - $it" })
        logger.lifecycle("License rules: every known case holds")
    }
}

val thirdPartyNotices = tasks.register("thirdPartyNotices") {
    group = "build"
    description = "Write THIRD-PARTY-NOTICES.md for what the release bundle ships and, apart, what an install adds outside it; fails on any " +
        "component with no recorded license, any bundled one whose only licenses are GPL-family, any such one outside the bundle with no recorded " +
        "reason, and a sidecar declaring what the outside-bundle inventory has not resolved (JCLAW-1593, JF-593, JF-594)."
    notCompatibleWithConfigurationCache("resolves each library's POM through the project's repositories while it runs")
    dependsOn(thirdPartyLicenseRules)
    mustRunAfter("playFrontendSpa")
    val bundle = tasks.getByName("playBundle")
    val libJars = bundle.javaClass.getMethod("getPlayClasspath").invoke(bundle) as FileCollection
    val frameworkJars = bundle.javaClass.getMethod("getFrameworkLib").invoke(bundle) as FileCollection
    inputs.file(overridesIn)
    inputs.file(outsideIn)
    outputs.file(noticesOut)
    outputs.upToDateWhen { false }
    doLast { writeNotices(libJars.files, frameworkJars.files) }
}

listOf("playBundle", "playDist").forEach { tasks.named(it) { dependsOn(thirdPartyNotices) } }
