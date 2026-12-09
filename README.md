# ao-to-taxi

Exports an NVIDIA Auto Ontology ontology as Taxi packages. The Kotlin rewrite of the spike's `tools/ao2taxi.py`, built
to ship as a native binary (GraalVM) so users don't need Java. Modelled on taxi-lang's `rdf-to-taxi`
(`taxi import rdf`): an import profile, a name lock and an import report, so it can later fold into `taxi import`.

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
./mvnw verify          # Java 21; depends on Taxi 1.74.0 from https://repo.orbitalhq.com/release
```

## Status: phase 0 (can Taxi's SchemaWriter write what the spike emits?)

`SchemaWriterRoundTripSpec` compiles the spike's committed packages (`../packages`), writes them back with
`SchemaWriter` (Taxi 1.74.0), recompiles and compares. Orbital's JDBC annotations are stubbed from Orbital's
`JdbcConnectorTaxi.kt` (`src/test/resources/stubs/orbital-jdbc.taxi`).

Survives the round trip: every type, enum synonyms, annotations with arguments on types and fields, services, `table`
operations and `@SqlQuery`.

Gaps, each a disabled test naming the gap; all three are SchemaWriter fixes in taxi-lang (still present on `main`):

1. **`lenient` is dropped.** `EnumType.isLenient` is never written. The value-mapping enums need it.
2. **Multi-line docs drift.** Continuation lines in `[[ ]]` gain indentation on every round trip, so output isn't
   stable across runs.
3. **Annotation strings aren't quoted for their content.** A value holding `"` is written as invalid Taxi. Taxi
   string literals don't process backslash escapes, but triple-quoted literals hold both quote kinds (tested), so the
   writer should pick `"`, `'` or `"""` from the content. Metric SQL needs this.
