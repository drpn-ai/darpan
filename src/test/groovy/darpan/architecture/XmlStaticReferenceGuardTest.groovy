package darpan.architecture

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.Test

import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Matcher
import java.util.regex.Pattern

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 (S99-053b follow-up, 03093cb1): every static reference to a Darpan class written in XML resolves.
 *
 * <p>Service actions, conditions, ${...} and script text in XML are Groovy compiled when they first run, so a class or
 * static member they name can be deleted or renamed with the build still green. 42c82e13 left list#Automations calling
 * AutomationExecutionSupport.newPeakTick after that delegate was gone, and every list#Automations call failed.</p>
 *
 * <p>This scans the XML of darpan and of every component CI places beside it (darpan's own and the siblings' references
 * into darpan are what a delegate removal breaks), comments blanked. Each darpan.*, shopify.* or netsuite.* reference is
 * loaded by reflection, without initialising, from this test's classpath (darpan main and test) or the siblings' build
 * output, and it fails naming file:line when the class or the public static member is missing. A service name
 * (pkg.FooServices.verb#Noun) is not a reference. Nothing is allow-listed: no Darpan XML builds a class name at run
 * time, and a reference that did would need its own comment here.</p>
 *
 * <p>Run it before pushing any removal or rename of a static that XML may call. A pure unit test: no Moqui.</p>
 */
class XmlStaticReferenceGuardTest {

    /** darpan and every component CI places beside it (.github/scripts/place-components.sh). */
    static final List<String> COMPONENTS = ["darpan", "darpan-hotwax", "netsuite-darpan", "shopify-darpan", "database-darpan",
                                            "darpan-agent"]
    /** Build output, copied jars and logs: nothing Moqui reads XML expressions from. */
    static final Set<String> SKIPPED_DIRS = ["build", "lib", "moqui_logs", "node_modules", ".git", ".gradle"] as Set
    /**
     * A package under one of the Darpan roots, a class (capitalised), then one or more members. Not preceded by a word
     * character, '.' or '$', so a longer dotted name (org.x.darpan...) is not cut short.
     */
    static final Pattern REFERENCE = ~/(?<![\w.$])((?:darpan|shopify|netsuite)(?:\.[a-z_][a-z0-9_]*)*)\.([A-Z][A-Za-z0-9_]*)((?:\.[A-Za-z_][A-Za-z0-9_]*)+)/
    static final Pattern XML_COMMENT = ~/(?s)<!--.*?-->/

    @Test
    void everyStaticReferenceInComponentXmlResolves() {
        Path componentsRoot = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component")
        List<URL> siblingClasses = []
        COMPONENTS.each { String component ->
            Path dir = componentsRoot.resolve(component)
            // A missing component would shrink the scan to nothing and pass; CI places all of them.
            assertTrue(Files.isRegularFile(dir.resolve("component.xml")),
                    "${component} not found under ${componentsRoot}; are the sibling components checked out?")
            if (component == "darpan") return // its main and test classes are this test's own classpath
            List<URL> urls = compiledOutput(dir)
            assertTrue(!urls.isEmpty(), "${component} has no compiled classes (build/classes or lib/*.jar); build it first " +
                    "(CI's load task builds every component)")
            siblingClasses.addAll(urls)
        }
        URLClassLoader loader = new URLClassLoader(siblingClasses as URL[], getClass().classLoader)
        try {
            Map<String, Object> result = scan(componentsRoot, COMPONENTS, loader)
            // Not hollow: every component's XML names Darpan classes, darpan's by the thousand.
            Map<String, Integer> counts = result.referencesByComponent as Map<String, Integer>
            COMPONENTS.each { String c -> assertTrue((counts[c] ?: 0) > 0, "no references found in ${c}'s XML: ${counts}") }
            assertTrue(counts.darpan > 1000, "only ${counts.darpan} references in darpan's XML; is the scan broken? ${counts}")
            assertEquals([], result.problems, "XML names a Darpan class or static member that does not exist. XML expressions are " +
                    "compiled only when they run, so the build passes and the call fails in production. Repoint each caller " +
                    "(file:line) to the member's new owner:\n" + (result.problems as List).join("\n"))
        } finally {
            loader.close()
        }
    }

    @Test
    void theScannerReportsBrokenReferencesByFileAndLine() {
        Path root = Files.createTempDirectory("xml-static-refs")
        try {
            Path xml = root.resolve("fixture/service/FixtureServices.xml")
            Files.createDirectories(xml.parent)
            String f = "darpan.architecture.XmlStaticReferenceGuardTest.Fixture"
            Files.writeString(xml, [
                    '<?xml version="1.0" encoding="UTF-8"?>',
                    '<services>',
                    "    <!-- ${f}.goneInAComment() and",
                    "         ${f}.alsoGone are not references -->",
                    "    <set field=\"a\" from=\"${f}.publicMethod()\"/>",
                    "    <set field=\"b\" from=\"${f}.CONSTANT + ${f}.label + ${f}.Kind.ONE + ${f}.simpleName\"/>",
                    "    <set field=\"c\" from=\"${f}.hidden()\"/>",
                    "    <if condition=\"${f}.gone(x)\"/>",
                    '    <script>darpan.architecture.NoSuchGuardClass.anything()</script>',
                    '    <service-call name="darpan.architecture.GuardFixtureServices.list#Things"/>',
                    '    <set field="d" from="${f}.Kind.TWO"/>'.replace('${f}', f),
                    '</services>',
            ].join("\n"))

            Map<String, Object> result = scan(root, ["fixture"], getClass().classLoader)

            assertEquals([
                    "fixture/service/FixtureServices.xml:7 ${f}.hidden: hidden is not public".toString(),
                    "fixture/service/FixtureServices.xml:8 ${f}.gone: no public static member gone".toString(),
                    "fixture/service/FixtureServices.xml:9 darpan.architecture.NoSuchGuardClass.anything: no class darpan.architecture.NoSuchGuardClass".toString(),
                    "fixture/service/FixtureServices.xml:11 ${f}.Kind.TWO: no public static member TWO".toString(),
            ], result.problems)
            assertEquals([fixture: 9], result.referencesByComponent)
        } finally {
            root.toFile().deleteDir()
        }
    }

    /**
     * Every Darpan static reference in the XML of {@code components} (directories under {@code componentsRoot}), resolved
     * through {@code loader}. Returns {@code problems} ("path:line reference: why", path from componentsRoot) and
     * {@code referencesByComponent} (how many references each component's XML holds).
     */
    static Map<String, Object> scan(Path componentsRoot, List<String> components, ClassLoader loader) {
        List<String> problems = []
        Map<String, Integer> referencesByComponent = [:]
        components.each { String component ->
            int count = 0
            xmlFiles(componentsRoot.resolve(component)).each { Path xml ->
                String where = componentsRoot.relativize(xml).toString().replace(File.separatorChar, '/' as char)
                List<String> lines = blankComments(Files.readString(xml)).split("\n", -1) as List<String>
                lines.eachWithIndex { String line, int index ->
                    Matcher m = REFERENCE.matcher(line)
                    while (m.find()) {
                        // A service name (pkg.FooServices.verb#Noun) is not a static reference.
                        if (m.end() < line.length() && line.charAt(m.end()) == ('#' as char)) continue
                        count++
                        String className = "${m.group(1)}.${m.group(2)}"
                        List<String> members = m.group(3).substring(1).split(/\./) as List<String>
                        Map<String, Object> failure = resolve(className, members, loader)
                        if (failure != null) {
                            String named = ([className] + members.subList(0, (failure.upTo as int) + 1)).join(".")
                            problems << "${where}:${index + 1} ${named}: ${failure.problem}".toString()
                        }
                    }
                }
            }
            referencesByComponent[component] = count
        }
        return [problems: problems, referencesByComponent: referencesByComponent]
    }

    /**
     * Null when {@code className} loads and its member chain resolves: nested classes are followed, and the first member
     * that is not a nested class must be a public static field, method or property; what follows it is instance access
     * and not checked. Otherwise [problem, upTo: the index of the member that failed].
     */
    static Map<String, Object> resolve(String className, List<String> members, ClassLoader loader) {
        Class<?> type = load(className, loader)
        if (type == null) return [problem: "no class ${className}".toString(), upTo: 0]
        for (int i = 0; i < members.size(); i++) {
            Class<?> nested = load("${type.name}\$${members[i]}", loader)
            if (nested != null) {
                type = nested
                continue
            }
            String problem = memberProblem(type, members[i])
            return problem == null ? null : [problem: problem, upTo: i]
        }
        return null
    }

    static String memberProblem(Class<?> type, String member) {
        Set<String> getters = ["get" + member.capitalize(), "is" + member.capitalize()] as Set
        try {
            if (type.fields.any { it.name == member && Modifier.isStatic(it.modifiers) }) return null
            // Groovy's static property: a private field read through a public static getter.
            if (type.methods.any { Modifier.isStatic(it.modifiers) && (it.name == member || (it.parameterCount == 0 && it.name in getters)) }) return null
            for (Class<?> k = type; k != null; k = k.superclass) {
                if (k.declaredFields.any { it.name == member && Modifier.isStatic(it.modifiers) } ||
                        k.declaredMethods.any { it.name == member && Modifier.isStatic(it.modifiers) }) {
                    return "${member} is not public".toString()
                }
            }
            // Foo.simpleName or Foo.getName() with no static member of that name reads java.lang.Class: the class object.
            // Checked last: Class has getters such as isHidden(), so it would otherwise pass a private static hidden().
            if (Class.methods.any { it.name == member || (it.parameterCount == 0 && it.name in getters) }) return null
            return "no public static member ${member}".toString()
        } catch (LinkageError e) {
            return "cannot inspect ${type.name}: ${e}".toString()
        }
    }

    /** Loads without initialising: a static initialiser may need a running Moqui. Null when absent. */
    static Class<?> load(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader)
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null
        }
    }

    static List<Path> xmlFiles(Path dir) {
        return Files.walk(dir).withCloseable { stream ->
            stream.filter { Path p ->
                Files.isRegularFile(p) && p.fileName.toString().endsWith(".xml") &&
                        !dir.relativize(p).any { Path part -> part.toString() in SKIPPED_DIRS }
            }.sorted().toList()
        }
    }

    /** Blanks each XML comment but keeps its line breaks, so line numbers still match the file. */
    static String blankComments(String xml) {
        return xml.replaceAll(XML_COMMENT) { String comment -> comment.replaceAll(/[^\n]/, "") }
    }

    /** A component's compiled classes: build/classes/{groovy,java}/main first, then its lib jars. */
    static List<URL> compiledOutput(Path dir) {
        List<Path> paths = ["build/classes/groovy/main", "build/classes/java/main"].collect { dir.resolve(it) }
                .findAll { Files.isDirectory(it) }
        Path lib = dir.resolve("lib")
        if (Files.isDirectory(lib)) {
            paths.addAll(Files.list(lib).withCloseable { s -> s.filter { it.fileName.toString().endsWith(".jar") }.sorted().toList() })
        }
        return paths.collect { it.toUri().toURL() }
    }

    /** The members the fixture XML names: each kind a reference may resolve to, and one of each kind that may not. */
    static class Fixture {
        public static final String CONSTANT = "c"
        static String label = "l"
        static String publicMethod() { "m" }
        private static String hidden() { "h" }
        enum Kind { ONE }
    }
}
