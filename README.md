# ao-to-taxi

Exports an NVIDIA Auto Ontology ontology as Taxi packages. The Kotlin rewrite of the spike's `tools/ao2taxi.py`, built
to ship as a native binary (GraalVM) so users don't need Java. Modelled on taxi-lang's `rdf-to-taxi`
(`taxi import rdf`): a library with an import profile, and a thin command, so it can later fold into `taxi import`.

## Output

| Package | Holds | TaxiHub |
| --- | --- | --- |
| annotations | `lang.taxi.formats.autoontology`: `Concept`, `Draft`, `Uncatalogued` | yes, published once and depended on |
| vocabulary | semantic types and enums | yes |
| bindings | `@Table` models, `@DatabaseService` services, metrics as `@SqlQuery` operations | no: uses Orbital's JDBC annotations |

`packaging: split` (default) writes vocabulary and bindings as two packages, bindings depending on vocabulary;
`packaging: single` writes them as one, which then can't go on TaxiHub (the report says so).

## Build

```bash
./mvnw verify          # Java 21
```

Needs Taxi `1.75.0-SNAPSHOT` with the SchemaWriter fixes from taxi-lang branch
`fix/schema-writer-lenient-quotes-docs`, installed locally until it's released:

```bash
cd taxi-lang && git checkout fix/schema-writer-lenient-quotes-docs && ./mvnw -s mvn-settings.xml install -pl compiler -am -DskipTests
```

## Use

```bash
export AO_API_KEY=...       # an Auto Ontology API token
java -jar ao-to-taxi-cli/target/ao-to-taxi.jar \
   --url https://ao.example.com --profile ao-import.conf --output generated/ \
   --save-snapshot snapshot.json   # optional: keep what was read, to rerun with --snapshot instead of --url
```

It writes one directory per package (`taxi.conf` and `src/`), replacing a previous export of the same package so
nothing dropped from Auto Ontology is left behind; it won't touch a directory holding anything else. Review the diff
and commit it: a renamed column in the source database removes a type, which is a breaking change someone should
approve. Warnings (metrics it couldn't publish) and notes (keys it inferred) go to stderr.

`--url` is the address people open Auto Ontology at in a browser: its web front end checks the `x-api-key` token,
not the API server behind it.

`./mvnw -Pnative package` builds `ao-to-taxi-cli/target/ao-to-taxi`, a native binary that needs no Java. **It hasn't
been built, and won't run yet:** there's no reachability metadata, and jcommander, Jackson's Kotlin data classes and
the `orbital-jdbc.taxi` resource all need it. Generate it with GraalVM's tracing agent over `CliSpec`, as taxi-cli
did for its own (`META-INF/native-image`). That repeats taxi-cli's work, which is one argument for adding this to
`taxi` as a command rather than shipping a second binary.

It reads Auto Ontology 1.3.0's API: the terms, each term's detail and attributes (the model export leaves out
certification), and `POST /api/model/export`. Once the export carries certification, the per-term calls can go.

As a library:

```kotlin
val result = AutoOntologyTaxiGenerator(ImportProfile.load(Path.of("ao-import.conf"))).generate(AutoOntologySnapshot.read(Path.of("snapshot.json")))
result.packages   // annotations, vocabulary, bindings: name, version, dependencies, taxiConf, sources
result.messages   // warnings and notes
```

The profile holds what Auto Ontology has no field for (the spike's `bindings/crosswalk.json`): shared identities,
pinned names, code lists and their mappings, each metric's grain, the Orbital connection per database, and the
packaging. See `ImportProfile` for every setting, and `src/test/resources/acme-profile.conf` for the spike's crosswalk
written as one.

The generator refuses, rather than guesses, when two different columns would get the same type name: it names them
and asks for a `pinned` name or an `identities` entry.

## Tests

`SpikeParitySpec` generates from the spike's last snapshot with its crosswalk and checks the result says what the
Python exporter's committed packages say (types, base types, drafts, enums and synonyms, models, keys, table
operations, metric SQL), and that the spike's hand-written `acme-sources` and `acme-questions` still compile against
it. `CliSpec` runs the command against a stand-in for Auto Ontology's API serving that snapshot. `./mvnw verify`
fails below 90% line coverage.

## Status: phase 0 (can Taxi's SchemaWriter write what the spike emits?)

`SchemaWriterRoundTripSpec` compiles the spike's committed packages (`../packages`), writes them back with
`SchemaWriter` (Taxi 1.74.0), recompiles and compares. Orbital's JDBC annotations are stubbed from Orbital's
`JdbcConnectorTaxi.kt` (`orbital-jdbc.taxi`, which the generator also compiles its bindings against).

Survives the round trip: every type, enum synonyms, annotations with arguments on types and fields, services, `table`
operations and `@SqlQuery`.

Three gaps were found against Taxi 1.74.0; all are fixed, and the spec now passes in full:

1. **`lenient` was dropped.** Fixed in SchemaWriter (taxi-lang branch above).
2. **Multi-line docs gained indentation** on every round trip. Already fixed on taxi-lang `develop`.
3. **Annotation strings weren't quoted for their content**, so a value holding `"` was written as invalid Taxi. Taxi
   strings don't process backslash escapes; SchemaWriter now picks `"`, `'` or `"""` from the content (taxi-lang
   branch above). Metric SQL needs this.
