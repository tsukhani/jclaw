import agents.ToolRegistry;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;

import javax.tools.ToolProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * Every {@code conversation_*} tool consults {@code ConversationToolReach}'s guest-turn fence (JF-1057): on a turn
 * others read, a tool that never asks reaches the owner's conversations and subagent runs, as {@code conversation_list}
 * and {@code conversation_send} did for a Telegram group's guest. The fence is {@code ownerTurn()} or
 * {@code RunReach.ofTurn()}, called or referenced; {@code describe} or {@code of(Agent)} ask nothing about the turn.
 * The rule checks that a tool asks at all, not that every one of its actions acts on the answer.
 */
class ConversationToolReachConformanceTest extends UnitTest {

    private static final String REACH = "tools.ConversationToolReach";
    private static final String RUN_REACH = REACH + "$RunReach";
    private static final String UNFENCED = "tools.ConversationProbeTool";
    private static final String FENCED_IN_A_NESTED_CLASS = "tools.ConversationNestedProbeTool";
    private static final String FENCED_BY_A_REFERENCE = "tools.ConversationReferenceProbeTool";

    @Test
    void everyConversationToolInTheRegistryConsultsTheGuestTurnFence() {
        var tools = conversationTools();

        assertEquals(List.of("tools.ConversationHistoryTool", "tools.ConversationLinkTool", "tools.ConversationListTool",
                        "tools.ConversationSearchTool", "tools.ConversationSendTool", "tools.ConversationTagTool"),
                ArchitectureTest.APP_CLASSES.stream().filter(c -> tools.contains(c.getName())).map(JavaClass::getName)
                        .sorted().toList(),
                "the rule must see the six conversation_* tools the registry holds; it saw " + tools + ". A new one "
                        + "belongs here once it consults the fence");
        rule(tools, ArchitectureTest.APP_CLASSES).check(ArchitectureTest.APP_CLASSES);
    }

    // The probes are compiled here, not in test/: they must sit in package tools to reach the package-private
    // ConversationToolReach, where test sources are the default package, and stay out of the registry.
    @Test
    void theRuleReportsOnlyTheToolThatNeverAsksTheFence(@TempDir Path dir) throws Exception {
        var sources = List.of(
                probe(dir, UNFENCED, "", "return ConversationToolReach.describe(1L, \"probe\");"),
                probe(dir, FENCED_IN_A_NESTED_CLASS,
                        "static final class Fence { static boolean owner() { return ConversationToolReach.ownerTurn(); } }",
                        "return Fence.owner() ? \"owner\" : \"guest\";"),
                probe(dir, FENCED_BY_A_REFERENCE, "",
                        "java.util.function.BooleanSupplier owner = ConversationToolReach::ownerTurn;\n"
                                + "        return owner.getAsBoolean() ? \"owner\" : \"guest\";"));
        var javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac, "this JVM has no system Java compiler to build the probes with");
        var args = new ArrayList<>(List.of("-cp", Path.of("build/classes/java/main").toAbsolutePath()
                + File.pathSeparator + System.getProperty("java.class.path"), "-d", dir.toString()));
        sources.forEach(source -> args.add(source.toString()));
        var errors = new ByteArrayOutputStream();
        assertEquals(0, javac.run(null, null, errors, args.toArray(String[]::new)),
                "the probes compile:\n" + errors.toString(StandardCharsets.UTF_8));
        var probes = new ClassFileImporter().importPath(dir);

        var details = rule(Set.of(UNFENCED, FENCED_IN_A_NESTED_CLASS, FENCED_BY_A_REFERENCE), probes).evaluate(probes)
                .getFailureReport().getDetails();

        assertEquals(List.of(UNFENCED + " never calls ConversationToolReach.ownerTurn() or RunReach.ofTurn(), itself or "
                        + "in a class nested in it"), details,
                "a fence call in a nested class, or a method reference to it, counts, and describe does not");
    }

    /** Writes tool class {@code name}, named {@code conversation_probe}, into {@code dir} with these members and body. */
    private static Path probe(Path dir, String name, String members, String execute) throws Exception {
        var simpleName = name.substring(name.lastIndexOf('.') + 1);
        var source = dir.resolve(simpleName + ".java");
        Files.writeString(source, """
                package tools;

                public class %s implements agents.ToolRegistry.Tool {
                    %s
                    @Override public String name() { return "conversation_probe"; }
                    @Override public String description() { return "Names a conversation"; }
                    @Override public java.util.Map<String, Object> parameters() { return java.util.Map.of(); }
                    @Override public String execute(String argsJson, models.Agent agent) {
                        %s
                    }
                }
                """.formatted(simpleName, members, execute));
        return source;
    }

    /** The class of each tool the canonical registry holds under a {@code conversation_} name. */
    private static Set<String> conversationTools() {
        ToolRegistryFixture.canonicalForTest();
        return ToolRegistry.listTools().stream().filter(t -> t.name().startsWith("conversation_"))
                .map(t -> t.getClass().getName()).collect(Collectors.toUnmodifiableSet());
    }

    /** {@code tools} each consult the fence, themselves or in a class nested in them, as {@code scope} holds them. */
    private static ArchRule rule(Set<String> tools, JavaClasses scope) {
        return classes().that(DescribedPredicate.describe("are the conversation_* tools", c -> tools.contains(c.getName())))
                .should(consultTheFence(scope))
                .because("on a turn others read, a conversation tool that never asks whether the owner reads it alone "
                        + "reaches the owner's conversations and runs (JF-1057)");
    }

    private static ArchCondition<JavaClass> consultTheFence(JavaClasses scope) {
        return new ArchCondition<>("call ConversationToolReach.ownerTurn() or RunReach.ofTurn()") {
            @Override
            public void check(JavaClass tool, ConditionEvents events) {
                var nested = tool.getName() + "$";
                boolean fenced = scope.stream()
                        .filter(c -> c.getName().equals(tool.getName()) || c.getName().startsWith(nested))
                        .flatMap(c -> Stream.<JavaCodeUnitAccess<?>>concat(c.getMethodCallsFromSelf().stream(),
                                c.getMethodReferencesFromSelf().stream()))
                        .anyMatch(access -> asksTheFence(access.getTarget()));
                events.add(new SimpleConditionEvent(tool, fenced, tool.getName() + (fenced ? " calls" : " never calls")
                        + " ConversationToolReach.ownerTurn() or RunReach.ofTurn(), itself or in a class nested in it"));
            }
        };
    }

    private static boolean asksTheFence(AccessTarget target) {
        var owner = target.getOwner().getName();
        return owner.equals(REACH) && target.getName().equals("ownerTurn")
                || owner.equals(RUN_REACH) && target.getName().equals("ofTurn");
    }
}
