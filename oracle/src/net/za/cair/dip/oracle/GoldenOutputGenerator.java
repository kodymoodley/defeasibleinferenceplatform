package net.za.cair.dip.oracle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.za.cair.dip.DefeasibleInferenceComputer;
import net.za.cair.dip.model.Query;
import net.za.cair.dip.model.Rank;
import net.za.cair.dip.model.Ranking;
import net.za.cair.dip.model.ReasoningType;
import net.za.cair.dip.transform.RankingHelperClass;
import net.za.cair.dip.transform.RationalRankingAlgorithm;
import net.za.cair.dip.util.Utility;
import org.semanticweb.HermiT.ReasonerFactory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.AddAxiom;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLClassExpression;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLNamedIndividual;
import org.semanticweb.owlapi.model.OWLObject;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.model.OWLSubClassOfAxiom;
import org.semanticweb.owlapi.model.parameters.Imports;
import org.semanticweb.owlapi.reasoner.InconsistentOntologyException;
import org.semanticweb.owlapi.reasoner.OWLReasonerFactory;

/// Records what the legacy DIP code computes for each ontology in a corpus, as JSON golden files.
///
/// It drives the legacy classes in exactly the order the Protégé plugin does
/// (`OWLClassExpressionEditorViewComponent.doQuery` and `ResultsList.setOWLClassExpression`):
/// add dummy defeasible axioms for possible exceptions, compute the rational ranking, check
/// preferential consistency, then for every query class expression and every closure compute
/// strict and typical superclasses and (when there is an ABox) instances. It additionally records
/// `DefeasibleInferenceComputer.isEntailed` answers, which the plugin UI never calls, so the two
/// code paths can be cross-checked.
///
/// The output describes legacy behaviour. It is not a statement of correctness.
public final class GoldenOutputGenerator {

  private static final String QUERIES_SUFFIX = ".queries.ofn";
  private static final List<ReasoningType> CLOSURES =
      List.of(
          ReasoningType.RATIONAL,
          ReasoningType.LEXICOGRAPHIC,
          ReasoningType.RELEVANT,
          ReasoningType.MIN_RELEVANT);

