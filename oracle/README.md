# Legacy oracle

This folder records what the legacy DIP code computes, so the rewrite can be compared against it.

- `corpus/` holds small hand-written ontologies in OWL functional syntax. A defeasible axiom carries the annotation `<http://cair.za.net/defeasible> "true"^^xsd:boolean`. An optional `<name>.queries.ofn` file next to an ontology adds query class expressions: the subclass side of each `SubClassOf` axiom in it.
- `golden/` holds one JSON file per ontology: the ranking, consistency, and for every query class expression and every closure, the strict and typical superclasses and (if the ontology has an ABox) the instances. It also holds the `isEntailed` answers for `C ⊑~ D` with D a named class.
- `src/` holds two programs. `GoldenOutputGenerator` writes `golden/`; it calls the legacy classes in the same order the Protégé plugin does. `LegacyCaseRunner` asks the legacy code every question in a test-cases folder and writes `legacy-vs-expected.txt`: one line per check, saying whether the legacy answer agrees with the expected one.
- `legacy-vs-expected.txt` is the evidence for the audit of the legacy code. The test cases, the specification and the audit live in the new DIP repository.

A golden file describes **legacy behaviour, bugs included**. It is not a statement of what is correct. When a call throws, the file records `{"error": ...}` instead of a result.

## Regenerating

You need JDK 25 on `JAVA_HOME` and Maven.

```sh
bash oracle/run.sh <path-to-test-cases>
```

The run uses HermiT 1.3.8.413, the OWLAPI 4 build that matches Protégé 5.0. The legacy code prints a lot to stdout, so redirect it if you want quiet output. The first stack trace of each distinct legacy error goes to stderr.
