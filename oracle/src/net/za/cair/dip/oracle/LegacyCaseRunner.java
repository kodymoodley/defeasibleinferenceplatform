package net.za.cair.dip.oracle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import net.za.cair.dip.DefeasibleInferenceComputer;
import net.za.cair.dip.model.Rank;
import net.za.cair.dip.model.Ranking;
import net.za.cair.dip.model.ReasoningType;
import net.za.cair.dip.transform.RankingHelperClass;
import net.za.cair.dip.transform.RationalRankingAlgorithm;
import net.za.cair.dip.util.Utility;
import org.semanticweb.HermiT.ReasonerFactory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.expression.ShortFormEntityChecker;
import org.semanticweb.owlapi.model.AddAxiom;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClassExpression;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLNamedIndividual;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLSubClassOfAxiom;
import org.semanticweb.owlapi.model.parameters.Imports;
import org.semanticweb.owlapi.reasoner.InconsistentOntologyException;
import org.semanticweb.owlapi.reasoner.OWLReasoner;
import org.semanticweb.owlapi.reasoner.OWLReasonerFactory;
import org.semanticweb.owlapi.util.BidirectionalShortFormProviderAdapter;
import org.semanticweb.owlapi.util.SimpleShortFormProvider;
import org.semanticweb.owlapi.util.mansyntax.ManchesterOWLSyntaxParser;

/// Asks the legacy code every question in the test cases and compares its answers with the
/// expected ones.
///
/// Questions are asked the way the plugin asks them. A defeasible query `C |~ D` under a closure
/// is answered as `ResultsList` does: compute the C-compatibility concept `cc` with
/// `getCCompatibility`, then check `strict + {Thing SubClassOf cc} |= C SubClassOf D`, where
/// strict is the infinite rank without ABox assertions. Instances follow `ResultsList` too.
///
/// Usage: `LegacyCaseRunner <test-cases-dir> <report-file>`. Writes one line per check.
public final class LegacyCaseRunner {

  private static final Map<String, ReasoningType> CLOSURES = Map.of(
      "rational", ReasoningType.RATIONAL,
      "lexicographic", ReasoningType.LEXICOGRAPHIC,
      "basicRelevant", ReasoningType.RELEVANT,
      "minimalRelevant", ReasoningType.MIN_RELEVANT);

  private final OWLReasonerFactory reasonerFactory = new ReasonerFactory();
  private final Utility utility = new Utility();
  private final PrintStream out;
  private int agree;
  private int disagree;
  private int errors;

  public static void main(String[] args) throws Exception {
    Path folder = Path.of(args[0]);
    try (PrintStream out = new PrintStream(args[1], "UTF-8")) {
      run(folder, new LegacyCaseRunner(out));
    }
  }

  private LegacyCaseRunner(PrintStream out) {
    this.out = out;
  }

