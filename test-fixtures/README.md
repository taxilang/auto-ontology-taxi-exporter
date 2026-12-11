# Test fixtures

From the Python spike this exporter replaces, which exported an Auto Ontology instance's terms as Taxi for a
fictional company, Acme, with a CRM and a billing database.

- `ao-snapshot.json`: what the spike read from Auto Ontology's API after its last run (terms, their attributes and
  certification, and the model export). Customer email addresses in its sample values are replaced with
  `example.com` ones.
- `spike-packages/`: the Taxi packages from the same run.
  - `acme-ontology` (the vocabulary) and `acme-warehouse` (the database bindings) are what the spike's exporter
    wrote. `SpikeParitySpec` checks this exporter says the same, and `SchemaWriterRoundTripSpec` round-trips them.
  - `acme-sources` and `acme-questions` were written by hand against them. `SpikeParitySpec` checks they still
    compile against what this exporter writes.

`ao-to-taxi-generator/src/test/resources/acme-profile.conf` is the spike's mappings (its `crosswalk.json`) written as
a profile.
