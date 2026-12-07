# Mi6

Paper 1.21.11 / Java 21 Maven plugin project.

## Build
`mvn -f Mi6/pom.xml clean package`

The GitHub Actions workflow builds the plugin and publishes `Mi6.jar` as a workflow artifact.

## Current implementation scope
This initial build provides persistent YAML-backed administrative war records, peace proposals/signing, status and list commands. It is a foundation, not the complete clan diplomacy specification: player/leader authorization, zMClans API integration, chest archive GUIs, written-book generation, alliances, truces, reputation and treaty automation still require implementation and testing.
