# Lint bridge

Runs lint's own command-line flow on one Kotlin file and keeps its compiler environment between runs. Different environments run in parallel, and each serves one request at a time.

`PooledMain` sits in lint's package so that it can extend lint's package-private client. It hands lint the file's content from memory and keeps the environment alive. Argument parsing, detectors, configuration, suppression and reporting stay lint's. The worker writes a one-file project for each run and reads lint's report. Java files are not covered.

## Protocol

The bridge implements `LintProtocol` from [bridge-protocol](../bridge-protocol/README.md), which documents the request and the reply. The worker rejects a reply that says lint did not analyze the content it was given.

The compiler helpers this bridge shares with detekt are in [bridge-shared](../bridge-shared/README.md).
