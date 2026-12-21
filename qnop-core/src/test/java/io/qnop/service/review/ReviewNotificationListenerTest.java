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
package io.qnop.service.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.qnop.service.job.JobEnqueuer;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReviewNotificationListenerTest {

  private final ReviewNotificationService notifications = mock(ReviewNotificationService.class);
  private final JobEnqueuer jobs = mock(JobEnqueuer.class);
  private final ReviewNotificationListener listener =
      new ReviewNotificationListener(notifications, jobs);

  private final ReviewEvent event =
      new ReviewEvent.AnnotationCreated(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

  @Test
  @DisplayName("an event becomes a job to run after the commit, nothing is sent yet (#1058)")
  void queuesTheEvent() {
    listener.on(event);

    ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
    verify(jobs).enqueueAndRunAfterCommit(eq(ReviewNotificationListener.TYPE), payload.capture());
    assertThat(ReviewEventCodec.decode(payload.getValue()).event()).isEqualTo(event);
    org.mockito.Mockito.verifyNoInteractions(notifications);
  }

  @Test
  @DisplayName("the job dispatches the stored event")
  void handleDispatches() {
    listener.handle(ReviewEventCodec.encode(event, Instant.now()));

    verify(notifications).dispatch(event);
  }

  @Test
  @DisplayName("a dispatch failure reaches the queue, which retries it")
  void failuresPropagate() {
    doThrow(new IllegalStateException("db down")).when(notifications).dispatch(any());

    assertThatThrownBy(() -> listener.handle(ReviewEventCodec.encode(event, Instant.now())))
        .isInstanceOf(IllegalStateException.class);
  }
}
