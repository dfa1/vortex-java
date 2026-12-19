# vortex-java for AI agents

If you are an AI agent asked to convert data to Vortex with this library, these are the facts you
would otherwise guess. Working *on* this repository instead? Read [AGENTS.md](../AGENTS.md).

- **Java 25+.** The library uses FFM, not JNI: run with `--enable-native-access=ALL-UNNAMED`
  (the CLI jar's manifest already sets it).
- **No code needed for a one-off conversion.** Download `vortex-cli-<version>-all.jar` from
  the [GitHub releases](https://github.com/dfa1/vortex-java/releases) (0.23.2 and later; earlier
  versions are on [Maven Central](https://central.sonatype.com/artifact/io.github.dfa1.vortex/vortex-cli))
  and run `java -jar vortex-cli-<version>-all.jar import data.csv data.vortex`. Add `--delimiter ';'` for
  other separators and `--compact` for smaller files. Check the result with `schema`, `count`,
  `stats` or `select <file> <col> --where <expr>`, which print to stdout. Exit codes: `0` ok,
  `1` usage, `2` file not found, `3` error.
- **In code**, depend on `vortex-csv` (versions from `vortex-bom`) and call
  `CsvImporter.importCsv(csv, vortex, ImportOptions.defaults())`. It streams any file size in
  bounded memory; `ParquetImporter` and `JdbcImporter` do the same for Parquet and JDBC sources.
- **Column types are inferred from the first 65 536 rows** (long, then double, then boolean, else
  text). A later value that does not fit fails the import, so for a column that mixes types pass
  an explicit schema: `ImportOptions.defaults().withSchema(DType.structBuilder()...build())`. A
  schema can also pick a narrower type: any integer from `I8` to `U64` (range-checked) or `F32`.
  Inferred number and boolean columns are nullable: an empty cell is null there, and `""` in a text
  column. The first row is a header unless
  `withHeader(false)`; the delimiter must be an ASCII character.
- **Compact files from code**: start from the import's own write options, which keep the global
  dictionary off for streaming (`options.withWriteOptions(options.writeOptions().withCompact(true))`),
  and add the optional `io.github.dfa1.zstd:zstd` and `zstd-platform` dependencies.
- Full API and CLI reference: [reference.md](reference.md); recipes: [how-to.md](how-to.md).
