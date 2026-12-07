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

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The minimum cron lock hold is checked at start-up, not when a job fires (issue #1046). */
class SchedulingConfigurationTest {

  @Test
  void acceptsAHoldBelowTheShortestLockAtMostFor() {
    assertThatCode(() -> SchedulingConfiguration.validateCronLockAtLeast("PT1M"))
        .doesNotThrowAnyException();
    assertThatCode(() -> SchedulingConfiguration.validateCronLockAtLeast("PT0S"))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsAHoldShedLockWouldRefuseOnEveryRun() {
    assertThatThrownBy(() -> SchedulingConfiguration.validateCronLockAtLeast("PT5M"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("below PT5M");
    assertThatThrownBy(() -> SchedulingConfiguration.validateCronLockAtLeast("-PT1S"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> SchedulingConfiguration.validateCronLockAtLeast("1m"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ISO-8601");
  }
}
