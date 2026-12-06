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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;

/**
 * The probe groups report the instance's own state only (issue #1027, ADR-0067). Orchestrators and
 * load balancers probe them; the aggregate {@code /actuator/health} also carries cluster-wide
 * indicators such as the job queue, which would take every instance out of rotation at once.
 */
class HealthProbeGroupsIT extends AbstractIntegrationTest {

  @Autowired HealthEndpointGroups groups;

  @Test
  @DisplayName("readiness and liveness exclude the cluster-wide job-queue indicator")
  void probeGroupsExcludeClusterWideIndicators() {
    assertThat(groups.getNames()).contains("liveness", "readiness");

    assertThat(groups.get("readiness").isMember("jobQueue")).isFalse();
    assertThat(groups.get("liveness").isMember("jobQueue")).isFalse();
    assertThat(groups.get("readiness").isMember("readinessState")).isTrue();
    assertThat(groups.get("liveness").isMember("livenessState")).isTrue();
    // The aggregate still reports the queue, for people and alerting (ADR-0037).
    assertThat(groups.getPrimary().isMember("jobQueue")).isTrue();
  }
}
