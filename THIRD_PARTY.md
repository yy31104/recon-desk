# Attribution and third-party material

Recon Desk is copyright (c) 2026 Yi Yang and uses the [MIT License](LICENSE). Each notice below applies to its respective material.

* The four synthetic LedgerOps fixtures come from **LedgerOps v1.3.1**, copyright 2026 Yi Yang. Their [MIT licence](fixtures/ledgerops/LICENSE), [source attribution and capture notes](fixtures/ledgerops/README.md), [capture script](fixtures/ledgerops/capture.py) and [byte hashes](fixtures/ledgerops/SHA256SUMS) are included.
* The Apache Maven Wrapper 3.3.4 scripts [mvnw](mvnw) and [mvnw.cmd](mvnw.cmd) retain their original Apache Software Foundation headers. See the [Apache License 2.0](third-party/apache-2.0.txt). The wrapper fetches the Maven distribution specified in [its configuration](.mvn/wrapper/maven-wrapper.properties). Java libraries are resolved from [the POM](pom.xml).
* The Angular production build produces [bundled library notices](third-party/angular-bundle.txt). [IBM Plex Sans](third-party/ibm-plex-sans.txt) and [IBM Plex Mono](third-party/ibm-plex-mono.txt) use the SIL Open Font License. [Tabler Icons](third-party/tabler-icons.txt) includes its MIT licence. The [Angular configuration](web/angular.json) and [Docker build](Dockerfile) preserve these notices in the built application.
* Playwright is a development dependency. See its [copyright and attribution notice](third-party/playwright-notice.txt) and [Apache License 2.0](third-party/apache-2.0.txt). The [npm lockfile](web/package-lock.json) records the frontend dependency versions.
* Installed packages, compiled applications, container images and browser binaries are obtained separately during setup. Their respective upstream terms apply.