  private static void run(Path folder, LegacyCaseRunner runner) throws Exception {
    try (Stream<Path> files = Files.list(folder)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
        runner.run(folder, new ObjectMapper().readTree(file.toFile()));
      }
    }
    String summary = String.format("agree %d, disagree %d, error %d", runner.agree, runner.disagree, runner.errors);
    runner.out.println();
    runner.out.println(summary);
    System.err.println(summary);
  }

  private void run(Path folder, JsonNode testCase) throws Exception {
    String id = testCase.get("id").asText();
    OWLOntology ontology = OWLManager.createOWLOntologyManager()
        .loadOntologyFromOntologyDocument(new File(folder.resolve(testCase.get("ontology").asText()).toString()));
    Parser parser = new Parser(ontology);

    Ranking ranking;
    try {
      addDefeasibleDummyAxioms(ontology);
      ranking = new RationalRankingAlgorithm(reasonerFactory, ontology).computeRanking();
    } catch (InconsistentOntologyException e) {
      report(id, "consistent", testCase.get("consistent").asBoolean(), false);
      return;
    }
    boolean consistent = new DefeasibleInferenceComputer(reasonerFactory, ranking).isConsistent(ranking);
    report(id, "consistent", testCase.get("consistent").asBoolean(), consistent);
    if (!consistent || !testCase.get("consistent").asBoolean()) {
      return;
    }
    if (testCase.has("ranking")) {
      List<Set<OWLAxiom>> expected = new ArrayList<>();
      for (JsonNode rank : testCase.get("ranking").get("ranks")) {
        expected.add(parser.axioms(rank));
      }
      List<Set<OWLAxiom>> actual = new ArrayList<>();
      for (Rank rank : ranking.getRanking()) {
        Set<OWLAxiom> axioms = defaults(rank.getAxioms());
        if (!axioms.isEmpty()) {
          actual.add(axioms);
        }
      }
      report(id, "ranks", expected, actual);
      report(id, "infinite rank", parser.axioms(testCase.get("ranking").get("infinite")),
          defaults(ranking.getInfiniteRank().getAxioms()));
    }
    for (JsonNode entailment : testCase.path("entailments")) {
      String query = entailment.get("query").asText();
      Iterator<Map.Entry<String, JsonNode>> expected = entailment.get("expected").fields();
      while (expected.hasNext()) {
        Map.Entry<String, JsonNode> e = expected.next();
        if (!CLOSURES.containsKey(e.getKey())) {
          continue; // preferential closure was never finished in the legacy code
        }
        String what = "'" + query + "' [" + e.getKey() + "]";
        try {
          report(id, what, e.getValue().asBoolean(), answer(query, CLOSURES.get(e.getKey()), ranking, parser));
        } catch (Exception | StackOverflowError ex) {
          error(id, what, ex);
        }
      }
    }
    if (testCase.has("abox")) {
      checkAbox(id, testCase.get("abox"), ranking, parser);
    }
  }

  private boolean answer(String query, ReasoningType closure, Ranking ranking, Parser parser) throws Exception {
    OWLDataFactory df = OWLManager.getOWLDataFactory();
    Set<OWLAxiom> strict = new HashSet<>();
    for (OWLAxiom a : ranking.getInfiniteRank().getAxioms()) {
      if (!a.isOfType(AxiomType.ABoxAxiomTypes)) {
        strict.add(a);
      }
    }
    if (query.contains("|~")) {
      String[] sides = query.split("\\|~");
      OWLClassExpression sub = parser.concept(sides[0].trim());
      OWLClassExpression sup = parser.concept(sides[1].trim());
      DefeasibleInferenceComputer dic = new DefeasibleInferenceComputer(reasonerFactory, ranking);
      OWLClassExpression cc = dic.getCCompatibility(sub, closure, ranking);
      strict.add(df.getOWLSubClassOfAxiom(df.getOWLThing(), cc));
      return entails(strict, df.getOWLSubClassOfAxiom(sub, sup));
    }
    String[] sides = query.split(" SubClassOf ");
    return entails(strict, df.getOWLSubClassOfAxiom(parser.concept(sides[0].trim()), parser.concept(sides[1].trim())));
  }

  private void checkAbox(String id, JsonNode abox, Ranking ranking, Parser parser) {
    for (String name : List.of("rational", "basicRelevant", "minimalRelevant", "lexicographic")) {
      checkAbox(id, abox, name, ranking, parser);
    }
  }

  private void checkAbox(String id, JsonNode abox, String name, Ranking ranking, Parser parser) {
    ReasoningType closure = CLOSURES.get(name);
    boolean countReported = false;
    for (JsonNode instance : abox.get("instances")) {
      OWLNamedIndividual individual = parser.individual(instance.get("individual").asText());
      OWLClassExpression concept = parser.concept(instance.get("class").asText());
      String label = instance.get("individual").asText() + " : " + instance.get("class").asText() + " [" + name + "]";
      try {
        DefeasibleInferenceComputer dic = new DefeasibleInferenceComputer(reasonerFactory, ranking);
        if (dic.hasSingleABoxExtension(ranking, closure)) {
          Set<OWLAxiom> axioms = new HashSet<>(dic.getSingleExtension());
          axioms.addAll(dic.getRanking().getInfiniteRank().getAxiomsAsSet());
          OWLOntology o = OWLManager.createOWLOntologyManager().createOntology(axioms);
          boolean in = reasonerFactory.createNonBufferingReasoner(o).getInstances(concept, false).getFlattened().contains(individual);
          if (!countReported) {
            report(id, "number of extensions [" + name + "]", abox.get("extensions").path(name).asInt(), 1);
            countReported = true;
          }
          report(id, label + " in every extension", instance.get("inEvery").path(name).asBoolean(), in);
          report(id, label + " in some extension", instance.get("inSome").path(name).asBoolean(), in);
        } else {
          dic.computeMultipleExtensions(ranking, closure);
          dic.computeMultipleExtensionInstances(ranking, concept);
          if (!countReported) {
            report(id, "number of extensions [" + name + "]", abox.get("extensions").path(name).asInt(), dic.getMultipleExtensions().size());
            countReported = true;
          }
          report(id, label + " in every extension", instance.get("inEvery").path(name).asBoolean(), dic.getDefiniteInstances().contains(individual));
          report(id, label + " in some extension", instance.get("inSome").path(name).asBoolean(), dic.getPlausibleInstances().contains(individual));
        }
      } catch (Exception | StackOverflowError ex) {
        error(id, label, ex);
      }
    }
  }

  /// The defeasible axioms among `axioms`, without annotations, leaving out the
  /// `C SubClassOf Thing` axioms the plugin adds itself.
  private Set<OWLAxiom> defaults(List<OWLAxiom> axioms) {
    Set<OWLAxiom> result = new HashSet<>();
    for (OWLAxiom a : axioms) {
      boolean dummy = a instanceof OWLSubClassOfAxiom s && s.getSuperClass().isOWLThing();
      if (utility.isDefeasible(a) && !dummy) {
        result.add(a.getAxiomWithoutAnnotations());
      }
    }
    return result;
  }

  /// Mirrors `OWLClassExpressionEditorViewComponent.addDefeasibleDummyAxioms`.
  private void addDefeasibleDummyAxioms(OWLOntology ontology) throws Exception {
    Set<OWLAxiom> strict = new HashSet<>();
    for (OWLAxiom a : ontology.getAxioms()) {
      if (!utility.isDefeasible(a)) {
        strict.add(a);
      }
    }
    OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
    for (OWLClassExpression c : new RankingHelperClass()
        .getPossibleExceptions(strict, ontology.getTBoxAxioms(Imports.EXCLUDED), reasonerFactory)) {
      OWLAxiom dummy = df.getOWLSubClassOfAxiom(c, df.getOWLThing()).getAnnotatedAxiom(
          Set.of(df.getOWLAnnotation(Utility.defeasibleAnnotationProperty, df.getOWLLiteral(true))));
      ontology.getOWLOntologyManager().applyChange(new AddAxiom(ontology, dummy));
    }
  }

  private boolean entails(Set<OWLAxiom> axioms, OWLAxiom query) throws Exception {
    OWLOntology o = OWLManager.createOWLOntologyManager().createOntology(axioms);
    OWLReasoner reasoner = reasonerFactory.createNonBufferingReasoner(o);
    return !reasoner.isConsistent() || reasoner.isEntailed(query);
  }

  private void report(String id, String what, Object expected, Object actual) {
    boolean same = expected.equals(actual);
    if (same) {
      agree++;
    } else {
      disagree++;
    }
    out.printf("%-8s %-32s %s: expected %s, legacy %s%n", same ? "agree" : "DISAGREE", id, what, expected, actual);
  }

  private void error(String id, String what, Throwable e) {
    errors++;
    out.printf("%-8s %-32s %s: %s%n", "ERROR", id, what, e);
  }

  private static final class Parser {
    private final ManchesterOWLSyntaxParser parser = OWLManager.createManchesterParser();
    private final OWLOntology ontology;

    Parser(OWLOntology ontology) {
      this.ontology = ontology;
      OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
      BidirectionalShortFormProviderAdapter shortForms = new BidirectionalShortFormProviderAdapter(
          ontology.getOWLOntologyManager(), Set.of(ontology), new SimpleShortFormProvider());
      shortForms.add(df.getOWLThing());
      shortForms.add(df.getOWLNothing());
      parser.setOWLEntityChecker(new ShortFormEntityChecker(shortForms));
      parser.setDefaultOntology(ontology);
    }

    OWLClassExpression concept(String text) {
      parser.setStringToParse(text);
      return parser.parseClassExpression();
    }

    Set<OWLAxiom> axioms(JsonNode texts) {
      OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
      Set<OWLAxiom> result = new HashSet<>();
      for (JsonNode text : texts) {
        String[] sides = text.asText().split(" SubClassOf ");
        result.add(df.getOWLSubClassOfAxiom(concept(sides[0]), concept(sides[1])));
      }
      return result;
    }

    OWLNamedIndividual individual(String name) {
      for (OWLNamedIndividual i : ontology.getIndividualsInSignature()) {
        if (i.getIRI().getShortForm().equals(name)) {
          return i;
        }
      }
      throw new IllegalArgumentException("Unknown individual " + name);
    }
  }
}
