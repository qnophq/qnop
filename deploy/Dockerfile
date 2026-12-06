# syntax=docker/dockerfile:1@sha256:572cebbc2b15e6f84c077742952674889cb63cd5e9b80abdffcbe587b6f19183
# SPDX-License-Identifier: AGPL-3.0-only
#
# Runtime image for the RELEASED qnop server (ADR-0040). CI builds the boot jar
# (with the embedded qnop-ui SPA) once and stages it as the sole file of the
# build context — no build toolchain enters this image. Building from source
# instead: use the root Dockerfile.
#
# Two variants (issue #1017, ADR-0040 amendment), published under one repository:
#   --target ce      qnophq/qnop-ce:<version>          PDF only (the default target)
#   --target office  qnophq/qnop-ce:<version>-office   + headless LibreOffice for DOCX
#                                                       ingest and the PDF export
#
# Extra JVM flags go in JAVA_TOOL_OPTIONS, which the JVM reads (this JRE's
# launcher ignores JDK_JAVA_OPTS). The entrypoint's -XX:MaxRAMPercentage=75.0
# comes later on the command line and wins over a percentage there; cap the
# heap with -Xmx instead, which takes precedence over it, e.g.
#   JAVA_TOOL_OPTIONS="-Xlog:gc* -Xmx1536m"

FROM eclipse-temurin:21.0.11_10-jre@sha256:c8e00005c840f4e15a98dee36caf8b7be1e385350d63f4eb4a91e465bffa98a1 AS base
WORKDIR /app

# Run unprivileged. The ids are pinned (they were 999 before, by allocation), so
# both variants and the Helm chart's runAsUser agree on them.
RUN groupadd --system --gid 999 qnop && useradd --system --uid 999 --gid qnop --home /app qnop

USER qnop
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]

# LibreOffice, headless, for DOCX ingest (converted to PDF before extraction,
# ADR-0010) and the PDF annotation export (#639). It is invoked as a subprocess
# and never linked — the only way ADR-0007 permits a copyleft tool — and runs
# under the isolation described in docs/DEPLOYMENT.md, "Office converter
# isolation". The Writer-only package without recommends keeps it to what the
# conversion needs; the same packages as the root Dockerfile.
#
# The jar is the last layer of each target, so this layer stays cached across
# builds and an upgrade pulls only the new jar.
FROM base AS office
USER root
RUN apt-get update \
    && apt-get install --yes --no-install-recommends libreoffice-writer-nogui fonts-dejavu-core \
    && rm -rf /var/lib/apt/lists/*
USER qnop
COPY app.jar /app/app.jar

# The last stage is the default target: a build without --target yields the
# plain image, as before.
FROM base AS ce
COPY app.jar /app/app.jar
