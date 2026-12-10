# ao-to-taxi

Exports an NVIDIA Auto Ontology ontology as Taxi packages. The Kotlin rewrite of the spike's `tools/ao2taxi.py`, built
to ship as a native binary (GraalVM) so users don't need Java. Modelled on taxi-lang's `rdf-to-taxi`
(`taxi import rdf`): a library with an import profile, and a thin command, so it can later fold into `taxi import`.

## Output

| Package | Holds | TaxiHub |
| --- | --- | --- |
| annotations | `lang.taxi.formats.autoontology`: `Concept`, `Draft`, `Uncatalogued` | yes, published once and depended on |
| vocabulary | semantic types and enums | yes |
| bindings | `@Table` models, `@DatabaseService` services, SQL attributes as `@SqlQuery` operations | no: uses Orbital's JDBC annotations |

`packaging: split` (default) writes vocabulary and bindings as two packages, bindings depending on vocabulary;
`packaging: single` writes them as one, which then can't go on TaxiHub (the report says so).

## Build

```bash
./mvnw verify          # Java 21
```

Needs Taxi `1.75.0-SNAPSHOT`, for the SchemaWriter fixes from taxi-lang!735. Maven fetches it from
`repo.orbitalhq.com/snapshot`, which taxi-lang's `develop` builds publish to.

CI (`.gitlab-ci.yml` at the repo root) runs `verify` on every MR, and builds the native binary for Linux and runs the
smoke tests against it, keeping the binary as a job artifact. There is no macOS build yet: GitLab's hosted macOS
runners aren't available to the vyne group.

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
approve. Warnings (SQL attributes it couldn't publish) and notes (keys it inferred) go to stderr.

`--url` is the address people open Auto Ontology at in a browser: its web front end checks the `x-api-key` token,
not the API server behind it.

`./mvnw -Pnative verify` builds `ao-to-taxi-cli/target/ao-to-taxi`, a native binary that needs no Java, and runs
the smoke tests (`CliSmokeIT`) against it as well as against the jar. Needs a GraalVM JDK as `JAVA_HOME`.

The native binary can fail where the jar works: jcommander, Jackson's Kotlin data classes and the `orbital-jdbc.taxi`
resource are all reached by reflection or as resources, which the native build only includes if
`ao-to-taxi-cli/src/main/resources/META-INF/native-image/org.taxilang/ao-to-taxi-cli/reachability-metadata.json`
lists them. That file was recorded by GraalVM's tracing agent while the smoke tests ran the jar. When a change
reaches something new (a new option, a new type Jackson reads), the native smoke tests fail; record it again with:

```bash
./mvnw install -DskipTests
cd ao-to-taxi-cli
rm -rf target/agent && ../mvnw verify -Dao2taxi.agentOutput=$PWD/target/agent    # with GraalVM as JAVA_HOME
cp target/agent/reachability-metadata.json src/main/resources/META-INF/native-image/org.taxilang/ao-to-taxi-cli/
```

Every new option gets a smoke test, so the agent sees it. Keeping this metadata repeats work taxi-cli already does,
which is one argument for adding this to `taxi` as a command rather than shipping a second binary.

It reads Auto Ontology 1.3.0's API: the terms, each term's detail and attributes (the model export leaves out
certification), and `POST /api/model/export`. Once the export carries certification, the per-term calls can go.

As a library:

```kotlin
val result = AutoOntologyTaxiGenerator(ImportProfile.load(Path.of("ao-import.conf"))).generate(AutoOntologySnapshot.read(Path.of("snapshot.json")))
result.packages   // annotations, vocabulary, bindings: name, version, dependencies, taxiConf, sources
result.messages   // warnings and notes
```

The profile holds what Auto Ontology has no field for (the spike's `bindings/crosswalk.json`): shared identities,
pinned names, code lists and their mappings, the key each SQL attribute is looked up by, the Orbital connection per database, and the
packaging. See `ImportProfile` for every setting, and `src/test/resources/acme-profile.conf` for the spike's crosswalk
written as one.

The generator refuses, rather than guesses, when two different columns would get the same type name: it names them
and asks for a `pinned` name or an `identities` entry.

## Tests

`SpikeParitySpec` generates from the spike's last snapshot with its crosswalk and checks the result says what the
Python exporter's committed packages say (types, base types, drafts, enums and synonyms, models, keys, table
operations, SQL attribute queries), and that the spike's hand-written `acme-sources` and `acme-questions` still compile against
it. `CliSpec` runs the command against a stand-in for Auto Ontology's API serving that snapshot, and `CliSmokeIT`
runs the built jar (and native binary, with `-Pnative`) as a process against the same stand-in. `./mvnw verify`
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
   branch above). SQL attribute queries need this.