  private final OWLReasonerFactory reasonerFactory = new ReasonerFactory();
  private final Utility utility = new Utility();

  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      System.err.println("usage: GoldenOutputGenerator <corpus-dir> <golden-dir>");
      System.exit(2);
    }
    var generator = new GoldenOutputGenerator();
    var mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    Path corpus = Path.of(args[0]);
    Path golden = Files.createDirectories(Path.of(args[1]));
    try (var files = Files.list(corpus)) {
      for (Path ontologyFile :
          files
              .filter(p -> p.toString().endsWith(".ofn"))
              .filter(p -> !p.toString().endsWith(QUERIES_SUFFIX))
              .sorted()
              .toList()) {
        String name = ontologyFile.getFileName().toString().replaceFirst("\\.ofn$", "");
        System.err.println("== " + name);
        Map<String, Object> result = generator.run(name, ontologyFile);
        mapper.writeValue(golden.resolve(name + ".json").toFile(), result);
      }
    }
  }

  private Map<String, Object> run(String name, Path ontologyFile) throws Exception {
    OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
    OWLOntology ontology = manager.loadOntologyFromOntologyDocument(ontologyFile.toFile());
    List<OWLClassExpression> queryClasses = queryClasses(ontology, ontologyFile);
    List<OWLSubClassOfAxiom> entailmentQueries = entailmentQueries(ontology, queryClasses);

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ontology", name);
    out.put("reasoner", "HermiT 1.3.8.413");

    // The plugin does not catch InconsistentOntologyException from the dummy-axiom step
    // (doQuery only catches OWLException), so record which step threw.
    Ranking ranking;
    try {
      out.put("dummyAxiomsAdded", render(addDefeasibleDummyAxioms(ontology)));
    } catch (InconsistentOntologyException e) {
      out.put("tboxConsistent", false);
      out.put("inconsistencyDetectedBy", "addDefeasibleDummyAxioms");
      return out;
    }
    try {
      ranking = new RationalRankingAlgorithm(reasonerFactory, ontology).computeRanking();
    } catch (InconsistentOntologyException e) {
      out.put("tboxConsistent", false);
      out.put("inconsistencyDetectedBy", "computeRanking");
      return out;
    }
    out.put("tboxConsistent", true);
    out.put("ranking", renderRanking(ranking));

    boolean consistent = new DefeasibleInferenceComputer(reasonerFactory, ranking).isConsistent(ranking);
    out.put("preferentiallyConsistent", consistent);
    if (!consistent) {
      return out;
    }

    List<Object> queries = new ArrayList<>();
    for (OWLClassExpression query : queryClasses) {
      Map<String, Object> perQuery = new LinkedHashMap<>();
      perQuery.put("class", render(query));
      Map<String, Object> perClosure = new LinkedHashMap<>();
      for (ReasoningType closure : CLOSURES) {
        perClosure.put(key(closure), attempt(() -> classResults(query, closure, ranking)));
      }
      perQuery.put("closures", perClosure);
      queries.add(perQuery);
    }
    out.put("queries", queries);

    List<Object> entailments = new ArrayList<>();
    for (OWLSubClassOfAxiom query : entailmentQueries) {
      Map<String, Object> perQuery = new LinkedHashMap<>();
      perQuery.put("axiom", render(query));
      for (ReasoningType closure : CLOSURES) {
        perQuery.put(
            key(closure),
            attempt(
                () ->
                    new DefeasibleInferenceComputer(reasonerFactory, ranking)
                        .isEntailed(new Query(query, closure, ranking, true))));
      }
      entailments.add(perQuery);
    }
    out.put("entailments", entailments);
    return out;
  }

  /// Mirrors `OWLClassExpressionEditorViewComponent.addDefeasibleDummyAxioms`.
  private Set<OWLAxiom> addDefeasibleDummyAxioms(OWLOntology ontology) throws Exception {
    Set<OWLAxiom> strict = new HashSet<>();
    for (OWLAxiom a : ontology.getAxioms()) {
      if (!utility.isDefeasible(a)) {
        strict.add(a);
      }
    }
    Set<OWLAxiom> tbox = ontology.getTBoxAxioms(Imports.EXCLUDED);
    Set<OWLClassExpression> exceptions =
        new RankingHelperClass().getPossibleExceptions(strict, tbox, reasonerFactory);
    OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
    Set<OWLAxiom> added = new HashSet<>();
    for (OWLClassExpression c : exceptions) {
      OWLAxiom dummy =
          df.getOWLSubClassOfAxiom(c, df.getOWLThing())
              .getAnnotatedAxiom(
                  Set.of(df.getOWLAnnotation(Utility.defeasibleAnnotationProperty, df.getOWLLiteral(true))));
      ontology.getOWLOntologyManager().applyChange(new AddAxiom(ontology, dummy));
      added.add(dummy);
    }
    return added;
  }

  /// Mirrors `ResultsList.setOWLClassExpression`.
  private Map<String, Object> classResults(OWLClassExpression query, ReasoningType closure, Ranking ranking)
      throws Exception {
    Map<String, Object> out = new LinkedHashMap<>();
    var dic = new DefeasibleInferenceComputer(reasonerFactory, ranking);
    OWLClassExpression cc = dic.getCCompatibility(query, closure, ranking);
    dic.computeSuperClasses(query, cc, ranking.getInfiniteRank());
    out.put("cCompatibility", render(cc));
    out.put("strictSuperClasses", renderClasses(dic.getSuperClassesStrict()));
    out.put("typicalSuperClasses", renderClasses(dic.getSuperClassesTypical()));
    if (hasABox(ranking)) {
      out.put("instances", attempt(() -> instances(query, closure, ranking)));
    }
    return out;
  }

  private Map<String, Object> instances(OWLClassExpression query, ReasoningType closure, Ranking ranking)
      throws Exception {
    Map<String, Object> out = new LinkedHashMap<>();
    var dic = new DefeasibleInferenceComputer(reasonerFactory, ranking);
    if (dic.hasSingleABoxExtension(ranking, closure)) {
      Set<OWLAxiom> axioms = new HashSet<>(dic.getSingleExtension());
      axioms.addAll(dic.getRanking().getInfiniteRank().getAxiomsAsSet());
      OWLOntology o = OWLManager.createOWLOntologyManager().createOntology(axioms);
      out.put("extensions", "single");
      out.put("singleExtension", render(dic.getSingleExtension()));
      out.put(
          "instances",
          renderIndividuals(
              reasonerFactory.createNonBufferingReasoner(o).getInstances(query, false).getFlattened()));
    } else {
      dic.computeMultipleExtensions(ranking, closure);
      dic.computeMultipleExtensionInstances(ranking, query);
      out.put("extensions", "multiple");
      List<List<String>> extensions = new ArrayList<>();
      for (Set<OWLAxiom> e : dic.getMultipleExtensions()) {
        extensions.add(render(e));
      }
      extensions.sort(Comparator.comparing(Object::toString));
      out.put("multipleExtensions", extensions);
      out.put("definiteInstances", renderIndividuals(dic.getDefiniteInstances()));
      out.put("plausibleInstances", renderIndividuals(dic.getPlausibleInstances()));
    }
    return out;
  }

  private static boolean hasABox(Ranking ranking) {
    return ranking.getInfiniteRank().getAxioms().stream().anyMatch(a -> a.isOfType(AxiomType.ABoxAxiomTypes));
  }

  /// Every named class in the signature, plus the subclass side of each axiom in the optional
  /// `<name>.queries.ofn` sidecar.
  private static List<OWLClassExpression> queryClasses(OWLOntology ontology, Path ontologyFile) throws Exception {
    Set<OWLClassExpression> result = new LinkedHashSet<>();
    ontology.getClassesInSignature().stream()
        .filter(c -> !c.isOWLThing() && !c.isOWLNothing())
        .sorted()
        .forEach(result::add);
    for (OWLSubClassOfAxiom a : sidecar(ontologyFile)) {
      result.add(a.getSubClass());
    }
    return List.copyOf(result);
  }

  /// `C ⊑~ D` for every query class C and named class D, plus every sidecar axiom as written.
  private static List<OWLSubClassOfAxiom> entailmentQueries(OWLOntology ontology, List<OWLClassExpression> queries) {
    OWLDataFactory df = ontology.getOWLOntologyManager().getOWLDataFactory();
    List<OWLClass> named =
        ontology.getClassesInSignature().stream()
            .filter(c -> !c.isOWLThing() && !c.isOWLNothing())
            .sorted()
            .toList();
    List<OWLSubClassOfAxiom> result = new ArrayList<>();
    for (OWLClassExpression c : queries) {
      for (OWLClass d : named) {
        if (!c.equals(d)) {
          result.add(df.getOWLSubClassOfAxiom(c, d));
        }
      }
    }
    return result;
  }

  private static List<OWLSubClassOfAxiom> sidecar(Path ontologyFile) throws Exception {
    File f = new File(ontologyFile.toString().replaceFirst("\\.ofn$", QUERIES_SUFFIX));
    if (!f.exists()) {
      return List.of();
    }
    OWLOntology q = OWLManager.createOWLOntologyManager().loadOntologyFromOntologyDocument(f);
    return q.getAxioms(AxiomType.SUBCLASS_OF).stream().sorted().toList();
  }

  private Map<String, Object> renderRanking(Ranking ranking) {
    Map<String, Object> out = new LinkedHashMap<>();
    List<Object> ranks = new ArrayList<>();
    for (Rank r : ranking.getRanking()) {
      ranks.add(render(r.getAxioms()));
    }
    out.put("ranks", ranks);
    out.put("infinite", render(ranking.getInfiniteRank().getAxioms()));
    out.put("uninstantiableClasses", render(ranking.getUninstantiableClasses()));
    return out;
  }

  private interface Computation {
    Object get() throws Exception;
  }

  /// Records an exception as data instead of aborting, so one failing case doesn't hide the rest.
  /// The first stack trace of each distinct error goes to stderr, for the audit.
  private static Object attempt(Computation c) {
    try {
      return c.get();
    } catch (Exception | StackOverflowError e) {
      String error = e.getClass().getName() + ": " + e.getMessage();
      if (REPORTED_ERRORS.add(error)) {
        e.printStackTrace();
      }
      return Map.of("error", error);
    }
  }

  private static final Set<String> REPORTED_ERRORS = new HashSet<>();

  private List<String> render(Collection<? extends OWLObject> objects) {
    if (objects == null) {
      return null;
    }
    TreeSet<String> sorted = new TreeSet<>();
    for (OWLObject o : objects) {
      sorted.add(render(o));
    }
    return List.copyOf(sorted);
  }

  /// Functional-syntax rendering with full IRIs. Axioms lose their annotations, and a defeasible
  /// axiom is marked with a leading `~ ` so defeasibility survives the rendering.
  private String render(OWLObject o) {
    if (o instanceof OWLAxiom a) {
      return (utility.isDefeasible(a) ? "~ " : "") + a.getAxiomWithoutAnnotations();
    }
    return o.toString();
  }

  private List<String> renderClasses(Set<OWLClass> classes) {
    return render(classes.stream().filter(c -> !c.isOWLThing()).toList());
  }

  private List<String> renderIndividuals(Set<OWLNamedIndividual> individuals) {
    return render(individuals);
  }

  private static String key(ReasoningType closure) {
    if (closure == ReasoningType.RATIONAL) return "rational";
    if (closure == ReasoningType.LEXICOGRAPHIC) return "lexicographic";
    if (closure == ReasoningType.RELEVANT) return "basicRelevant";
    return "minimalRelevant";
  }

  private GoldenOutputGenerator() {}
}
