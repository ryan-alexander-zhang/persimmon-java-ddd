package com.persimmon.ddd.pmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.LanguageRegistry;
import net.sourceforge.pmd.lang.rule.RulePriority;
import net.sourceforge.pmd.reporting.Report;
import org.junit.jupiter.api.Test;

/** The rulesets, run by the PMD maven-pmd-plugin runs, over sources written to break them and to keep them. */
class PersimmonRulesTest {
  record Found(String rule, String file, int line, int priority) {}

  static List<Found> run(String ruleset, String fixtures) {
    PMDConfiguration config = new PMDConfiguration();
    config.setDefaultLanguageVersion(LanguageRegistry.PMD.getLanguageVersionById("java", "21"));
    config.addRuleSet(ruleset);
    config.addInputPath(fixture(fixtures));
    config.setIgnoreIncrementalAnalysis(true);
    config.setMinimumPriority(RulePriority.LOW);
    try (PmdAnalysis pmd = PmdAnalysis.create(config)) {
      assertThat(pmd.getRulesets()).as("%s loads", ruleset).isNotEmpty();
      Report report = pmd.performAnalysisAndCollectReport();
      assertThat(pmd.getReporter().numErrors()).as("errors loading or running %s", ruleset).isZero();
      assertThat(report.getProcessingErrors()).isEmpty();
      assertThat(report.getConfigurationErrors()).isEmpty();
      return report.getViolations().stream()
          .map(v -> new Found(v.getRule().getName(), v.getFileId().getFileName(), v.getBeginLine(),
              v.getRule().getPriority().getPriority()))
          .toList();
    }
  }

  static int rules(String ruleset) {
    PMDConfiguration config = new PMDConfiguration();
    config.addRuleSet(ruleset);
    try (PmdAnalysis pmd = PmdAnalysis.create(config)) {
      assertThat(pmd.getReporter().numErrors()).as("errors loading %s", ruleset).isZero();
      return pmd.getRulesets().stream().mapToInt(set -> set.getRules().size()).sum();
    }
  }

  static Path fixture(String name) {
    try {
      return Path.of(PersimmonRulesTest.class.getResource("/fixtures/" + name).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  static List<Found> of(List<Found> found, String rule) {
    return found.stream().filter(f -> f.rule().equals(rule)).toList();
  }

  @Test
  void everyRuleLoadsOnThePmdAServiceRuns() {
    assertThat(rules("persimmon/pmd/conventions.xml")).isEqualTo(6);
    assertThat(rules("persimmon/pmd/defects.xml")).isEqualTo(27);
    assertThat(rules("persimmon/pmd/persimmon-ddd.xml")).isEqualTo(33);
  }

  @Test
  void aValueObjectThatKeepsAGivenCollectionIsFound() {
    assertThat(of(run("persimmon/pmd/conventions.xml", "conventions"), "ValueObjectCopiesItsCollections"))
        .extracting(Found::file, Found::line)
        .containsExactlyInAnyOrder(tuple("Basket.java", 6), tuple("Shipped.java", 5));
  }

  @Test
  void aCommandHandlerThatSwallowsAStoreFailureOrCatchesAConflictIsFound() {
    List<Found> found = run("persimmon/pmd/conventions.xml", "conventions");
    assertThat(of(found, "CommandHandlerCatchesAStoreFailureAndGoesOn")).extracting(Found::line).containsExactly(8);
    assertThat(of(found, "CommandHandlerCatchesAConflict")).extracting(Found::line, Found::priority)
        .containsExactly(tuple(13, 1));
  }

  @Test
  void anEventListenerThatSwallowsAFailureIsFound() {
    assertThat(of(run("persimmon/pmd/conventions.xml", "conventions"), "EventListenerSwallowsAFailure"))
        .extracting(Found::file, Found::line).containsExactly(tuple("OrderEvents.java", 8));
  }

  @Test
  void anErrorCodeOutOfTheContextKebabFormIsFound() {
    assertThat(of(run("persimmon/pmd/conventions.xml", "conventions"), "ErrorCodeFollowsTheContextKebabForm"))
        .extracting(Found::line).containsExactlyInAnyOrder(5, 6);
  }

  @Test
  void aControllerAnsweringAFailureByHandIsFoundButNotASuccess() {
    assertThat(of(run("persimmon/pmd/conventions.xml", "conventions"), "ControllerAnswersAFailureByHand"))
        .extracting(Found::line).containsExactlyInAnyOrder(7, 8);
  }

  @Test
  void theDefectsAreFound() {
    assertThat(run("persimmon/pmd/defects.xml", "defects")).extracting(Found::rule).contains(
        "ExhaustiveSwitchHasDefault", "LiteralsFirstInComparisons", "LooseCoupling", "UnusedPrivateField",
        "AvoidCatchingGenericException", "ControlStatementBraces");
  }

  @Test
  void aServicesRulesetDropsRetunesAndAddsRules() {
    List<Found> persimmon = run("persimmon/pmd/persimmon-ddd.xml", "customized");
    assertThat(persimmon).extracting(Found::rule, Found::file).contains(
        tuple("MissingOverride", "Model.java"), tuple("ValueObjectCopiesItsCollections", "Value.java"));

    List<Found> service = run("consumer-ruleset.xml", "customized");
    assertThat(of(service, "MissingOverride")).isEmpty(); // excluded
    assertThat(of(service, "ValueObjectCopiesItsCollections")) // its packages, its priority
        .extracting(Found::file, Found::priority).containsExactly(tuple("Model.java", 4));
    assertThat(of(service, "NoSleepInTheModel")).extracting(Found::file).containsExactly("Model.java"); // its own
  }
}
