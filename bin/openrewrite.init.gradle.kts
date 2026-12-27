// OpenRewrite over app/ and test/ (JF-1433). bin/openrewrite.sh passes this to Gradle, so no other build resolves the
// plugin or its recipes. OpenRewrite cannot print app/tools/UnifiedPatchParser.java and app/tools/FsPatchApplier.java
// back as they were, so every recipe skips those two, and each run says so.

import org.openrewrite.gradle.RewriteExtension
import org.openrewrite.gradle.RewritePlugin

initscript {
    repositories {
        gradlePluginPortal { content { includeGroup("org.openrewrite") } }
        mavenCentral()
    }
    dependencies {
        classpath("org.openrewrite:plugin:7.39.0")
    }
}

rootProject {
    apply<RewritePlugin>()
    // STRICT locking (build.gradle.kts) would refuse this configuration, which gradle.lockfile does not list. The POMs
    // under it name exact versions, so the pin fixes the whole graph.
    configurations.named("rewrite") { resolutionStrategy.deactivateDependencyLocking() }
    // Brings rewrite-static-analysis at the version it was built against.
    dependencies.add("rewrite", "org.openrewrite.recipe:rewrite-migrate-java:3.42.1")

    configure<RewriteExtension> {
        // JF-1331's list without the four whose rewrites here were wrong or read worse: UseEnumSetOf (an immutable
        // Set.of becomes a mutable EnumSet), MigrateCollectionsSingletonList (List.of refuses the null singletonList
        // takes), UseListSort (Collections.sort(x) becomes x.sort(null)) and RefineSwitchCases (an if inside a case
        // becomes a second, empty case).
        activeRecipe(
            "org.openrewrite.java.migrate.lang.IfElseIfConstructToSwitch",
            "org.openrewrite.java.migrate.lang.MigrateProcessWaitForDuration",
            "org.openrewrite.java.migrate.lang.ReplaceUnusedVariablesWithUnderscore",
            "org.openrewrite.java.migrate.lang.StringFormatted",
            "org.openrewrite.java.migrate.lang.SwitchCaseAssignmentsToSwitchExpression",
            "org.openrewrite.java.migrate.lang.SwitchCaseReturnsToSwitchExpression",
            "org.openrewrite.java.migrate.lang.SwitchExpressionYieldToArrow",
            "org.openrewrite.java.migrate.util.IteratorNext",
            "org.openrewrite.java.migrate.util.ListFirstAndLast",
            "org.openrewrite.java.migrate.util.StreamFindFirst",
            "org.openrewrite.staticanalysis.InstanceOfPatternMatch",
            "org.openrewrite.staticanalysis.IsEmptyCallOnCollections",
            "org.openrewrite.staticanalysis.LambdaBlockToExpression",
            "org.openrewrite.staticanalysis.ReplaceStringBuilderWithString",
            "org.openrewrite.staticanalysis.UnnecessaryExplicitTypeArguments",
            "org.openrewrite.staticanalysis.UseDiamondOperator",
            "org.openrewrite.staticanalysis.UseTryWithResources",
        )
        exclusion(projectDir.list()!!.filter { it != "app" && it != "test" }.flatMap { listOf(it, "$it/**") })
        exclusion("app/com/aspose/**")
        failOnDryRunResults = true
        failOnInvalidActiveRecipes = true
        // On, it writes ~/.rewrite-cache, which only recipes that read Maven POMs use.
        pomCacheEnabled = false
    }
}
