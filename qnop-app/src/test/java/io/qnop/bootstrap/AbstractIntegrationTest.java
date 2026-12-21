/*
 * Copyright (c) 2026-present devtank42 GmbH
 *
 * This file is part of qnop (Qualified Notes on Papers).
 *
 * qnop is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * qnop is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with qnop. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.qnop.bootstrap;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base for full-context integration tests: boots the application against a real PostgreSQL
 * (Testcontainers, ADR-0020) and a real MinIO object store (ADR-0005, issue #243), and supplies
 * strong {@code QNOP_AUTH_*} secrets so the security foundation's fail-fast validation (ADR-0022)
 * is satisfied. Requires Docker.
 *
 * <p>Both containers are JVM-lifetime singletons (started once in a static initializer, never
 * explicitly stopped — Ryuk reaps them). A per-class {@code @Testcontainers} lifecycle would stop
 * and restart them between test classes, handing the second class a new port while Spring reuses
 * the cached context built for the first — causing connection-refused failures.
 */
@SpringBootTest(
    classes = QnopApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractIntegrationTest {

  // postgres:18 to match docker-compose(.smoke).yml — the ADR-0020 test/infra parity (issue #199).
  // Every test class with its own @TestPropertySource builds its own Spring context,
  // and each holds its own connection pool against this one container. Postgres's
  // default ceiling of 100 is reached after a handful of them, and it surfaces as an
  // unrelated context-load failure in whichever class happens to be last (issue #666).
  // Raising the ceiling keeps the pools at a size the concurrency tests need.
  @ServiceConnection
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>("postgres:18").withCommand("postgres", "-c", "max_connections=300");

  // MinIO for the object-storage adapter (ADR-0005). No @ServiceConnection: the qnop.s3.* props
  // are wired manually below. Digest-pinned to match docker-compose.yml, and pulled from
  // Chainguard because MinIO withdrew its own images from Docker Hub (issue #825) and quay.io.
  // That image name is also why asCompatibleSubstituteFor is required below: MinIOContainer
  // accepts only the bare `minio/minio`.
  static final MinIOContainer minio =
      new MinIOContainer(
          DockerImageName.parse(
                  "cgr.dev/chainguard/minio:latest@sha256:dc455cdd4db6e390b1b26514f15ff37681a777bf8dab41aac445a0259f751e56")
              .asCompatibleSubstituteFor("minio/minio"));

  static {
    postgres.start();
    minio.start();
  }

  @DynamicPropertySource
  static void securitySecrets(DynamicPropertyRegistry registry) {
    registry.add("qnop.auth.jwt-secret", () -> "integration-test-jwt-secret-0123456789");
    registry.add("qnop.auth.encryption-key", () -> "integration-test-encryption-key-0123456789");
    registry.add("qnop.auth.encryption-salt", () -> "0123456789abcdef0123456789abcdef");
    // Account mails send, and the jobs a request queues to run after its commit (notifications,
    // published events — issue #1058) finish, before the request returns: deterministic
    // verification, and no async DB reader racing the per-test TRUNCATE cleanup.
    registry.add("qnop.notifications.sync-dispatch", () -> "true");
    registry.add("qnop.jobs.sync-dispatch", () -> "true");
    registry.add("qnop.cors.allowed-origins", () -> "http://localhost:5173");
    // Tests call a cron job twice in a row; the production minimum hold (issue #1046) would turn
    // the second call into a silent no-op.
    registry.add("qnop.cluster.cron-lock-at-least", () -> "PT0S");
    // Effectively disable the background job poller/reaper in tests (interval == initial delay ==
    // 1h): tests drive the queue via direct poll()/reap() calls, so a stray scheduled tick must not
    // race them (ADR-0033).
    registry.add("qnop.jobs.poll-interval-ms", () -> "3600000");
    registry.add("qnop.jobs.reaper-interval-ms", () -> "3600000");
    // Object storage against the MinIO container (ADR-0005): auto-create the bucket, and disable
    // the
    // scheduled orphan reaper ("-") so StorageServiceIT can drive reapOrphans() deterministically.
    registry.add("qnop.s3.endpoint", minio::getS3URL);
    registry.add("qnop.s3.region", () -> "us-east-1");
    registry.add("qnop.s3.bucket", () -> "qnop-test");
    registry.add("qnop.s3.access-key", minio::getUserName);
    registry.add("qnop.s3.secret-key", minio::getPassword);
    registry.add("qnop.s3.path-style-access", () -> "true");
    registry.add("qnop.s3.auto-create-bucket", () -> "true");
    registry.add("qnop.s3.reaper-cron", () -> "-");
  }
}
