# Auto Ontology Taxi exporter

Exports an [NVIDIA Auto Ontology](https://github.com/NVIDIA/auto-ontology) ontology as [Taxi](https://taxilang.org)
packages: semantic types for the business terms Auto Ontology found and people certified, and the bindings
[Orbital](https://orbitalhq.com) needs to query the databases they came from.

It ships as a command, `ao-to-taxi`, built as a native binary (GraalVM) so it runs without Java, and as a library.

## Output

| Package | Holds | TaxiHub |
| --- | --- | --- |
| annotations | `lang.taxi.formats.autoontology`: `Concept`, `Draft`, `Uncatalogued` | yes, published once and depended on |
| vocabulary | semantic types and enums | yes |
| bindings | `@Table` models, `@DatabaseService` services, SQL attributes as `@SqlQuery` operations | no: uses Orbital's JDBC annotations |

`packaging: split` (default) writes vocabulary and bindings as two packages, bindings depending on vocabulary;
`packaging: single` writes them as one, which then can't go on TaxiHub (the report says so).

## Install

Download the archive for your platform from the
[releases](https://github.com/taxilang/auto-ontology-taxi-exporter/releases) page, and put `ao-to-taxi` on your `PATH`:
Linux (x86_64, aarch64), macOS (Apple silicon, Intel), Windows (x86_64), or the jar for anything with Java 21.
`checksums.txt` lists each file's SHA-256.

The macOS binaries aren't signed, so macOS blocks one downloaded with a browser. Clear that with
`xattr -d com.apple.quarantine ao-to-taxi`.

## Use

```bash
export AO_API_KEY=...       # an Auto Ontology API token
ao-to-taxi --url https://ao.example.com --profile ao-import.conf --output generated/ \
   --save-snapshot snapshot.json   # optional: keep what was read, to rerun with --snapshot instead of --url
```

(Or `java -jar ao-to-taxi-cli/target/ao-to-taxi.jar ...`.)

It writes one directory per package (`taxi.conf` and `src/`), replacing a previous export of the same package so
nothing dropped from Auto Ontology is left behind; it won't touch a directory holding anything else. Review the diff
and commit it: a renamed column in the source database removes a type, which is a breaking change someone should
approve. Warnings (SQL attributes it couldn't publish) and notes (keys it inferred) go to stderr.

`--url` is the address people open Auto Ontology at in a browser: its web front end checks the `x-api-key` token,
not the API server behind it.

It reads Auto Ontology 1.3.0's API: the terms, each term's detail and attributes (the model export leaves out
certification), and `POST /api/model/export`. Once the export carries certification, the per-term calls can go.

### The profile

The profile (HOCON) holds what Auto Ontology has no field for: shared identities, pinned names, code lists and their
mappings, the key each SQL attribute is looked up by, the Orbital connection per database, and the packaging. See
`ImportProfile` for every setting, and `ao-to-taxi-generator/src/test/resources/acme-profile.conf` for an example.

The generator refuses, rather than guesses, when two different columns would get the same type name: it names them
and asks for a `pinned` name or an `identities` entry.

### As a library

```kotlin
val result = AutoOntologyTaxiGenerator(ImportProfile.load(Path.of("ao-import.conf"))).generate(AutoOntologySnapshot.read(Path.of("snapshot.json")))
result.packages   // annotations, vocabulary, bindings: name, version, dependencies, taxiConf, sources
result.messages   // warnings and notes
```

## Build

```bash
./mvnw verify          # Java 21
./mvnw -Pnative verify # also the native binary, ao-to-taxi-cli/target/ao-to-taxi. Needs a GraalVM JDK as JAVA_HOME
```

Needs Taxi `1.75.0-SNAPSHOT`, for SchemaWriter fixes
([taxi-lang!735](https://gitlab.com/taxi-lang/taxi-lang/-/merge_requests/735)). Maven fetches it from
`repo.orbitalhq.com/snapshot`, which taxi-lang's `develop` builds publish to.

CI (`.github/workflows/build.yml`) runs `verify` on every pull request, and builds the native binary and runs the
smoke tests against it: on Linux for pull requests, on Linux and macOS on `main`, and on all five platforms for a
release tag or a manual run (Actions → Build → Run workflow). Each native build keeps its binary as a workflow artifact.

To release, push a tag: `git tag v0.0.2 && git push origin v0.0.2`. Once every platform passes, the `release` job
publishes a GitHub release with an archive per platform, the jar and `checksums.txt`.

### The native binary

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

Every new option gets a smoke test, so the agent sees it.

## Tests

`test-fixtures/acme` is an example: an Auto Ontology snapshot of a fictional company, Acme, with a CRM and a billing
database (`ao-snapshot.json`), and the packages the exporter writes from it with
`ao-to-taxi-generator/src/test/resources/acme-profile.conf` (`expected/`).

- `AcmeExampleSpec` exports the example and checks it writes exactly `expected/`. When a change alters the output on
  purpose, rewrite it with `./mvnw test -pl ao-to-taxi-generator -Dtest=AcmeExampleSpec -Dao2taxi.updateExpected=true`
  and review the diff.
- `SchemaWriterRoundTripSpec` checks Taxi's `SchemaWriter`, which writes the packages, keeps everything in them
  (lenient enums with synonyms, annotations with arguments, `table` operations, `@SqlQuery` with both kinds of quote in
  its SQL). Orbital's JDBC annotations are stubbed from Orbital's `JdbcConnectorTaxi.kt` (`orbital-jdbc.taxi`, which
  the generator also compiles its bindings against).
- `CliSpec` runs the command in-process against a stand-in for Auto Ontology's API serving the example's snapshot, and
  `CliSmokeIT` runs the built jar (and native binary, with `-Pnative`) as a process against the same stand-in.

`./mvnw verify` fails below 90% line coverage.

## License

Apache 2.0: see `LICENSE`.
