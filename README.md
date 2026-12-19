# vortex-java

[![CI](https://github.com/dfa1/vortex-java/actions/workflows/ci.yml/badge.svg?branch=main&event=push)](https://github.com/dfa1/vortex-java/actions/workflows/ci.yml?query=branch%3Amain+event%3Apush)
[![Daily](https://github.com/dfa1/vortex-java/actions/workflows/ci.yml/badge.svg?event=schedule)](https://github.com/dfa1/vortex-java/actions/workflows/ci.yml?query=event%3Aschedule)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=dfa1_vortex-java&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=dfa1_vortex-java)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=dfa1_vortex-java&metric=coverage)](https://sonarcloud.io/summary/new_code?id=dfa1_vortex-java)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.dfa1.vortex/vortex-reader.svg)](https://central.sonatype.com/artifact/io.github.dfa1.vortex/vortex-reader)
[![Rust parity](https://img.shields.io/badge/dynamic/xml?url=https%3A%2F%2Fraw.githubusercontent.com%2Fdfa1%2Fvortex-java%2Fmain%2Fpom.xml&query=%2F%2F*%5Blocal-name()%3D%27vortex-jni.version%27%5D&label=Rust%20parity&prefix=v&color=orange)](docs/compatibility.md)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/license/Apache-2.0)

Read and write [Vortex](https://github.com/vortex-data/vortex) files from plain Java. Vortex is a
columnar file format built for fast scans and random access, picking a compression per column.

## Features

- **100% Java.** No JNI, no native binaries, no `sun.misc.Unsafe`: runs on any platform with a JDK 25+.
- **Zero-copy reads.** Files are memory-mapped and decoded in place through the FFM API.
- **Small footprint.** The reader is about 800 KB with no other required dependencies; `vortex-jni` is
  a 75 MB jar plus Arrow, Netty and Guava.
- **Read and write.** The writer compresses each column with Rust's cascading encoding selection, and
  the Rust reference reads the files it writes.
- **Selective scans.** Column projection, filters pruned with zone maps, row ranges and limits.
- **Remote files.** Read over HTTP Range requests (an S3 bucket, or any server that answers them),
  fetching only the columns a scan needs.
- **Interoperability.** Import from CSV, Parquet and JDBC sources; export to CSV and Parquet; exchange
  Apache Arrow streams.
- **SQL.** An Apache Calcite adapter with projection, filter, aggregate and sort push-down, and a JDBC
  driver for IntelliJ, DBeaver and other SQL tools.
- **CLI.** Convert, query and inspect files: schema, stats, encoding tree, a terminal UI and a
  browser view.
- **Extensible.** Plug in custom encodings, layouts and extension types through builder registries.
- **Rust parity.** Tested against the Rust reference in both directions, and on 398 real-world
  [Raincloud](docs/compatibility.md#real-world-conformance-the-raincloud-corpus) datasets, each
  matching its Parquet copy value for value.
- **Hardened and observable.** Fuzzed against malformed input, which fails with `VortexException`;
  JFR events for opens, range requests, decodes and encoder choices.

## Start here

| I want to…                                        | Go to                                                                                   |
|---------------------------------------------------|-----------------------------------------------------------------------------------------|
| Add the dependency, write and read my first file  | [Tutorial](docs/tutorial.md)                                                            |
| Convert CSV, Parquet or a JDBC source             | [How-to](docs/how-to.md#convert-csv-to-vortex)                                          |
| Query `.vortex` files from IntelliJ or DBeaver    | [How-to: SQL tools](docs/how-to.md#query-vortex-files-from-an-sql-tool-intellij-dbeaver) |
| Exchange data with Apache Arrow                   | [How-to: Arrow](docs/how-to.md#exchange-data-with-apache-arrow)                         |
| Look up an API, CLI command or operator           | [Reference](docs/reference.md)                                                          |
| Know why pure Java, and how it compares to JNI    | [Explanation](docs/explanation.md#why-pure-java-instead-of-jni)                         |
| Convert data as an AI agent                       | [docs/ai-agents.md](docs/ai-agents.md)                                                  |
| Contribute, or work on this repo as an AI agent   | [CONTRIBUTING.md](CONTRIBUTING.md), [AGENTS.md](AGENTS.md)                              |

## Documentation

Docs follow the [Diátaxis](https://diataxis.fr/) framework.

| Document                                       | Mode        | Contents                                                                |
|------------------------------------------------|-------------|-------------------------------------------------------------------------|
| [docs/tutorial.md](docs/tutorial.md)           | Tutorial    | Step-by-step: write and read your first Vortex file                     |
| [docs/how-to.md](docs/how-to.md)               | How-to      | Recipes: count rows, convert Parquet, filter, project, custom encodings |
| [docs/reference.md](docs/reference.md)         | Reference   | API surface, CLI subcommands, operator tables, file-format trailer      |
| [docs/compatibility.md](docs/compatibility.md) | Reference   | Encoding support table, S3 fixture status                               |
| [docs/explanation.md](docs/explanation.md)     | Explanation | Design rationale, memory model, benchmarks                              |
| [docs/testing.md](docs/testing.md)             | Explanation | Test strategy: layers, counts per module, what each layer verifies      |
| [docs/ai-agents.md](docs/ai-agents.md)         | How-to      | Facts an AI agent needs to convert data to Vortex with this library     |

## Contributing

Forks welcome: build with `./mvnw verify` on Java 25+, and see [CONTRIBUTING.md](CONTRIBUTING.md).
Try a [`good first issue`](https://github.com/dfa1/vortex-java/labels/good%20first%20issue); questions
go to [Discussions](https://github.com/dfa1/vortex-java/discussions).

This project uses [Claude Code](https://claude.ai/code) for implementation work.
Architecture, API design, and all decisions are human-driven.

## References

- [vortex.dev](https://vortex.dev) — the Vortex project's website
- [Vortex: A Columnar File Format for GPU Streaming](https://www.infoq.com/presentations/vortex-columnar-file-format-gpu-streaming/) — InfoQ presentation
- [Vortex: One Format for Any Shape](https://spiraldb.com/blog/vortex-one-format-for-any-shape) — SpiralDB blog post
- [BtrBlocks: The Compressor Behind Vortex](https://vortex.dev/blog/btrblocks-compressor) — the cascading, cost-based encoding selection this project's own cascading compressor is modeled on
- [A Tour of the Vortex Columnar Format with vortex-java](https://dfa1.github.io/articles/vortex-on-a-real-dataset.html) — walkthrough of the format on a real dataset

### Other Vortex implementations

| Project                                                             | Language | Notes                                   |
|---------------------------------------------------------------------|----------|-----------------------------------------|
| [vortex-data/vortex](https://github.com/vortex-data/vortex)         | Rust     | Reference implementation + JNI bindings |
| [LaurieRhodes/vortex-go](https://github.com/LaurieRhodes/vortex-go) | Go       | Pure-language port                      |
| [Evariops/Vorticity](https://github.com/Evariops/Vorticity)         | C#       | Pure .NET, dependency-free              |

## Acknowledgments

<a href="https://www.yourkit.com/java/profiler/"><img src="https://www.yourkit.com/images/yklogo.png" alt="YourKit" width="120"></a>

YourKit supports open source projects with innovative and intelligent tools
for monitoring and profiling Java and .NET applications.
YourKit is the creator of [YourKit Java Profiler](https://www.yourkit.com/java/profiler/),
[YourKit .NET Profiler](https://www.yourkit.com/dotnet-profiler/),
and [YourKit YouMonitor](https://www.yourkit.com/youmonitor/).
