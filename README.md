# Auto Ontology Taxi exporter

Exports an [NVIDIA Auto Ontology](https://github.com/NVIDIA/auto-ontology) ontology as [Taxi](https://taxilang.org)
packages: semantic types for the business terms Auto Ontology found and people certified, and the bindings
[Orbital](https://orbitalhq.com) needs to query the databases they came from.

It also goes the other way: `ao-to-taxi taxi-to-ao` writes a Taxi project's concepts as an Auto Ontology reference
ontology (see [Taxi to Auto Ontology](#taxi-to-auto-ontology)).

It ships as a command, `ao-to-taxi`, built as a native binary (GraalVM) so it runs without Java, and as a library.

## Output

| Package | Holds | TaxiHub |
| --- | --- | --- |
| annotations | `lang.taxi.formats.autoontology`: `Concept`, `Draft`, `Uncatalogued` | yes, published once and depended on |
| vocabulary | semantic types and enums | yes |
| bindings | `@Table` models, `@DatabaseService` services, SQL attributes as `@SqlQuery` operations | no: uses Orbital's JDBC annotations |

`packaging: split` (default) writes vocabulary and bindings as two packages, bindings depending on vocabulary;
`packaging: single` writes them as one, which then can't go on TaxiHub (the report says so).

A column a person certified as a member of a Taxi concept (see
[Reusing an existing Taxi vocabulary](#reusing-an-existing-taxi-vocabulary)) is typed with that member's type, and gets
no vocabulary type. A model whose term is certified as a concept is written `model X satisfies <concept>`. The bindings
then depend on the Taxi package the concepts come from.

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
certification), and `POST /api/model/export`. Once the export carries certification, the per-term calls can go. It
also reads the reference ontologies (`GET /api/reference-ontologies` and each one's terms), to know what each matched
concept needs. An Auto Ontology without those routes answers 404, which is read as having none.

### Reusing an existing Taxi vocabulary

When you already have Taxi concepts, Auto Ontology can map your databases onto them, and the export then uses your types
instead of making new ones:

1. `ao-to-taxi taxi-to-ao --project my-concepts/ --url ...` loads the concepts into Auto Ontology as a reference ontology.
2. Auto Ontology suggests which of its terms and columns match which concepts and members. A person certifies or rejects
   each one.
3. `ao-to-taxi --url ...` exports as usual. Only certified matches count; suggested ones are counted in a note.

A certified column is typed with the member's type (`acme.party.CustomerId`), referred to by its full name and never
redeclared. A certified term's model is written `satisfies` the concept, but only when Taxi would accept it: every
required member has exactly one certified column that can't be empty, and no single-valued member has two. Otherwise
the model is written without `satisfies`, with a warning naming what's missing. If the reference ontology wasn't read,
`satisfies` is written unchecked, with a note. A warning also flags a column whose SQL type doesn't match the member's
datatype.

The generator still compiles what it writes without your Taxi project: it declares the concepts and member types it
refers to from the reference ontology, only for that check, and leaves them out of the output.

The profile and a match can't both say what type a column is. A column in `identities`, `pinned` or a code list that is
also certified as a member is refused, naming both: take it out of the profile, or reject the match. To key a SQL
attribute by a certified type, name it in full in `sqlAttributeKeys` (`acme.party.CustomerId`).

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

## Taxi to Auto Ontology

```bash
export AO_API_KEY=...       # needed for --url
ao-to-taxi taxi-to-ao --project acme-concepts/ --output reference-ontology.yaml --url https://ao.example.com
```

It reads the Taxi project in `--project` (the directory holding its `taxi.conf`), with its dependencies, and writes its
concepts as a reference ontology: to the `--output` file, into Auto Ontology at `--url`, or both. Auto Ontology then
matches the terms it finds to it.

- Each concept is a term. Its attributes are all its members, its own and those it inherits, as Auto Ontology has no
  hierarchy; the description says what it's a kind of ("A kind of Party.").
- Each member is an attribute, required for `T` and `T[]` (Taxi needs at least one value for `T[]`), not for `T?`. A
  `T[]` member's datatype ends with `[]` (`integer[]`), so the export can tell it from `T`. Its id is the concept and member type, as Taxi
  writes a concept member (`acme.party.Customer::acme.party.CustomerId`), because Auto Ontology needs every id in an
  ontology to be unique and a type is often a member of several concepts. Its datatype is a SQL type name, as Auto
  Ontology's are (`text`, `integer`, `numeric`, `date`...). An enum's values go in its description.
- Names come from the Taxi names: `LegalEntity` is "Legal Entity".
- The ontology's name and version are the package's, from `taxi.conf`.

Only the project's own concepts are written, not its dependencies'. Relationships, members that are concepts, and
semantic types in no concept can't go in a reference ontology: they're left out, and listed on stderr. It refuses when
two concepts would get the same term name, or two members of a concept the same attribute name.

`--url` posts to `POST /api/model/import?replace=false`, so Auto Ontology adds the terms and attributes it doesn't
have, and leaves those it has as they are. To load a changed project, add `--replace`: Auto Ontology then updates what
changed, and removes what the project no longer has, with any matches to it (the summary counts the certified ones).

As a library:

```kotlin
val result = ReferenceOntologyGenerator().generate(Path.of("acme-concepts"))
result.ontology.toYaml()   // the document Auto Ontology imports
result.messages            // what was left out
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
./mvnw install -DskipTests -Djacoco.skip=true   # the coverage check needs the tests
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
- `test-fixtures/acme-concepts` is a second example: a Taxi project of the same company's concepts (parties and customers,
  invoices, sales representatives), and the reference ontology `taxi-to-ao` writes from it (`expected/`).
  `AcmeConceptsExampleSpec` checks it writes exactly that; rewrite it with
  `./mvnw test -pl ao-to-taxi-generator -Dtest=AcmeConceptsExampleSpec -Dao2taxi.updateExpected=true`.
- `test-fixtures/acme-matched` is the round trip: the Acme snapshot with the acme-concepts reference ontology and
  certified, suggested and rejected matches to it (`ao-snapshot.json`), and the packages written from it with
  `ao-to-taxi-generator/src/test/resources/acme-matched-profile.conf` (`expected/`). `AcmeMatchedExampleSpec` compiles
  them with the acme-concepts project, asks Taxi which models satisfy which concepts, and checks it writes exactly
  `expected/`; rewrite it with `-Dtest=AcmeMatchedExampleSpec -Dao2taxi.updateExpected=true`.
- `CliSpec` and `TaxiToAoSpec` run the commands in-process against a stand-in for Auto Ontology's API serving the
  example's snapshot and taking imports, and `CliSmokeIT` runs the built jar (and native binary, with `-Pnative`) as a
  process against the same stand-in.

`./mvnw verify` fails below 90% line coverage.

## License

Apache 2.0: see `LICENSE`.
