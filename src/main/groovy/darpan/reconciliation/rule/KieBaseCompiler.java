package reconciliation.rule;

import org.drools.core.impl.RuleBaseFactory;
import org.drools.kiesession.rulebase.InternalKnowledgeBase;
import org.drools.kiesession.rulebase.KnowledgeBaseFactory;
import org.kie.api.KieBase;
import org.kie.api.io.Resource;
import org.kie.api.io.ResourceType;
import org.kie.internal.builder.KnowledgeBuilder;
import org.kie.internal.builder.KnowledgeBuilderError;
import org.kie.internal.builder.KnowledgeBuilderFactory;
import org.kie.internal.io.ResourceFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * DAR-BE-414a. Compiles DRL straight into a KieBase (KnowledgeBuilder, then KnowledgeBaseFactory): no release id, no
 * module left in Drools' process-wide KieRepository (a KieContainer's dispose never removed it, DAR-OPS-029 S02 F19), and
 * no KieContainer to dispose. Builds share nothing, so two rule sets compiling at once cannot take each other's rules
 * (DAR-BE-289).
 *
 * Java, not Groovy: KnowledgeBuilderFactory declares a method taking com.sun.tools.xjc.Options (XSD resources), which is
 * not on the classpath. Groovy reflects over every method of a class it calls, dynamically and in the static type
 * checker, so a Groovy call fails with NoClassDefFoundError; javac links only the method it calls.
 *
 * Drools registers its evaluators on the ACTIVE thread-context classloader while it builds; under Moqui's component
 * MClassLoader the evaluator classes would otherwise split (AfterEvaluatorDefinition via MClassLoader vs
 * EvaluatorDefinition via the app loader) and throw a ClassCastException. So the TCCL is pinned to {@code loader} for the
 * build, and the same loader backs the KieBase.
 */
public final class KieBaseCompiler {
    private KieBaseCompiler() { }

    /**
     * The KieBase of {@code drl}, read as {@code sourcePath}, on {@code loader}. A DRL that does not build throws
     * IllegalArgumentException "Drools build errors for {@code what}: ...".
     */
    public static KieBase compile(String what, String sourcePath, String drl, ClassLoader loader) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(loader);
            KnowledgeBuilder builder = KnowledgeBuilderFactory.newKnowledgeBuilder(
                    KnowledgeBuilderFactory.newKnowledgeBuilderConfiguration((Properties) null, loader));
            Resource resource = ResourceFactory.newByteArrayResource(drl.getBytes(StandardCharsets.UTF_8));
            resource.setSourcePath(sourcePath);
            builder.add(resource, ResourceType.DRL);
            if (builder.hasErrors()) {
                List<String> errors = new ArrayList<>();
                for (KnowledgeBuilderError error : builder.getErrors()) {
                    if (error != null && error.getMessage() != null && !error.getMessage().isEmpty()) errors.add(error.getMessage());
                }
                if (errors.isEmpty()) errors.add(builder.getErrors().toString());
                throw new IllegalArgumentException("Drools build errors for " + what + ": " + String.join(" | ", errors));
            }
            InternalKnowledgeBase kieBase = KnowledgeBaseFactory.newKnowledgeBase(RuleBaseFactory.newKnowledgeBaseConfiguration((Properties) null, loader));
            kieBase.addPackages(builder.getKnowledgePackages());
            return kieBase;
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}
